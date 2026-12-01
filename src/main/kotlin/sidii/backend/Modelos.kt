package sidii.backend

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.bson.types.ObjectId
import java.time.Instant

fun nuevoId(): String = ObjectId().toHexString()
fun ahora(): Long = System.currentTimeMillis()
fun iso(ms: Long?): String? = ms?.let { Instant.ofEpochMilli(it).toString() }

object Roles {
    const val SUPER_ADMIN = "SUPER_ADMIN"
    const val ADMIN = "ADMIN"
    const val USER = "USER"
    fun esAdmin(rol: String) = rol == SUPER_ADMIN || rol == ADMIN
}

val TIPOS_DATO = listOf("componente", "actividad", "fin", "proposito")

// ------------------------------------------------------------------ Documentos de MongoDB

@Serializable
data class UsuarioDoc(
    @SerialName("_id") val id: String,
    val name: String,
    val email: String,
    val emailNorm: String,
    val passwordHash: String,
    val role: String,
    val createdAt: Long,
)

@Serializable
data class PeriodoDoc(val nombre: String, val programado: Double = 0.0, val realizado: Double = 0.0)

@Serializable
data class RegistroDoc(
    @SerialName("_id") val id: String,
    val usuario: String,
    val tipo: String,
    val subtipo: String = "",
    val resumen: String = "",
    val indicador: String = "",
    val anio: Int,
    val periodos: List<PeriodoDoc> = emptyList(),
    val operationId: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

/** Documento único de ajustes del sistema. */
@Serializable
data class AjustesDoc(
    @SerialName("_id") val id: String = "ajustes",
    val forcedPeriods: List<Int> = emptyList(),
)

@Serializable
data class HistorialDoc(
    val accion: String,
    val usuario: String? = null,
    val via: String = "sistema",
    val comentario: String? = null,
    val fecha: Long,
)

/** Datos adicionales de una alerta (todos opcionales). */
@Serializable
data class MetaAlerta(
    val indicador: String? = null,
    val tipoDato: String? = null,
    val subtipo: String? = null,
    val periodoNombre: String? = null,
    val programado: Double? = null,
    val realizado: Double? = null,
    val porcentaje: Double? = null,
    val nivel: String? = null,
    val responsableNombre: String? = null,
    val alertaOrigen: String? = null,
    val usuarioId: String? = null,
    val nombre: String? = null,
    val llavePeriodo: String? = null,
    val diasRestantes: Int? = null,
    val solicitante: String? = null,
    val actorNombre: String? = null,
)

@Serializable
data class AlertaDoc(
    @SerialName("_id") val id: String,
    val tipo: String,
    val severidad: String,
    val titulo: String,
    val mensaje: String,
    val destinatarios: List<String>,
    val responsable: String? = null,
    val dato: String? = null,
    val periodoIndex: Int? = null,
    /** Llave de deduplicación: solo una alerta activa por clave. */
    val clave: String,
    /** Valores que provocaron la alerta; evita repetir una alerta cerrada con los mismos datos. */
    val firma: String? = null,
    val estado: String,
    val activa: Boolean,
    val metadata: MetaAlerta = MetaAlerta(),
    val pospuestaHasta: Long? = null,
    val prorrogaHasta: Long? = null,
    val leidaPor: List<String> = emptyList(),
    val historial: List<HistorialDoc> = emptyList(),
    /** Control de concurrencia: si dos personas actúan a la vez, la segunda recibe 409. */
    val version: Int = 0,
    val createdAt: Long,
    val updatedAt: Long,
)

// ------------------------------------------------------------------ Respuestas de la API

@Serializable
data class Msg(val msg: String)

@Serializable
data class UsuarioDto(@SerialName("_id") val id: String, val name: String, val email: String, val role: String, val createdAt: String?)

fun UsuarioDoc.aDto() = UsuarioDto(id, name, email, role, iso(createdAt))

@Serializable
data class NivelDto(
    val porcentaje: Double?,
    val clave: String,
    val nombre: String,
    val color: String,
    val hex: String,
    val tinta: String,
    val texto: String,
)

@Serializable
data class SemaforoDto(val periodos: List<NivelDto>, val global: NivelDto)

@Serializable
data class RegistroDto(
    @SerialName("_id") val id: String,
    val usuario: String,
    val tipo: String,
    val subtipo: String,
    val resumen: String,
    val indicador: String,
    val anio: Int,
    val periodos: List<PeriodoDoc>,
    val createdAt: String?,
    val updatedAt: String?,
    val semaforo: SemaforoDto,
)

fun RegistroDoc.aDto() = RegistroDto(id, usuario, tipo, subtipo, resumen, indicador, anio, periodos, iso(createdAt), iso(updatedAt), Semaforo.evaluar(periodos).aDto())

@Serializable
data class PeriodosDto(val currentPeriod: Int, val forcedPeriods: List<Int>, val activePeriods: List<Int>, val msg: String? = null)

@Serializable
data class AccionDto(val id: String, val titulo: String, val modo: String, val vista: String? = null)

@Serializable
data class HistorialDto(val accion: String, val via: String, val fecha: String?, val comentario: String? = null)

@Serializable
data class AlertaDto(
    val id: String,
    val tipo: String,
    val etiqueta: String,
    val severidad: String,
    val titulo: String,
    val mensaje: String,
    val estado: String,
    val activa: Boolean,
    val periodoIndex: Int?,
    val metadata: MetaAlerta,
    val prorrogaHasta: String?,
    val pospuestaHasta: String?,
    val creada: String?,
    val actualizada: String?,
    val leida: Boolean,
    val acciones: List<AccionDto>,
    val historial: List<HistorialDto>,
)

// ------------------------------------------------------------------ Preauditoría con IA

@Serializable
data class Hallazgo(
    val categoria: String,
    val gravedad: String,
    val titulo: String,
    val detalle: String,
    val fuente: String,
    val cita: String = "",
)

@Serializable
data class ResultadoPreauditoria(
    val nivelRelacion: String,
    val resumen: String,
    val hallazgos: List<Hallazgo>,
    val recomendaciones: List<String>,
    val limitaciones: List<String>,
    val modelo: String,
    val caracteresAnalizados: Int,
    val aviso: String,
)

@Serializable
data class PreauditoriaDoc(
    @SerialName("_id") val id: String,
    val usuario: String,
    val actividad: String,
    val archivo: String,
    val createdAt: Long,
    val resultado: ResultadoPreauditoria,
)

@Serializable
data class PreauditoriaDto(val id: String, val actividad: String, val archivo: String, val fecha: String?, val resultado: ResultadoPreauditoria)

fun PreauditoriaDoc.aDto() = PreauditoriaDto(id, actividad, archivo, iso(createdAt), resultado)
