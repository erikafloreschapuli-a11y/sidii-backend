package sidii.backend.alertas

import com.mongodb.MongoWriteException
import com.mongodb.client.model.Filters
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import org.bson.conversions.Bson
import org.slf4j.LoggerFactory
import sidii.backend.AccionDto
import sidii.backend.AlertaDoc
import sidii.backend.AlertaDto
import sidii.backend.BaseDatos
import sidii.backend.Config
import sidii.backend.HistorialDoc
import sidii.backend.HistorialDto
import sidii.backend.MetaAlerta
import sidii.backend.Periodos
import sidii.backend.RegistroDoc
import sidii.backend.Roles
import sidii.backend.Semaforo
import sidii.backend.UsuarioDoc
import sidii.backend.UsuarioSesion
import sidii.backend.ahora
import sidii.backend.esDuplicado
import sidii.backend.falla
import sidii.backend.iso
import sidii.backend.nuevoId
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Acción que se puede ejecutar sobre una alerta. modo "servidor": se ejecuta aquí; modo "abrir": la app abre una vista. */
data class DefAccion(val id: String, val titulo: String, val modo: String, val vista: String? = null, val soloSuperAdmin: Boolean = false)

/** Tipo de alerta: severidad y acciones según el papel de quien la recibe (rector = SUPER_ADMIN, responsable = dueño del registro). */
data class DefTipo(
    val severidad: String,
    val etiqueta: String,
    val rector: List<String>? = null,
    val responsable: List<String>? = null,
    val otros: List<String> = listOf("ver"),
)

object Catalogo {
    val ACCIONES = listOf(
        DefAccion("ver", "Ver detalle", "abrir", "alertas"),
        DefAccion("corregir", "Corregir dato", "abrir", "edicion"),
        DefAccion("capturar", "Capturar ahora", "abrir", "edicion"),
        DefAccion("aprobar_prorroga", "Aprobar prórroga", "servidor", soloSuperAdmin = true),
        DefAccion("rechazar_prorroga", "Rechazar", "servidor", soloSuperAdmin = true),
        DefAccion("solicitar_revision", "Solicitar revisión", "servidor", soloSuperAdmin = true),
        DefAccion("solicitar_prorroga", "Pedir prórroga", "servidor"),
        DefAccion("posponer", "Recordar mañana", "servidor"),
        DefAccion("confirmar_dato", "El dato es correcto", "servidor"),
        DefAccion("hacer_admin", "Hacer ADMIN", "servidor", soloSuperAdmin = true),
        DefAccion("mantener_usuario", "Mantener USER", "servidor", soloSuperAdmin = true),
        DefAccion("reportar_cambio", "No reconozco el cambio", "servidor"),
        DefAccion("marcar_atendida", "Marcar atendida", "servidor"),
    ).associateBy { it.id }

    val TIPOS = mapOf(
        "SEMAFORO_ROJO" to DefTipo("critica", "Semáforo rojo", rector = listOf("aprobar_prorroga", "solicitar_revision"), responsable = listOf("corregir", "solicitar_prorroga")),
        "SEMAFORO_NARANJA" to DefTipo("alta", "Semáforo naranja", responsable = listOf("ver", "posponer"), otros = listOf("ver", "posponer")),
        "SOBRECUMPLIMIENTO" to DefTipo("media", "Excedido", responsable = listOf("confirmar_dato", "corregir")),
        "DATO_INCONSISTENTE" to DefTipo("media", "Dato inconsistente", responsable = listOf("corregir", "confirmar_dato")),
        "PERIODO_POR_CERRAR" to DefTipo("alta", "Periodo por cerrar", responsable = listOf("capturar", "solicitar_prorroga")),
        "PRORROGA_SOLICITADA" to DefTipo("alta", "Prórroga solicitada", rector = listOf("aprobar_prorroga", "rechazar_prorroga")),
        "RESPUESTA_RECTORIA" to DefTipo("info", "Respuesta de Rectoría"),
        "PERIODO_ACTUALIZADO" to DefTipo("info", "Periodos"),
        "NUEVO_USUARIO" to DefTipo("media", "Nuevo usuario", rector = listOf("hacer_admin", "mantener_usuario")),
        "CAMBIO_ROL" to DefTipo("info", "Cambio de rol"),
        "REGISTRO_MODIFICADO" to DefTipo("media", "Registro modificado", responsable = listOf("ver", "reportar_cambio")),
        "CAMBIO_REPORTADO" to DefTipo("alta", "Cambio no reconocido", rector = listOf("ver", "marcar_atendida")),
    )

