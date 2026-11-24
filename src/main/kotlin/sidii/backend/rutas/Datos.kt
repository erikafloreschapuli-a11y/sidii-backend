package sidii.backend.rutas

import com.mongodb.MongoWriteException
import com.mongodb.client.model.Filters
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bson.conversions.Bson
import sidii.backend.Msg
import sidii.backend.Periodos
import sidii.backend.PeriodoDoc
import sidii.backend.RegistroDoc
import sidii.backend.SemaforoDto
import sidii.backend.Semaforo
import sidii.backend.Servicios
import sidii.backend.TIPOS_DATO
import sidii.backend.UsuarioSesion
import sidii.backend.aDto
import sidii.backend.ahora
import sidii.backend.esDuplicado
import sidii.backend.falla
import sidii.backend.nuevoId
import sidii.backend.usuario

@Serializable private data class Guardado(val msg: String, val semaforo: SemaforoDto? = null)
@Serializable private data class Subtipos(val subtipos: List<String>)
@Serializable private data class Atencion(
    val _id: String, val tipo: String, val subtipo: String, val indicador: String,
    val porcentaje: Double?, val nivel: String, val clave: String, val color: String, val hex: String, val tinta: String,
)
@Serializable private data class Resumen(val total: Int, val resumen: Map<String, Int>, val atencion: List<Atencion>)

/** Campos que el usuario puede capturar; nunca se acepta `usuario` ni campos internos desde el cliente. */
private class CamposRegistro(
    val tipo: String?, val subtipo: String?, val resumen: String?, val indicador: String?, val periodos: List<PeriodoDoc>?,
)

private fun leerCampos(cuerpo: JsonObject, parcial: Boolean): CamposRegistro {
    fun texto(campo: String) = cuerpo[campo]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }?.trim()?.take(500)

    val tipo = texto("tipo")
    if (!parcial || cuerpo.containsKey("tipo")) {
        if (tipo !in TIPOS_DATO) falla(HttpStatusCode.BadRequest, "Selecciona un tipo de dato válido.")
    }
    val periodos = if (!parcial || cuerpo.containsKey("periodos")) {
        val lista = cuerpo["periodos"] as? JsonArray ?: falla(HttpStatusCode.BadRequest, "Los periodos no tienen un formato válido.")
        if (lista.size > 3) falla(HttpStatusCode.BadRequest, "Los periodos no tienen un formato válido.")
        lista.map { elemento ->
            val obj = runCatching { elemento.jsonObject }.getOrNull() ?: falla(HttpStatusCode.BadRequest, "Los periodos no tienen un formato válido.")
            fun numero(campo: String): Double {
                val valor = obj[campo] ?: return 0.0
                val n = runCatching { valor.jsonPrimitive.doubleOrNull ?: valor.jsonPrimitive.contentOrNull?.ifBlank { "0" }?.toDouble() }.getOrNull()
                if (n == null || n.isNaN() || n < 0) falla(HttpStatusCode.BadRequest, "Programado y realizado deben ser números mayores o iguales a 0.")
                return n
            }
            PeriodoDoc(obj["nombre"]?.jsonPrimitive?.contentOrNull?.trim()?.take(60).orEmpty(), numero("programado"), numero("realizado"))
        }
    } else null
    return CamposRegistro(tipo, texto("subtipo"), texto("resumen"), texto("indicador"), periodos)
}

private fun puedeModificar(registro: RegistroDoc, actor: UsuarioSesion) = registro.usuario == actor.id || actor.esAdmin

