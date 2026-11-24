package sidii.backend.rutas

import com.mongodb.client.model.Filters
import com.mongodb.client.model.ReplaceOptions
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.serialization.Serializable
import sidii.backend.AjustesDoc
import sidii.backend.BaseDatos
import sidii.backend.Periodos
import sidii.backend.PeriodosDto
import sidii.backend.Servicios
import sidii.backend.exigirSuperAdmin
import sidii.backend.falla
import sidii.backend.usuario

@Serializable private data class CambioPeriodo(val index: Int? = null, val habilitado: Boolean? = null)

suspend fun BaseDatos.periodosForzados(): List<Int> =
    ajustes.find(Filters.eq("_id", "ajustes")).firstOrNull()?.forcedPeriods.orEmpty()

private fun respuesta(forzados: List<Int>, msg: String? = null): PeriodosDto {
    val actual = Periodos.actual()
    return PeriodosDto(actual, forzados, (listOf(actual) + forzados).distinct(), msg)
}

/** El periodo vigente se abre solo; SUPER_ADMIN puede habilitar otros (se guardan en la base). */
fun Route.rutasPeriodos(s: Servicios) = authenticate("jwt") {
    route("/api/periods") {
        get {
            call.usuario()
            call.respond(respuesta(s.bd.periodosForzados()))
        }
        put {
            val actor = call.exigirSuperAdmin()
            val datos = call.receive<CambioPeriodo>()
            val indice = datos.index
            val habilitado = datos.habilitado
            if (indice == null || indice !in 0..2 || habilitado == null) falla(HttpStatusCode.BadRequest, "Datos inválidos")
            if (indice == Periodos.actual()) falla(HttpStatusCode.BadRequest, "El periodo vigente se activa automáticamente.")
            val actuales = s.bd.periodosForzados()
            val nuevos = if (habilitado) (actuales + indice).distinct().sorted() else actuales - indice
            s.bd.ajustes.replaceOne(Filters.eq("_id", "ajustes"), AjustesDoc(forcedPeriods = nuevos), ReplaceOptions().upsert(true))
            if (habilitado != (indice in actuales)) s.alertas.disparadores.periodoForzado(indice, habilitado, actor.name)
            call.respond(respuesta(nuevos, "Periodo $indice actualizado a $habilitado"))
        }
    }
}