    /** Tipos que dependen de los valores de un registro. */
    val TIPOS_DE_DATO = setOf("SEMAFORO_ROJO", "SEMAFORO_NARANJA", "SOBRECUMPLIMIENTO", "DATO_INCONSISTENTE", "PERIODO_POR_CERRAR")
    val ESTADOS_CON_ACCIONES = setOf("abierta", "pospuesta")
}

/** Situación encontrada al evaluar un registro (un tipo de alerta en un periodo). */
data class Hallazgo(
    val tipo: String, val periodoIndex: Int, val periodoNombre: String,
    val programado: Double, val realizado: Double, val porcentaje: Double?, val nivel: String, val texto: String,
)

object Evaluador {
    private val TIPO_POR_CLAVE = mapOf("insuficiente" to "SEMAFORO_ROJO", "moderado" to "SEMAFORO_NARANJA", "excedido" to "SOBRECUMPLIMIENTO")

    /**
     * Un periodo se evalúa si ya tiene avance capturado o si ya terminó (periodo anterior o de un año anterior).
     * El periodo vigente sin avance no se evalúa aquí: lo cubre el aviso PERIODO_POR_CERRAR.
     */
    fun hallazgos(registro: RegistroDoc, ahora: Instant = Instant.now()): List<Hallazgo> {
        val actual = Periodos.actual(ahora)
        val anioActual = Periodos.anioActual(ahora)
        return registro.periodos.mapIndexedNotNull { posicion, periodo ->
            val indice = Periodos.indice(periodo.nombre, posicion)
            val nombre = Periodos.NOMBRES.getOrElse(indice) { periodo.nombre }
            if (periodo.programado <= 0.0) {
                return@mapIndexedNotNull if (periodo.realizado > 0) {
                    Hallazgo("DATO_INCONSISTENTE", indice, nombre, periodo.programado, periodo.realizado, null, "Inconsistente", "Hay avance realizado, pero la meta programada es 0.")
                } else null
            }
            val evaluable = periodo.realizado > 0 || registro.anio < anioActual || indice < actual
            if (!evaluable) return@mapIndexedNotNull null
            val nivel = Semaforo.calcular(periodo.realizado, periodo.programado)
            val tipo = TIPO_POR_CLAVE[nivel.clave] ?: return@mapIndexedNotNull null
            Hallazgo(tipo, indice, nombre, periodo.programado, periodo.realizado, nivel.porcentaje, nivel.nombre, nivel.texto)
        }
    }
}

/** Motor de alertas: creación sin duplicados, resolución automática, acciones y avisos programados. */
class MotorAlertas(private val bd: BaseDatos, private val config: Config) {
    private val registro = LoggerFactory.getLogger("alertas")
    private val col = bd.alertas
    private val fondo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val formatoFecha = DateTimeFormatter.ofPattern("d 'de' MMMM 'de' yyyy", Locale.forLanguageTag("es-MX")).withZone(Periodos.ZONA)

    // ---------------------------------------------------------------- Consultas y formato

    private fun recortar(texto: String?, max: Int): String {
        val limpio = texto.orEmpty().replace(Regex("\\s+"), " ").trim()
        return if (limpio.length > max) limpio.take(max - 1) + "…" else limpio
    }

    private fun describir(registro: RegistroDoc): String {
        val tipo = registro.tipo.replaceFirstChar { it.uppercase() }
        val nombre = if (registro.subtipo.isNotBlank() && registro.subtipo.lowercase().startsWith(registro.tipo.lowercase())) registro.subtipo
        else listOf(tipo, registro.subtipo).filter { it.isNotBlank() }.joinToString(" ")
        val texto = registro.indicador.ifBlank { registro.resumen }
        return recortar(if (texto.isBlank()) nombre else "$nombre: $texto", 90)
    }

    private suspend fun idsConRol(vararg roles: String): List<String> =
        bd.usuarios.find(Filters.`in`("role", roles.toList())).map { it.id }.toList()

    private suspend fun nombreDe(usuarioId: String?): String =
        usuarioId?.let { bd.usuarios.find(Filters.eq("_id", it)).firstOrNull()?.name } ?: "Sin responsable"

