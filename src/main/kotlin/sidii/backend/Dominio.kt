package sidii.backend

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.roundToLong

/** Nivel del semáforo de cumplimiento. */
data class Nivel(
    val clave: String,
    val nombre: String,
    val color: String,
    val hex: String,
    val tinta: String,
    val texto: String,
    val porcentaje: Double? = null,
) {
    fun aDto() = NivelDto(porcentaje, clave, nombre, color, hex, tinta, texto)
}

data class SemaforoRegistro(val periodos: List<Nivel>, val global: Nivel) {
    fun aDto() = SemaforoDto(periodos.map { it.aDto() }, global.aDto())
}

/**
 * Semáforo de cumplimiento = realizado ÷ programado × 100.
 * Mismos rangos que la app Android (core/Semaforo.kt), así la app y el servidor siempre coinciden.
 */
object Semaforo {
    val INSUFICIENTE = Nivel("insuficiente", "Insuficiente", "rojo", "#c62828", "#ffffff", "Muy por debajo de la meta; es lo primero que hay que revisar.")
    val MODERADO = Nivel("moderado", "Moderado", "naranja", "#ef6c00", "#ffffff", "Por debajo del mínimo aceptable; hay que acelerar el avance.")
    val ADECUADO = Nivel("adecuado", "Adecuado", "amarillo", "#f9a825", "#18181b", "Cerca de la meta, pero todavía le falta un poco.")
    val ACEPTABLE = Nivel("aceptable", "Aceptable", "verde", "#2e7d32", "#ffffff", "Cumple con lo que se programó.")
    val EXCEDIDO = Nivel("excedido", "Excedido", "azul", "#1565c0", "#ffffff", "Superó la meta; conviene revisar si se programó muy baja.")
    val SIN_META = Nivel("sin_meta", "Sin meta", "gris", "#71717a", "#ffffff", "No hay meta programada, no se puede calcular.")
    val NIVELES = listOf(INSUFICIENTE, MODERADO, ADECUADO, ACEPTABLE, EXCEDIDO)

    private fun redondear(valor: Double, decimales: Int): Double {
        var factor = 1.0
        repeat(decimales) { factor *= 10 }
        return (valor * factor).roundToLong() / factor
    }

    fun calcular(realizado: Double, programado: Double): Nivel {
        if (programado <= 0.0) return SIN_META
        val porcentaje = redondear(realizado / programado * 100, 6)
        val nivel = when {
            porcentaje < 70 -> INSUFICIENTE
            porcentaje < 80 -> MODERADO
            porcentaje < 90 -> ADECUADO
            porcentaje <= 110 -> ACEPTABLE
            else -> EXCEDIDO
        }
        return nivel.copy(porcentaje = redondear(porcentaje, 1))
    }

    fun evaluar(periodos: List<PeriodoDoc>): SemaforoRegistro {
        val porPeriodo = periodos.map { calcular(it.realizado, it.programado) }
        return SemaforoRegistro(porPeriodo, calcular(periodos.sumOf { it.realizado }, periodos.sumOf { it.programado }))
    }

    fun requiereAtencion(nivel: Nivel) = nivel.clave == INSUFICIENTE.clave || nivel.clave == MODERADO.clave

    fun formato(valor: Double): String = if (valor % 1.0 == 0.0) valor.toLong().toString() else valor.toString()
}

/** Cuatrimestres, siempre en la zona horaria de México. */
object Periodos {
    val NOMBRES = listOf("Enero - Abril", "Mayo - Agosto", "Septiembre - Diciembre")
    val ZONA: ZoneId = ZoneId.of("America/Mexico_City")

    fun fecha(ahora: Instant = Instant.now()): LocalDate = LocalDate.ofInstant(ahora, ZONA)
    fun actual(ahora: Instant = Instant.now()): Int = (fecha(ahora).monthValue - 1) / 4
    fun anioActual(ahora: Instant = Instant.now()): Int = fecha(ahora).year

    fun diasParaCierre(ahora: Instant = Instant.now()): Int {
        val hoy = fecha(ahora)
        val mesFinal = ((hoy.monthValue - 1) / 4 + 1) * 4
        return ChronoUnit.DAYS.between(hoy, YearMonth.of(hoy.year, mesFinal).atEndOfMonth()).toInt()
    }

    fun esInicioDePeriodo(ahora: Instant = Instant.now()): Boolean =
        fecha(ahora).let { it.dayOfMonth == 1 && it.monthValue in setOf(1, 5, 9) }

    fun indice(nombre: String, posicion: Int): Int = NOMBRES.indexOf(nombre.trim()).takeIf { it >= 0 } ?: posicion
}
