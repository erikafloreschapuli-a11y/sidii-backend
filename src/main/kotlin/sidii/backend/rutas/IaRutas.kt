package sidii.backend.rutas

import com.mongodb.client.model.Filters
import com.mongodb.client.model.Sorts
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.toByteArray
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import sidii.backend.PreauditoriaDoc
import sidii.backend.Periodos
import sidii.backend.RUTA_PREAUDITORIA
import sidii.backend.Roles
import sidii.backend.Servicios
import sidii.backend.TAMANIO_MAXIMO_PDF
import sidii.backend.UsuarioSesion
import sidii.backend.aDto
import sidii.backend.ahora
import sidii.backend.falla
import sidii.backend.ia.MensajeIA
import sidii.backend.ia.ModeloIA
import sidii.backend.ia.Preauditoria
import sidii.backend.jsonApi
import sidii.backend.nuevoId
import sidii.backend.usuario

@Serializable private data class MensajePrevio(val rol: String = "usuario", val texto: String = "")
@Serializable private data class Pregunta(val pregunta: String? = null, val historial: List<MensajePrevio> = emptyList())
@Serializable private data class Respuesta(val respuesta: String, val modelo: String)

private fun Servicios.iaDisponible(): ModeloIA =
    ia ?: falla(HttpStatusCode.ServiceUnavailable, "La IA no está configurada en el servidor (falta GROQ_API_KEY).")

/** Qué sabe el asistente sobre SIDII. Se arma en cada pregunta con el rol de quien pregunta y el periodo vigente. */
private fun instruccionesAsistente(usuario: UsuarioSesion): String {
    val periodo = Periodos.NOMBRES[Periodos.actual()]
    val rol = when (usuario.role) {
        Roles.SUPER_ADMIN -> "SUPER ADMIN"
        Roles.ADMIN -> "ADMIN"
        else -> "USER"
    }
    return """
        Eres el asistente de ayuda de SIDII, la app móvil de seguimiento de indicadores institucionales de la Universidad Tecnológica de Puebla.
        Respondes en español, en tono amable y claro, con un máximo de 120 palabras. Usa pasos numerados cuando expliques cómo hacer algo.
        Solo hablas de SIDII y de cómo usarla. Si te preguntan otra cosa, dilo con cortesía y ofrece ayuda con la app.
        Nunca pidas ni repitas contraseñas, tokens o datos personales. No inventes funciones que no estén en esta lista.
        La persona que pregunta tiene el rol $rol. El periodo vigente es $periodo.

        Pantallas de la app (barra inferior): Cargar, Gestión, Gráficas, Alertas y Perfil. Arriba a la derecha está el botón "📄 PDF" (Evidencias) y abajo a la derecha el botón "Ayuda".
        - Cargar: se elige tipo de dato (Componente, Actividad, Fin o Propósito) y subtipo, se escribe resumen narrativo e indicador, y se llenan programado y realizado de cada cuatrimestre (Enero-Abril, Mayo-Agosto, Septiembre-Diciembre). Solo el periodo vigente está habilitado, salvo que el SUPER ADMIN habilite otro. El semáforo se calcula al escribir.
        - Semáforo (realizado ÷ programado): Insuficiente menos de 70 % (rojo), Moderado 70 a 79 % (naranja), Adecuado 80 a 89 % (amarillo), Aceptable 90 a 110 % (verde), Excedido más de 110 % (azul), Sin meta si programado es 0.
        - Gestión: lista de registros. USER ve y edita solo los suyos; ADMIN y SUPER ADMIN ven y editan todos.
        - Gráficas: filtros por tipo y periodo, barras de programado contra realizado y botón "Exportar PDF".
        - Alertas: avisos de semáforo rojo y naranja, excedido, dato inconsistente, cierre de periodo (7 y 2 días antes), inicio de periodo, usuarios nuevos, cambios de rol y registros modificados. Tienen botones (aprobar o pedir prórroga, solicitar revisión, posponer, confirmar dato) que también funcionan desde la notificación. Se revisan cada 15 minutos; "Enviar prueba" comprueba que lleguen.
        - Perfil: cambiar contraseña; ADMIN registra usuarios; SUPER ADMIN además cambia roles, elimina usuarios y habilita periodos.
        - Evidencias: formulario con clave y nombre del programa presupuestario, unidad responsable, indicador (las metas se llenan solas), justificación, beneficios, evidencias, firmas en imagen y PDFs adjuntos. Genera un PDF con membrete que se puede compartir o guardar. Después se puede pedir una "Preauditoría con IA" que revisa si el PDF respalda los datos capturados.
        - Sin internet: se puede entrar si ya se inició sesión antes en ese celular, consultar los últimos datos y capturar, editar o eliminar; los cambios se envían solos al volver la conexión.
    """.trimIndent()
}