    private fun papel(alerta: AlertaDoc, usuario: UsuarioSesion): String {
        val def = Catalogo.TIPOS[alerta.tipo]
        return when {
            usuario.role == Roles.SUPER_ADMIN && def?.rector != null -> "rector"
            alerta.responsable != null && alerta.responsable == usuario.id && def?.responsable != null -> "responsable"
            else -> "otros"
        }
    }

    /** Acciones disponibles para un usuario en el estado actual de la alerta. */
    fun accionesPara(alerta: AlertaDoc, usuario: UsuarioSesion): List<DefAccion> {
        val def = Catalogo.TIPOS[alerta.tipo] ?: return emptyList()
        val lista = when (papel(alerta, usuario)) {
            "rector" -> def.rector
            "responsable" -> def.responsable
            else -> null
        } ?: def.otros
        return lista.mapNotNull { Catalogo.ACCIONES[it] }
            .filter { !it.soloSuperAdmin || usuario.role == Roles.SUPER_ADMIN }
            .filter { it.modo == "abrir" || (alerta.activa && alerta.estado in Catalogo.ESTADOS_CON_ACCIONES) }
    }

    fun aDto(alerta: AlertaDoc, usuario: UsuarioSesion) = AlertaDto(
        id = alerta.id,
        tipo = alerta.tipo,
        etiqueta = Catalogo.TIPOS[alerta.tipo]?.etiqueta ?: alerta.tipo,
        severidad = alerta.severidad,
        titulo = alerta.titulo,
        mensaje = alerta.mensaje,
        estado = alerta.estado,
        activa = alerta.activa,
        periodoIndex = alerta.periodoIndex,
        metadata = alerta.metadata,
        prorrogaHasta = iso(alerta.prorrogaHasta),
        pospuestaHasta = iso(alerta.pospuestaHasta),
        creada = iso(alerta.createdAt),
        actualizada = iso(alerta.updatedAt),
        leida = usuario.id in alerta.leidaPor,
        acciones = accionesPara(alerta, usuario).map { AccionDto(it.id, it.titulo, it.modo, it.vista) },
        historial = alerta.historial.takeLast(10).map { HistorialDto(it.accion, it.via, iso(it.fecha), it.comentario) },
    )

    suspend fun bandeja(usuario: UsuarioSesion, todas: Boolean, limite: Int): List<AlertaDto> {
        val filtro = if (todas) Filters.eq("destinatarios", usuario.id)
        else Filters.and(Filters.eq("destinatarios", usuario.id), Filters.eq("activa", true))
        return col.find(filtro).sort(com.mongodb.client.model.Sorts.descending("updatedAt")).limit(limite).toList().map { aDto(it, usuario) }
    }

    // ---------------------------------------------------------------- Creación y resolución

    /** Guarda una alerta con control de versión; si otra persona la cambió antes, responde 409. */
    private suspend fun guardar(anterior: AlertaDoc, nueva: AlertaDoc): AlertaDoc {
        val final = nueva.copy(version = anterior.version + 1, updatedAt = ahora())
        val resultado = col.replaceOne(Filters.and(Filters.eq("_id", anterior.id), Filters.eq("version", anterior.version)), final)
        if (resultado.matchedCount == 0L) falla(HttpStatusCode.Conflict, "Otra persona atendió esta alerta al mismo tiempo. Actualiza la bandeja.")
        return final
    }