fun Route.rutasDatos(s: Servicios) = authenticate("jwt") {
    route("/api/data") {
        val bd = s.bd

        post("/guardar") {
            val actor = call.usuario()
            val operacion = call.request.header("X-SIDII-Operation-Id")?.trim()?.ifBlank { null }
            if (operacion != null && operacion.length > 100) falla(HttpStatusCode.BadRequest, "Identificador de operación no válido")
            if (operacion != null && bd.registros.find(Filters.and(Filters.eq("usuario", actor.id), Filters.eq("operationId", operacion))).firstOrNull() != null) {
                return@post call.respond(HttpStatusCode.OK, Guardado("Datos guardados correctamente"))
            }
            val campos = leerCampos(call.receive<JsonObject>(), parcial = false)
            val momento = ahora()
            val registro = RegistroDoc(
                id = nuevoId(), usuario = actor.id, tipo = campos.tipo!!, subtipo = campos.subtipo.orEmpty(),
                resumen = campos.resumen.orEmpty(), indicador = campos.indicador.orEmpty(), anio = Periodos.anioActual(),
                periodos = campos.periodos.orEmpty(), operationId = operacion, createdAt = momento, updatedAt = momento,
            )
            try {
                bd.registros.insertOne(registro)
            } catch (e: MongoWriteException) {
                if (operacion != null && e.esDuplicado()) return@post call.respond(HttpStatusCode.OK, Guardado("Datos guardados correctamente"))
                throw e
            }
            s.alertas.disparadores.datoGuardado(registro)
            call.respond(HttpStatusCode.Created, Guardado("Datos guardados correctamente", Semaforo.evaluar(registro.periodos).aDto()))
        }

        // ADMIN y SUPER_ADMIN ven todos los registros; USER solo los suyos. Filtros: ?tipo= &subtipo= &nivel=
        get {
            val actor = call.usuario()
            val filtros = mutableListOf<Bson>()
            if (!actor.esAdmin) filtros += Filters.eq("usuario", actor.id)
            call.request.queryParameters["tipo"]?.ifBlank { null }?.let { filtros += Filters.eq("tipo", it) }
            call.request.queryParameters["subtipo"]?.ifBlank { null }?.let { filtros += Filters.eq("subtipo", it) }
            val consulta = if (filtros.isEmpty()) Filters.empty() else Filters.and(filtros)
            val nivel = call.request.queryParameters["nivel"]?.ifBlank { null }
            val lista = bd.registros.find(consulta).toList().map { it.aDto() }
            call.respond(if (nivel == null) lista else lista.filter { it.semaforo.global.clave == nivel })
        }

        get("/tipos") {
            call.usuario()
            call.respond(bd.registros.distinct<String>("tipo", Filters.empty()).toList())
        }

        get("/subtipos/{tipo}") {
            call.usuario()
            call.respond(Subtipos(bd.registros.distinct<String>("subtipo", Filters.eq("tipo", call.parameters["tipo"])).toList().filter { it.isNotBlank() }))
        }

        // Cuántos indicadores hay en cada nivel y cuáles requieren atención (rojo y naranja, del menor al mayor cumplimiento).
        get("/semaforo/resumen") {
            call.usuario()
            val evaluados = bd.registros.find().toList().map { it to Semaforo.evaluar(it.periodos).global }
            val cuenta = (Semaforo.NIVELES + Semaforo.SIN_META).associate { nivel -> nivel.clave to evaluados.count { it.second.clave == nivel.clave } }
            val atencion = evaluados.filter { Semaforo.requiereAtencion(it.second) }.sortedBy { it.second.porcentaje ?: 0.0 }.map { (r, n) ->
                Atencion(r.id, r.tipo, r.subtipo, r.indicador, n.porcentaje, n.nombre, n.clave, n.color, n.hex, n.tinta)
            }
            call.respond(Resumen(evaluados.size, cuenta, atencion))
        }

        put("/{id}") {
            val actor = call.usuario()
            val registro = bd.registros.find(Filters.eq("_id", call.parameters["id"])).firstOrNull() ?: falla(HttpStatusCode.NotFound, "Registro no encontrado")
            if (!puedeModificar(registro, actor)) falla(HttpStatusCode.Forbidden, "Solo puedes editar tus propios registros.")
            val campos = leerCampos(call.receive<JsonObject>(), parcial = true)
            val actualizado = registro.copy(
                tipo = campos.tipo ?: registro.tipo,
                subtipo = campos.subtipo ?: registro.subtipo,
                resumen = campos.resumen ?: registro.resumen,
                indicador = campos.indicador ?: registro.indicador,
                periodos = campos.periodos ?: registro.periodos,
                updatedAt = ahora(),
            )
            bd.registros.replaceOne(Filters.eq("_id", registro.id), actualizado)
            s.alertas.disparadores.datoActualizado(actualizado, actor)
            call.respond(actualizado.aDto())
        }

        delete("/{id}") {
            val actor = call.usuario()
            val registro = bd.registros.find(Filters.eq("_id", call.parameters["id"])).firstOrNull() ?: falla(HttpStatusCode.NotFound, "Registro no encontrado")
            if (!puedeModificar(registro, actor)) falla(HttpStatusCode.Forbidden, "Solo puedes eliminar tus propios registros.")
            bd.registros.deleteOne(Filters.eq("_id", registro.id))
            s.alertas.disparadores.datoEliminado(registro, actor)
            call.respond(Msg("Registro eliminado"))
        }
    }
}
