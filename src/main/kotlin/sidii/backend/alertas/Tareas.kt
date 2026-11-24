package sidii.backend.alertas

import io.ktor.server.application.Application
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import sidii.backend.Periodos
import java.time.Duration
import java.time.ZonedDateTime

private val registro = LoggerFactory.getLogger("tareas")

/** Milisegundos hasta la próxima ejecución a la hora indicada (hora de México). */
fun msHasta(hora: Int, ahora: ZonedDateTime = ZonedDateTime.now(Periodos.ZONA)): Long {
    var siguiente = ahora.withHour(hora).withMinute(0).withSecond(0).withNano(0)
    if (!siguiente.isAfter(ahora)) siguiente = siguiente.plusDays(1)
    return Duration.between(ahora, siguiente).toMillis()
}

/**
 * Tareas en segundo plano:
 * - Al arrancar y cada día a las 8:00 (México): semáforos, avisos de cierre e inicio de cuatrimestre.
 * - Cada 15 minutos: recordatorios pospuestos y prórrogas vencidas.
 */
fun Application.iniciarTareas(motor: MotorAlertas) {
    launch {
        delay(10_000)
        runCatching { registro.info("Revisión al iniciar: ${motor.revisionGeneral()}") }.onFailure { registro.error("Falló la revisión inicial", it) }
        while (true) {
            delay(msHasta(8))
            runCatching { registro.info("Revisión diaria: ${motor.revisionGeneral()}") }.onFailure { registro.error("Falló la revisión diaria", it) }
        }
    }
    launch {
        while (true) {
            delay(15 * 60 * 1000L)
            runCatching { motor.reactivarVencidas() }.onFailure { registro.error("Falló la reactivación de alertas", it) }
        }
    }
}