    /**
     * Crea una alerta evitando duplicados:
     * - Si ya hay una activa con la misma clave, se actualiza (y con `renotificar` vuelve a aparecer como nueva).
     * - Si existe una cerrada con la misma clave y firma, ya se atendió con esos mismos datos: no se repite.
     * - `informativa`: aviso sin seguimiento; con `unica` no se vuelve a crear si ya existe esa clave.
     */
    suspend fun crear(
        tipo: String, titulo: String, mensaje: String, destinatarios: List<String?>,
        responsable: String? = null, dato: String? = null, periodoIndex: Int? = null,
        clave: String? = null, firma: String? = null, metadata: MetaAlerta = MetaAlerta(),
        informativa: Boolean = false, unica: Boolean = false, renotificar: Boolean = false, severidad: String? = null,
    ): AlertaDoc? {
        val def = Catalogo.TIPOS[tipo] ?: error("Tipo de alerta desconocido: $tipo")
        val lista = destinatarios.filterNotNull().filter { it.isNotBlank() }.distinct()
        if (lista.isEmpty()) return null
        val claveFinal = clave ?: "$tipo:${nuevoId()}"
        val momento = ahora()
        val nueva = AlertaDoc(
            id = nuevoId(), tipo = tipo, severidad = severidad ?: def.severidad,
            titulo = recortar(titulo, 120), mensaje = recortar(mensaje, 500), destinatarios = lista,
            responsable = responsable, dato = dato, periodoIndex = periodoIndex, clave = claveFinal, firma = firma,
            estado = if (informativa) "informativa" else "abierta", activa = !informativa, metadata = metadata,
            historial = listOf(HistorialDoc("creada", fecha = momento)), createdAt = momento, updatedAt = momento,
        )
        if (informativa) {
            if (unica && col.find(Filters.eq("clave", claveFinal)).firstOrNull() != null) return null
            col.insertOne(nueva)
            return nueva
        }
        val existente = col.find(Filters.and(Filters.eq("clave", claveFinal), Filters.eq("activa", true))).firstOrNull()
        if (existente != null) {
            val historial = when {
                renotificar -> existente.historial + HistorialDoc("recordatorio", fecha = momento)
                existente.firma != firma -> existente.historial + HistorialDoc("actualizada", fecha = momento)
                else -> existente.historial
            }
            return runCatching {
                guardar(existente, existente.copy(
                    titulo = nueva.titulo, mensaje = nueva.mensaje, metadata = metadata, firma = firma,
                    destinatarios = (existente.destinatarios + lista).distinct(),
                    leidaPor = if (renotificar) emptyList() else existente.leidaPor,
                    historial = historial.takeLast(50),
                ))
            }.getOrDefault(existente)
        }
        if (firma != null && col.find(Filters.and(Filters.eq("clave", claveFinal), Filters.eq("estado", "cerrada"), Filters.eq("firma", firma))).firstOrNull() != null) {
            return null
        }
        return try {
            col.insertOne(nueva)
            nueva
        } catch (e: MongoWriteException) {
            if (e.esDuplicado()) col.find(Filters.and(Filters.eq("clave", claveFinal), Filters.eq("activa", true))).firstOrNull() else throw e
        }
    }

    /** Marca como resueltas las alertas activas del filtro (y las solicitudes de prórroga que dependían de ellas). */
    suspend fun resolver(filtro: Bson, motivo: String): Int {
        val activas = col.find(Filters.and(filtro, Filters.eq("activa", true))).toList()
        for (alerta in activas) {
            runCatching {
                guardar(alerta, alerta.copy(activa = false, estado = "resuelta", historial = alerta.historial + HistorialDoc("resuelta", comentario = motivo, fecha = ahora())))
            }
        }
        if (activas.isNotEmpty()) {
            resolver(Filters.and(Filters.eq("tipo", "PRORROGA_SOLICITADA"), Filters.`in`("metadata.alertaOrigen", activas.map { it.id })), "La alerta de origen se resolvió.")
        }
        return activas.size
    }

    // ---------------------------------------------------------------- Evaluación de registros

    data class Roles2(val superAdmins: List<String>, val admins: List<String>)

    private suspend fun roles() = Roles2(idsConRol(Roles.SUPER_ADMIN), idsConRol(Roles.ADMIN))

    private fun titulo(tipo: String) = when (tipo) {
        "SEMAFORO_ROJO" -> "🔴 Indicador en semáforo rojo (Insuficiente)"
        "SEMAFORO_NARANJA" -> "🟠 Indicador en semáforo naranja (Moderado)"
        "SOBRECUMPLIMIENTO" -> "🔵 Indicador excedido"
        else -> "⚠️ Dato inconsistente"
    }

