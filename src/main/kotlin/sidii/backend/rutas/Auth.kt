package sidii.backend.rutas

import com.mongodb.MongoWriteException
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.origin
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import sidii.backend.ApiError
import sidii.backend.Contrasenas
import sidii.backend.Msg
import sidii.backend.Roles
import sidii.backend.Servicios
import sidii.backend.UsuarioDoc
import sidii.backend.aDto
import sidii.backend.ahora
import sidii.backend.esDuplicado
import sidii.backend.exigirSuperAdmin
import sidii.backend.falla
import sidii.backend.nuevoId
import sidii.backend.tokenBearer
import sidii.backend.usuario

@Serializable private data class Registro(val name: String? = null, val email: String? = null, val password: String? = null)
@Serializable private data class Acceso(val email: String? = null, val password: String? = null)
@Serializable private data class CambioContrasena(val contrasenaActual: String? = null, val nuevaContrasena: String? = null)
@Serializable private data class CambioRol(val role: String? = null)
@Serializable private data class RespuestaRegistro(val token: String, val name: String, val role: String)
@Serializable private data class RespuestaAcceso(val token: String, val role: String, val nombre: String)
@Serializable private data class Existe(val exists: Boolean)

fun normalizarCorreo(correo: String) = correo.trim().lowercase()