fun Route.rutasIa(s: Servicios) = authenticate("jwt") {
    // Asistente de ayuda con IA. La app usa sus respuestas fijas si esta ruta falla o no hay internet.
    post("/api/ayuda/preguntar") {
        val usuario = call.usuario()
        val datos = call.receive<Pregunta>()
        val pregunta = datos.pregunta?.trim().orEmpty()
        if (pregunta.isEmpty()) falla(HttpStatusCode.BadRequest, "Escribe una pregunta.")
        if (pregunta.length > 500) falla(HttpStatusCode.BadRequest, "La pregunta es muy larga (máximo 500 caracteres).")
        val ia = s.iaDisponible()
        if (!s.preguntasIa.intentar(usuario.id)) {
            falla(HttpStatusCode.TooManyRequests, "Llegaste al límite de preguntas a la IA por hoy. Mañana se reinicia.")
        }
        val previos = datos.historial.takeLast(6).filter { it.texto.isNotBlank() }.map {
            MensajeIA(if (it.rol == "asistente") "assistant" else "user", it.texto.take(600))
        }
        val mensajes = listOf(MensajeIA("system", instruccionesAsistente(usuario))) + previos + MensajeIA("user", pregunta)
        val respuesta = ia.completar(mensajes, respuestaJson = false, maxTokens = 500)
        call.respond(Respuesta(respuesta.take(2000), ia.nombre))
    }

    route(RUTA_PREAUDITORIA) {
        // Sube el PDF de evidencias (campo "documento") y los datos de la actividad (campo "datosActividad", JSON).
        post {
            val usuario = call.usuario()
            val ia = s.iaDisponible()
            val desde = ahora() - 24 * 60 * 60 * 1000L
            val hechas = s.bd.preauditorias.countDocuments(Filters.and(Filters.eq("usuario", usuario.id), Filters.gte("createdAt", desde)))
            if (hechas >= s.config.maxPreauditoriasDia) {
                falla(HttpStatusCode.TooManyRequests, "Llegaste al máximo de ${s.config.maxPreauditoriasDia} preauditorías en 24 horas. Inténtalo más tarde.")
            }

            var pdf: ByteArray? = null
            var nombreArchivo = "Evidencia.pdf"
            var datosActividad: JsonObject? = null
            call.receiveMultipart(formFieldLimit = TAMANIO_MAXIMO_PDF).forEachPart { parte ->
                when {
                    parte is PartData.FileItem && parte.name == "documento" -> {
                        nombreArchivo = parte.originalFileName?.takeLast(120)?.ifBlank { null } ?: nombreArchivo
                        pdf = parte.provider().toByteArray()
                    }
                    parte is PartData.FormItem && parte.name == "datosActividad" ->
                        datosActividad = runCatching { jsonApi.parseToJsonElement(parte.value).jsonObject }.getOrNull()
                }
                parte.dispose()
            }
            val bytes = pdf ?: falla(HttpStatusCode.BadRequest, "Adjunta el PDF de evidencias.")
            if (bytes.size < 5 || String(bytes, 0, 5) != "%PDF-") falla(HttpStatusCode.BadRequest, "El archivo no es un PDF.")
            val actividad = datosActividad ?: falla(HttpStatusCode.BadRequest, "Faltan los datos de la actividad.")
            if (actividad.toString().length > 20_000) falla(HttpStatusCode.BadRequest, "Los datos de la actividad son demasiado largos.")

            val texto = Preauditoria.extraerTexto(bytes)
            val resultado = Preauditoria.analizar(ia, actividad, texto, s.config.maxCaracteresPdf)
            val titulo = (actividad["titulo"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.take(200)?.ifBlank { null } ?: "Actividad"
            val documento = PreauditoriaDoc(nuevoId(), usuario.id, titulo, nombreArchivo, ahora(), resultado)
            s.bd.preauditorias.insertOne(documento)
            call.respond(HttpStatusCode.Created, documento.aDto())
        }

        // Preauditorías propias, de la más reciente a la más antigua.
        get {
            val usuario = call.usuario()
            val lista = s.bd.preauditorias.find(Filters.eq("usuario", usuario.id)).sort(Sorts.descending("createdAt")).limit(30).toList()
            call.respond(lista.map { it.aDto() })
        }
    }
}