    /** Crea las alertas que correspondan a un registro y resuelve las que ya no aplican. */
    suspend fun evaluar(registro: RegistroDoc, ahoraInstante: Instant = Instant.now(), cacheRoles: Roles2? = null) {
        val hallazgos = Evaluador.hallazgos(registro, ahoraInstante)
        val vigentes = hallazgos.map { "${it.tipo}:${it.periodoIndex}" }.toSet()
        val activas = col.find(Filters.and(Filters.eq("dato", registro.id), Filters.eq("activa", true), Filters.`in`("tipo", Catalogo.TIPOS_DE_DATO.toList()))).toList()
        val porResolver = activas.filter { alerta ->
            if (alerta.tipo == "PERIODO_POR_CERRAR") {
                val periodo = registro.periodos.getOrNull(alerta.periodoIndex ?: -1)
                periodo == null || periodo.realizado > 0 || periodo.programado <= 0
            } else "${alerta.tipo}:${alerta.periodoIndex}" !in vigentes
        }
        if (porResolver.isNotEmpty()) resolver(Filters.`in`("_id", porResolver.map { it.id }), "El indicador cambió y la condición ya no se cumple.")
        if (hallazgos.isEmpty()) return

        val r = cacheRoles ?: roles()
        val responsableNombre = nombreDe(registro.usuario)
        for (h in hallazgos) {
            val destinatarios = when (h.tipo) {
                "SEMAFORO_ROJO" -> r.superAdmins + registro.usuario
                "SEMAFORO_NARANJA" -> listOf(registro.usuario) + r.admins
                else -> listOf(registro.usuario)
            }
            val avance = if (h.porcentaje == null) "realizado ${Semaforo.formato(h.realizado)} sin meta programada"
            else "${Semaforo.formato(h.realizado)} de ${Semaforo.formato(h.programado)} (${Semaforo.formato(h.porcentaje)} %)"
            crear(
                tipo = h.tipo,
                titulo = titulo(h.tipo),
                mensaje = "${describir(registro)} · ${h.periodoNombre}: $avance. ${h.texto} Responsable: $responsableNombre.",
                destinatarios = destinatarios,
                responsable = registro.usuario, dato = registro.id, periodoIndex = h.periodoIndex,
                clave = "${h.tipo}:${registro.id}:${h.periodoIndex}",
                firma = "${h.programado}/${h.realizado}",
                metadata = MetaAlerta(
                    indicador = recortar(registro.indicador.ifBlank { registro.resumen }, 200), tipoDato = registro.tipo, subtipo = registro.subtipo,
                    periodoNombre = h.periodoNombre, programado = h.programado, realizado = h.realizado, porcentaje = h.porcentaje,
                    nivel = h.nivel, responsableNombre = responsableNombre,
                ),
            )
        }
    }

    /** Avisos 7 y 2 días antes del cierre del cuatrimestre para metas sin avance. */
    suspend fun avisarCierre(ahoraInstante: Instant = Instant.now()): Int {
        val anio = Periodos.anioActual(ahoraInstante)
        val indice = Periodos.actual(ahoraInstante)
        val llave = "$anio-$indice"
        resolver(Filters.and(Filters.eq("tipo", "PERIODO_POR_CERRAR"), Filters.ne("metadata.llavePeriodo", llave)), "El cuatrimestre terminó.")
        val dias = Periodos.diasParaCierre(ahoraInstante)
        if (dias !in config.diasAvisoCierre) return 0
        val nombre = Periodos.NOMBRES[indice]
        var avisos = 0
        for (registro in bd.registros.find(Filters.eq("anio", anio)).toList()) {
            val periodo = registro.periodos.withIndex().firstOrNull { (i, p) -> Periodos.indice(p.nombre, i) == indice }?.value ?: continue
            if (periodo.programado <= 0 || periodo.realizado > 0) continue
            val clave = "PERIODO_POR_CERRAR:${registro.id}:$llave"
            val previa = col.find(Filters.and(Filters.eq("clave", clave), Filters.eq("activa", true))).firstOrNull()
            if (previa?.metadata?.diasRestantes == dias) continue
            val cuando = when (dias) { 0 -> "hoy"; 1 -> "mañana"; else -> "en $dias días" }
            crear(
                tipo = "PERIODO_POR_CERRAR",
                titulo = "⏰ El periodo $nombre cierra $cuando",
                mensaje = "${describir(registro)} tiene meta programada de ${Semaforo.formato(periodo.programado)} y aún no tiene avance realizado capturado.",
                destinatarios = listOf(registro.usuario), responsable = registro.usuario, dato = registro.id, periodoIndex = indice,
                clave = clave, renotificar = true,
                metadata = MetaAlerta(llavePeriodo = llave, diasRestantes = dias, indicador = recortar(registro.indicador, 200), periodoNombre = nombre, programado = periodo.programado),
            )
            avisos++
        }
        return avisos
    }