fun Route.rutasAuth(s: Servicios) = route("/api/auth") {
    val bd = s.bd

    get("/super-admin-exists") {
        call.respond(Existe(bd.usuarios.countDocuments(Filters.eq("role", Roles.SUPER_ADMIN)) > 0))
    }

    // Registro: el primer usuario se registra libremente y queda como SUPER_ADMIN;
    // después solo un ADMIN o SUPER_ADMIN con sesión puede registrar usuarios.
    post("/register") {
        val ip = call.request.origin.remoteHost
        if (s.intentos.bloqueado(ip)) falla(HttpStatusCode.TooManyRequests, "Demasiados intentos. Espera 15 minutos e inténtalo de nuevo.")
        val hayUsuarios = bd.usuarios.countDocuments() > 0
        if (hayUsuarios) {
            val actor = s.usuarioPorToken(call.tokenBearer())
                ?: run { s.intentos.registrarFallo(ip); falla(HttpStatusCode.Unauthorized, "No autorizado - inicia sesión de nuevo") }
            if (!actor.esAdmin) falla(HttpStatusCode.Forbidden, "Solo un administrador puede registrar usuarios.")
        }
        val datos = call.receive<Registro>()
        val nombre = datos.name?.trim().orEmpty()
        val correo = datos.email?.trim().orEmpty()
        if (nombre.isBlank() || correo.isBlank() || !correo.contains("@")) falla(HttpStatusCode.BadRequest, "Escribe el nombre y un correo válido.")
        Contrasenas.validar(datos.password)?.let { falla(HttpStatusCode.BadRequest, it) }

        val nuevo = UsuarioDoc(
            id = nuevoId(), name = nombre.take(120), email = correo.take(200), emailNorm = normalizarCorreo(correo),
            passwordHash = Contrasenas.hash(datos.password!!), role = if (hayUsuarios) Roles.USER else Roles.SUPER_ADMIN, createdAt = ahora(),
        )
        try {
            bd.usuarios.insertOne(nuevo)
        } catch (e: MongoWriteException) {
            if (e.esDuplicado()) falla(HttpStatusCode.BadRequest, "El usuario ya existe") else throw e
        }
        s.alertas.disparadores.usuarioRegistrado(nuevo)
        call.respond(RespuestaRegistro(s.tokens.firmar(nuevo), nuevo.name, nuevo.role))
    }

    post("/login") {
        val ip = call.request.origin.remoteHost
        if (s.intentos.bloqueado(ip)) falla(HttpStatusCode.TooManyRequests, "Demasiados intentos. Espera 15 minutos e inténtalo de nuevo.")
        val datos = call.receive<Acceso>()
        val usuario = datos.email?.let { bd.usuarios.find(Filters.eq("emailNorm", normalizarCorreo(it))).firstOrNull() }
        // Mismo mensaje en ambos casos: no se revela qué correos existen.
        if (usuario == null || datos.password == null || !Contrasenas.coincide(datos.password, usuario.passwordHash)) {
            s.intentos.registrarFallo(ip)
            falla(HttpStatusCode.BadRequest, "Correo o contraseña incorrectos")
        }
        call.respond(RespuestaAcceso(s.tokens.firmar(usuario), usuario.role, usuario.name))
    }

    authenticate("jwt") {
        put("/cambiar-contrasena") {
            val actor = call.usuario()
            val datos = call.receive<CambioContrasena>()
            if (datos.contrasenaActual.isNullOrEmpty() || datos.nuevaContrasena.isNullOrEmpty()) {
                falla(HttpStatusCode.BadRequest, "Debes proporcionar la contraseña actual y la nueva")
            }
            Contrasenas.validar(datos.nuevaContrasena)?.let { falla(HttpStatusCode.BadRequest, it) }
            val usuario = bd.usuarios.find(Filters.eq("_id", actor.id)).firstOrNull() ?: falla(HttpStatusCode.NotFound, "Usuario no encontrado")
            if (!Contrasenas.coincide(datos.contrasenaActual, usuario.passwordHash)) falla(HttpStatusCode.BadRequest, "La contraseña actual es incorrecta")
            bd.usuarios.updateOne(Filters.eq("_id", actor.id), Updates.set("passwordHash", Contrasenas.hash(datos.nuevaContrasena)))
            call.respond(Msg("Contraseña actualizada correctamente"))
        }

        get("/users") {
            call.exigirSuperAdmin()
            call.respond(bd.usuarios.find().map { it.aDto() }.toList())
        }

        put("/users/{id}/role") {
            val actor = call.exigirSuperAdmin()
            val rol = call.receive<CambioRol>().role
            if (rol != Roles.ADMIN && rol != Roles.USER) falla(HttpStatusCode.BadRequest, "Rol no válido")
            val objetivo = usuarioObjetivo(s, call.parameters["id"], actor.id)
            bd.usuarios.updateOne(Filters.eq("_id", objetivo.id), Updates.set("role", rol))
            val actualizado = objetivo.copy(role = rol)
            s.alertas.disparadores.rolCambiado(actualizado)
            call.respond(mapOf("msg" to "Rol actualizado a $rol"))
        }

        delete("/users/{id}") {
            val actor = call.exigirSuperAdmin()
            val objetivo = usuarioObjetivo(s, call.parameters["id"], actor.id)
            val registros = bd.registros.countDocuments(Filters.eq("usuario", objetivo.id))
            if (registros > 0) {
                falla(HttpStatusCode.Conflict, "No se puede eliminar: el usuario tiene $registros registro(s) de datos. Reasígnalos o elimínalos primero.")
            }
            bd.usuarios.deleteOne(Filters.eq("_id", objetivo.id))
            call.respond(Msg("Usuario eliminado correctamente"))
        }
    }
}

/** El SUPER_ADMIN no se puede degradar ni eliminar, ni tampoco la propia cuenta. */
private suspend fun usuarioObjetivo(s: Servicios, id: String?, actorId: String): UsuarioDoc {
    val usuario = id?.let { s.bd.usuarios.find(Filters.eq("_id", it)).firstOrNull() } ?: throw ApiError(HttpStatusCode.NotFound, "Usuario no encontrado")
    if (usuario.id == actorId) falla(HttpStatusCode.BadRequest, "No puedes modificar tu propia cuenta desde aquí.")
    if (usuario.role == Roles.SUPER_ADMIN) falla(HttpStatusCode.Forbidden, "La cuenta SUPER_ADMIN no se puede modificar ni eliminar.")
    return usuario
}
