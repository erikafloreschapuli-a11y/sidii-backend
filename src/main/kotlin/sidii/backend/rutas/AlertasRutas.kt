package sidii.backend.rutas

import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import sidii.backend.AlertaDto
import sidii.backend.Msg
import sidii.backend.Servicios
import sidii.backend.alertas.Catalogo
import sidii.backend.falla
import sidii.backend.usuario

@Serializable private data class Accion(val accion: String? = null, val comentario: String? = null)
@Serializable private data class RespuestaAccion(val msg: String, val alerta: AlertaDto)
@Serializable private data class ResumenAlertas(val total: Int, val porSeveridad: Map<String, Int>)

fun Route.rutasAlertas(s: Servicios) = authenticate("jwt") {
    route("/api/alertas") {
        val col = s.bd.alertas

        // Bandeja: ?filtro=activas|todas&limite=1..200
        get {
            val usuario = call.usuario()
            val limite = call.request.queryParameters["limite"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
            call.respond(s.alertas.bandeja(usuario, call.request.queryParameters["filtro"] == "todas", limite))
        }

        // Contador de alertas sin leer (activas o avisos), por severidad.
        get("/resumen") {
            val usuario = call.usuario()
            val pendientes = col.find(Filters.and(
                Filters.eq("destinatarios", usuario.id),
                Filters.ne("leidaPor", usuario.id),
                Filters.or(Filters.eq("activa", true), Filters.eq("estado", "informativa")),
            )).toList()
            call.respond(ResumenAlertas(pendientes.size, pendientes.groupingBy { it.severidad }.eachCount()))
        }

        post("/leidas") {
            val usuario = call.usuario()
            col.updateMany(Filters.eq("destinatarios", usuario.id), Updates.addToSet("leidaPor", usuario.id))
            call.respond(Msg("Todas las alertas se marcaron como leídas."))
        }

        post("/{id}/leida") {
            val usuario = call.usuario()
            val resultado = col.updateOne(Filters.and(Filters.eq("_id", call.parameters["id"]), Filters.eq("destinatarios", usuario.id)), Updates.addToSet("leidaPor", usuario.id))
            if (resultado.matchedCount == 0L) falla(HttpStatusCode.NotFound, "La alerta no existe.")
            call.respond(Msg("Alerta marcada como leída."))
        }

        post("/{id}/accion") {
            val usuario = call.usuario()
            val datos = call.receive<Accion>()
            val accion = datos.accion?.takeIf { it in Catalogo.ACCIONES } ?: falla(HttpStatusCode.BadRequest, "Acción no válida.")
            val (mensaje, alerta) = s.alertas.ejecutar(call.parameters["id"].orEmpty(), accion, usuario, datos.comentario)
            call.respond(RespuestaAccion(mensaje, s.alertas.aDto(alerta, usuario)))
        }
    }
}