    /** Recordatorios pospuestos y prórrogas vencidas vuelven a quedar abiertos (y aparecen como nuevos). */
    suspend fun reactivarVencidas(momento: Long = ahora()): Int {
        val vencidas = col.find(Filters.and(Filters.eq("activa", true), Filters.or(
            Filters.and(Filters.eq("estado", "pospuesta"), Filters.lte("pospuestaHasta", momento)),
            Filters.and(Filters.eq("estado", "prorroga"), Filters.lte("prorrogaHasta", momento)),
        ))).toList()
        for (alerta in vencidas) {
            val eraProrroga = alerta.estado == "prorroga"
            runCatching {
                guardar(alerta, alerta.copy(
                    estado = "abierta", leidaPor = emptyList(),
                    titulo = if (eraProrroga && !alerta.titulo.startsWith("Prórroga vencida")) recortar("Prórroga vencida · ${alerta.titulo}", 120) else alerta.titulo,
                    historial = alerta.historial + HistorialDoc(if (eraProrroga) "prorroga_vencida" else "recordatorio", fecha = momento),
                ))
            }
        }
        return vencidas.size
    }

    suspend fun avisarInicioDePeriodo(ahoraInstante: Instant = Instant.now()) {
        if (!Periodos.esInicioDePeriodo(ahoraInstante)) return
        val indice = Periodos.actual(ahoraInstante)
        val anio = Periodos.anioActual(ahoraInstante)
        crear(
            tipo = "PERIODO_ACTUALIZADO",
            titulo = "📅 Inicia el periodo ${Periodos.NOMBRES[indice]}",
            mensaje = "Ya puedes capturar el avance del cuatrimestre ${Periodos.NOMBRES[indice]} $anio.",
            destinatarios = bd.usuarios.find().map { it.id }.toList(),
            clave = "PERIODO_INICIO:$anio-$indice", informativa = true, unica = true,
        )
    }

    /** Revisión completa: la ejecuta la tarea diaria y el arranque del servidor. */
    suspend fun revisionGeneral(ahoraInstante: Instant = Instant.now()): String {
        val r = roles()
        var evaluados = 0
        for (registroDato in bd.registros.find().toList()) {
            runCatching { evaluar(registroDato, ahoraInstante, r); evaluados++ }.onFailure { registro.error("No se pudo evaluar ${registroDato.id}", it) }
        }
        val avisos = avisarCierre(ahoraInstante)
        avisarInicioDePeriodo(ahoraInstante)
        val reactivadas = reactivarVencidas(ahoraInstante.toEpochMilli())
        return "evaluados=$evaluados avisosCierre=$avisos reactivadas=$reactivadas"
    }

    // ---------------------------------------------------------------- Acciones

    private suspend fun responderAlResponsable(alerta: AlertaDoc, titulo: String, mensaje: String, severidad: String? = null) {
        crear(
            tipo = "RESPUESTA_RECTORIA", titulo = titulo, mensaje = mensaje, destinatarios = listOf(alerta.responsable),
            responsable = alerta.responsable, dato = alerta.dato, periodoIndex = alerta.periodoIndex,
            metadata = MetaAlerta(alertaOrigen = alerta.id, indicador = alerta.metadata.indicador), informativa = true, severidad = severidad,
        )
    }

    private fun fecha(ms: Long) = formatoFecha.format(Instant.ofEpochMilli(ms))

