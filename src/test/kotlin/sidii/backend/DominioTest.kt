package sidii.backend

import sidii.backend.alertas.Evaluador
import sidii.backend.alertas.msHasta
import java.time.Instant
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SemaforoTest {
    @Test fun nivelesPorPorcentaje() {
        listOf(50.0 to "insuficiente", 75.0 to "moderado", 85.0 to "adecuado", 100.0 to "aceptable", 110.0 to "aceptable", 115.0 to "excedido")
            .forEach { (real, clave) -> assertEquals(clave, Semaforo.calcular(real, 100.0).clave, "$real %") }
        assertEquals("sin_meta", Semaforo.calcular(5.0, 0.0).clave)
        assertEquals(110.0, Semaforo.calcular(11.0, 10.0).porcentaje)
        assertEquals("aceptable", Semaforo.calcular(11.0, 10.0).clave)
    }

    @Test fun globalSumaLosPeriodos() {
        val r = Semaforo.evaluar(listOf(PeriodoDoc("Enero - Abril", 10.0, 3.0), PeriodoDoc("Mayo - Agosto", 10.0, 17.0)))
        assertEquals(listOf("insuficiente", "excedido"), r.periodos.map { it.clave })
        assertEquals("aceptable", r.global.clave)
    }
}

class PeriodosTest {
    @Test fun zonaHorariaDeMexico() {
        assertEquals(2, Periodos.actual(Instant.parse("2027-01-01T05:00:00Z"))) // aún 31 de diciembre en México
        assertEquals(0, Periodos.actual(Instant.parse("2027-01-01T07:00:00Z")))
        assertEquals(7, Periodos.diasParaCierre(Instant.parse("2026-12-24T15:00:00Z")))
        assertTrue(Periodos.esInicioDePeriodo(Instant.parse("2026-09-01T15:00:00Z")))
    }

    @Test fun proximaEjecucionDiaria() {
        val antes = ZonedDateTime.of(2026, 11, 24, 7, 30, 0, 0, Periodos.ZONA)
        assertEquals(30 * 60 * 1000L, msHasta(8, antes))
        val despues = ZonedDateTime.of(2026, 11, 24, 9, 0, 0, 0, Periodos.ZONA)
        assertEquals(23 * 60 * 60 * 1000L, msHasta(8, despues))
    }
}

class EvaluadorTest {
    private fun registro(anio: Int, vararg periodos: PeriodoDoc) =
        RegistroDoc(id = "r", usuario = "u", tipo = "fin", anio = anio, periodos = periodos.toList(), createdAt = 0, updatedAt = 0)

    @Test fun soloNivelesQueRequierenAtencion() {
        val noviembre = Instant.parse("2026-11-18T18:00:00Z")
        val hallazgos = Evaluador.hallazgos(registro(2026,
            PeriodoDoc("Enero - Abril", 10.0, 7.5), PeriodoDoc("Mayo - Agosto", 10.0, 8.5), PeriodoDoc("Septiembre - Diciembre", 0.0, 3.0)), noviembre)
        assertEquals(listOf("SEMAFORO_NARANJA", "DATO_INCONSISTENTE"), hallazgos.map { it.tipo })
    }

    @Test fun periodoVigenteSinAvanceNoAlertaPeroAnioAnteriorSi() {
        val enero = Instant.parse("2027-01-10T18:00:00Z")
        val periodos = arrayOf(PeriodoDoc("Enero - Abril", 10.0, 0.0), PeriodoDoc("Mayo - Agosto", 0.0, 0.0), PeriodoDoc("Septiembre - Diciembre", 10.0, 0.0))
        assertEquals(emptyList(), Evaluador.hallazgos(registro(2027, *periodos), enero).map { it.tipo })
        assertEquals(listOf("SEMAFORO_ROJO:0", "SEMAFORO_ROJO:2"), Evaluador.hallazgos(registro(2026, *periodos), enero).map { "${it.tipo}:${it.periodoIndex}" })
    }
}
