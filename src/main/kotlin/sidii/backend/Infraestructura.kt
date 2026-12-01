package sidii.backend

import at.favre.lib.crypto.bcrypt.BCrypt
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.mongodb.MongoWriteException
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.kotlin.client.coroutine.MongoClient
import com.mongodb.kotlin.client.coroutine.MongoDatabase
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import org.slf4j.LoggerFactory
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

// ------------------------------------------------------------------ Errores

/** Error que llega al usuario como `{ "msg": "..." }` con el código indicado. */
class ApiError(val status: HttpStatusCode, mensaje: String) : RuntimeException(mensaje)

fun falla(status: HttpStatusCode, mensaje: String): Nothing = throw ApiError(status, mensaje)

fun MongoWriteException.esDuplicado() = error.code == 11000

private val registro = LoggerFactory.getLogger("sidii")

fun Application.configurarErrores() {
    install(StatusPages) {
        exception<ApiError> { call, error -> call.respond(error.status, Msg(error.message ?: "Error")) }
        exception<BadRequestException> { call, _ -> call.respond(HttpStatusCode.BadRequest, Msg("Los datos enviados no tienen un formato válido.")) }
        exception<Throwable> { call, error ->
            registro.error("Error no controlado en ${call.request.local.uri}", error)
            call.respond(HttpStatusCode.InternalServerError, Msg("Error interno del servidor."))
        }
        status(HttpStatusCode.NotFound) { call, _ -> call.respond(HttpStatusCode.NotFound, Msg("Ruta no encontrada")) }
    }
}

// ------------------------------------------------------------------ Seguridad

object Contrasenas {
    const val LONGITUD_MINIMA = 8
    fun hash(contrasena: String): String = BCrypt.withDefaults().hashToString(10, contrasena.toCharArray())
    fun coincide(contrasena: String, hash: String): Boolean = BCrypt.verifyer().verify(contrasena.toCharArray(), hash).verified
    fun validar(contrasena: String?): String? =
        if (contrasena == null || contrasena.length < LONGITUD_MINIMA) "La contraseña debe tener al menos $LONGITUD_MINIMA caracteres." else null
}

class Tokens(secreto: String) {
    private val algoritmo = Algorithm.HMAC256(secreto)
    val verificador = JWT.require(algoritmo).withIssuer(EMISOR).build()

    fun firmar(usuario: UsuarioDoc): String = JWT.create()
        .withIssuer(EMISOR)
        .withClaim("id", usuario.id)
        .withClaim("role", usuario.role)
        .withExpiresAt(Date(ahora() + 24 * 60 * 60 * 1000L))
        .sign(algoritmo)

    /** Devuelve el id del usuario si el token es válido. */
    fun idDe(token: String): String? = runCatching { verificador.verify(token).getClaim("id").asString() }.getOrNull()

    companion object { const val EMISOR = "sidii-backend" }
}

/** Cuenta intentos fallidos de acceso por IP (solo los fallidos, así un administrador que registra a varias personas no se bloquea). */
class LimiteIntentos(private val maximo: Int, private val ventanaMs: Long = 15 * 60 * 1000L) {
    private val fallos = ConcurrentHashMap<String, MutableList<Long>>()

    private fun recientes(ip: String): MutableList<Long> {
        val lista = fallos.getOrPut(ip) { mutableListOf() }
        synchronized(lista) { lista.removeAll { it < ahora() - ventanaMs } }
        return lista
    }

    fun bloqueado(ip: String) = recientes(ip).let { synchronized(it) { it.size >= maximo } }
    fun registrarFallo(ip: String) { recientes(ip).let { synchronized(it) { it.add(ahora()) } } }
}

// ------------------------------------------------------------------ Base de datos

class BaseDatos(val db: MongoDatabase) {
    val usuarios = db.getCollection<UsuarioDoc>("usuarios")
    val registros = db.getCollection<RegistroDoc>("registros")
    val ajustes = db.getCollection<AjustesDoc>("ajustes")
    val alertas = db.getCollection<AlertaDoc>("alertas")
    val preauditorias = db.getCollection<PreauditoriaDoc>("preauditorias")

    suspend fun crearIndices() {
        usuarios.createIndex(Indexes.ascending("emailNorm"), IndexOptions().unique(true))
        // Solo puede existir un SUPER_ADMIN.
        usuarios.createIndex(Indexes.ascending("role"), IndexOptions().unique(true).name("un_super_admin")
            .partialFilterExpression(Filters.eq("role", Roles.SUPER_ADMIN)))
        registros.createIndex(Indexes.ascending("usuario", "operationId"), IndexOptions().unique(true).name("operacion_offline")
            .partialFilterExpression(Filters.exists("operationId")))
        registros.createIndex(Indexes.ascending("tipo"))
        alertas.createIndex(Indexes.ascending("clave"), IndexOptions().unique(true).name("clave_activa")
            .partialFilterExpression(Filters.eq("activa", true)))
        alertas.createIndex(Indexes.compoundIndex(Indexes.ascending("destinatarios"), Indexes.descending("updatedAt")))
        alertas.createIndex(Indexes.ascending("dato", "activa"))
        preauditorias.createIndex(Indexes.compoundIndex(Indexes.ascending("usuario"), Indexes.descending("createdAt")))
    }

    companion object {
        fun conectar(uri: String, nombre: String): Pair<MongoClient, BaseDatos> {
            val cliente = MongoClient.create(uri)
            return cliente to BaseDatos(cliente.getDatabase(nombre))
        }
    }
}