    /** Ejecuta una acción de la bandeja o de una notificación. Devuelve el mensaje para el usuario y la alerta actualizada. */
    suspend fun ejecutar(alertaId: String, accion: String, usuario: UsuarioSesion, comentario: String?): Pair<String, AlertaDoc> {
        val alerta = col.find(Filters.eq("_id", alertaId)).firstOrNull() ?: falla(HttpStatusCode.NotFound, "La alerta no existe.")
        if (usuario.id !in alerta.destinatarios) falla(HttpStatusCode.Forbidden, "Esta alerta no está dirigida a ti.")
        val disponible = accionesPara(alerta, usuario).firstOrNull { it.id == accion && it.modo == "servidor" }
            ?: falla(HttpStatusCode.Conflict, "Esta alerta ya fue atendida o la acción ya no está disponible.")
        val nota = comentario?.trim()?.take(500)?.ifBlank { null }
        val momento = ahora()
        var actualizada = alerta
        val mensaje: String

        when (disponible.id) {
            "aprobar_prorroga" -> {
                val hasta = momento + config.diasProrroga * 24L * 60 * 60 * 1000
                var objetivo = alerta
                if (alerta.tipo == "PRORROGA_SOLICITADA") {
                    actualizada = alerta.copy(estado = "cerrada", activa = false)
                    val origen = alerta.metadata.alertaOrigen?.let { col.find(Filters.eq("_id", it)).firstOrNull() }
                    if (origen != null && origen.activa) {
                        objetivo = guardar(origen, origen.copy(estado = "prorroga", prorrogaHasta = hasta,
                            historial = origen.historial + HistorialDoc("aprobar_prorroga", usuario.id, "app", nota, momento)))
                    }
                } else {
                    actualizada = alerta.copy(estado = "prorroga", prorrogaHasta = hasta)
                    objetivo = actualizada
                }
                resolver(Filters.and(Filters.eq("tipo", "PRORROGA_SOLICITADA"), Filters.eq("metadata.alertaOrigen", objetivo.id), Filters.ne("_id", alerta.id)), "La prórroga ya fue aprobada.")
                responderAlResponsable(objetivo, "✅ Prórroga aprobada", "${objetivo.metadata.indicador ?: "Tu indicador"}: la Rectoría aprobó una prórroga hasta el ${fecha(hasta)}.")
                mensaje = "Prórroga aprobada hasta el ${fecha(hasta)}."
            }
            "rechazar_prorroga" -> {
                actualizada = alerta.copy(estado = "cerrada", activa = false)
                responderAlResponsable(alerta, "❌ Prórroga no aprobada", "${alerta.metadata.indicador ?: "Tu indicador"}: la Rectoría no aprobó la prórroga solicitada.", "alta")
                mensaje = "Solicitud de prórroga rechazada."
            }
            "solicitar_revision" -> {
                actualizada = alerta.copy(estado = "revision")
                responderAlResponsable(alerta, "🔎 Rectoría solicita revisión",
                    "${alerta.metadata.indicador ?: "Tu indicador"} (${alerta.metadata.periodoNombre ?: "periodo"}): revisa y corrige la captura o la meta.${nota?.let { " Comentario: $it" } ?: ""}", "alta")
                mensaje = "Se pidió al responsable revisar el indicador."
            }
            "solicitar_prorroga" -> {
                crear(
                    tipo = "PRORROGA_SOLICITADA", titulo = "📨 Solicitud de prórroga",
                    mensaje = "${usuario.name} solicita prórroga para ${alerta.metadata.indicador ?: "un indicador"} (${alerta.metadata.periodoNombre ?: "periodo vigente"}).${nota?.let { " Motivo: $it" } ?: ""}",
                    destinatarios = idsConRol(Roles.SUPER_ADMIN), responsable = alerta.responsable, dato = alerta.dato, periodoIndex = alerta.periodoIndex,
                    clave = "PRORROGA_SOLICITADA:${alerta.id}", metadata = alerta.metadata.copy(alertaOrigen = alerta.id, solicitante = usuario.name),
                )
                mensaje = "Solicitud de prórroga enviada a Rectoría."
            }
            "posponer" -> {
                actualizada = alerta.copy(estado = "pospuesta", pospuestaHasta = momento + config.horasPosponer * 60L * 60 * 1000)
                mensaje = "Te lo recordaremos en ${config.horasPosponer} horas."
            }
            "confirmar_dato", "mantener_usuario", "marcar_atendida" -> {
                actualizada = alerta.copy(estado = "cerrada", activa = false)
                mensaje = if (disponible.id == "confirmar_dato") "Dato confirmado como correcto." else "Alerta atendida."
            }
            "hacer_admin" -> {
                val nuevo = alerta.metadata.usuarioId?.let { bd.usuarios.find(Filters.eq("_id", it)).firstOrNull() } ?: falla(HttpStatusCode.NotFound, "El usuario ya no existe.")
                if (nuevo.role == Roles.USER) {
                    bd.usuarios.updateOne(Filters.eq("_id", nuevo.id), com.mongodb.client.model.Updates.set("role", Roles.ADMIN))
                    alRolCambiado(nuevo.copy(role = Roles.ADMIN), excluir = alerta.id)
                }
                actualizada = alerta.copy(estado = "cerrada", activa = false)
                mensaje = "${nuevo.name} ahora es ADMIN."
            }
            "reportar_cambio" -> {
                crear(
                    tipo = "CAMBIO_REPORTADO", titulo = "🚩 Cambio no reconocido en un registro",
                    mensaje = "${usuario.name} no reconoce un cambio: ${alerta.mensaje}", destinatarios = idsConRol(Roles.SUPER_ADMIN),
                    responsable = alerta.responsable, dato = alerta.dato, clave = "CAMBIO_REPORTADO:${alerta.id}",
                    metadata = alerta.metadata.copy(alertaOrigen = alerta.id),
                )
                actualizada = alerta.copy(estado = "cerrada", activa = false)
                mensaje = "Se avisó a la Rectoría."
            }
            else -> falla(HttpStatusCode.BadRequest, "Acción no válida.")
        }

        val final = guardar(alerta, actualizada.copy(
            historial = actualizada.historial + HistorialDoc(disponible.id, usuario.id, "app", nota, momento),
            leidaPor = (actualizada.leidaPor + usuario.id).distinct(),
        ))
        return mensaje to final
    }

    // ---------------------------------------------------------------- Disparadores (no bloquean la respuesta)

    /** `excluir`: la alerta desde la que se hizo el cambio (la cierra la propia acción). */
    private suspend fun alRolCambiado(usuario: UsuarioDoc, excluir: String? = null) {
        val filtro = Filters.and(Filters.eq("tipo", "NUEVO_USUARIO"), Filters.eq("metadata.usuarioId", usuario.id))
        resolver(if (excluir == null) filtro else Filters.and(filtro, Filters.ne("_id", excluir)), "Se asignó el rol ${usuario.role}.")
        crear(
            tipo = "CAMBIO_ROL", titulo = "🔐 Tu rol cambió",
            mensaje = "Ahora tienes el rol ${usuario.role}. Si no esperabas este cambio, contacta a la Rectoría.",
            destinatarios = listOf(usuario.id), informativa = true,
        )
    }

    private suspend fun avisarCambioAjeno(registroDato: RegistroDoc, actor: UsuarioSesion, verbo: String) {
        if (registroDato.usuario == actor.id) return
        crear(
            tipo = "REGISTRO_MODIFICADO",
            titulo = "✏️ ${actor.name} $verbo tu registro",
            mensaje = "${describir(registroDato)} fue ${if (verbo == "eliminó") "eliminado" else "modificado"} por ${actor.name}.",
            destinatarios = listOf(registroDato.usuario), responsable = registroDato.usuario,
            dato = if (verbo == "eliminó") null else registroDato.id,
            clave = "REGISTRO_MODIFICADO:${registroDato.id}:${actor.id}", renotificar = true,
            metadata = MetaAlerta(indicador = recortar(registroDato.indicador, 200), tipoDato = registroDato.tipo, subtipo = registroDato.subtipo, actorNombre = actor.name),
        )
    }

    inner class Disparadores {
        private fun enFondo(nombre: String, tarea: suspend () -> Unit) {
            fondo.launch { runCatching { tarea() }.onFailure { registro.error("Falló el disparador $nombre", it) } }
        }

        fun datoGuardado(r: RegistroDoc) = enFondo("datoGuardado") { evaluar(r) }
        fun datoActualizado(r: RegistroDoc, actor: UsuarioSesion) = enFondo("datoActualizado") { evaluar(r); avisarCambioAjeno(r, actor, "modificó") }
        fun datoEliminado(r: RegistroDoc, actor: UsuarioSesion) = enFondo("datoEliminado") {
            resolver(Filters.eq("dato", r.id), "El registro fue eliminado.")
            avisarCambioAjeno(r, actor, "eliminó")
        }
        fun usuarioRegistrado(u: UsuarioDoc) = enFondo("usuarioRegistrado") {
            if (u.role == Roles.SUPER_ADMIN) return@enFondo
            crear(
                tipo = "NUEVO_USUARIO", titulo = "👤 Nuevo usuario registrado",
                mensaje = "${u.name} (${u.email}) se registró como ${u.role}. ¿Quieres darle permisos de ADMIN?",
                destinatarios = idsConRol(Roles.SUPER_ADMIN), clave = "NUEVO_USUARIO:${u.id}",
                metadata = MetaAlerta(usuarioId = u.id, nombre = u.name),
            )
        }
        fun rolCambiado(u: UsuarioDoc) = enFondo("rolCambiado") { alRolCambiado(u) }
        fun periodoForzado(indice: Int, habilitado: Boolean, actor: String) = enFondo("periodoForzado") {
            val nombre = Periodos.NOMBRES.getOrElse(indice) { "Periodo $indice" }
            crear(
                tipo = "PERIODO_ACTUALIZADO",
                titulo = if (habilitado) "📅 Se habilitó el periodo $nombre" else "📅 Se cerró el periodo $nombre",
                mensaje = "$actor ${if (habilitado) "habilitó" else "deshabilitó"} la captura del periodo $nombre.",
                destinatarios = bd.usuarios.find().map { it.id }.toList(), informativa = true,
            )
        }
    }

    val disparadores = Disparadores()
}
