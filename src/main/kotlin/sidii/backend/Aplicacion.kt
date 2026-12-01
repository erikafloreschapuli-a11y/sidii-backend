package sidii.backend

import com.mongodb.client.model.Filters
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.auth.principal
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.request.contentLength
import io.ktor.server.request.header
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import sidii.backend.alertas.MotorAlertas
import sidii.backend.alertas.iniciarTareas
import sidii.backend.rutas.rutasAlertas
import sidii.backend.rutas.rutasAuth
import sidii.backend.rutas.rutasDatos
import sidii.backend.rutas.rutasPeriodos
import sidii.backend.rutas.rutasIa
import sidii.backend.ia.ClienteGroq
import sidii.backend.ia.ContadorDiario
import sidii.backend.ia.ModeloIA

/** Usuario autenticado en la petición actual (siempre leído de la base, así un cambio de rol aplica de inmediato). */
data class UsuarioSesion(val id: String, val role: String, val name: String, val email: String) {
    val esAdmin get() = Roles.esAdmin(role)
    val esSuperAdmin get() = role == Roles.SUPER_ADMIN
}

/** Dependencias compartidas por las rutas. */
class Servicios(val config: Config, val bd: BaseDatos, val ia: ModeloIA? = ClienteGroq.desde(config)) {
    val tokens = Tokens(config.jwtSecreto)
    val intentos = LimiteIntentos(config.maxIntentosAcceso)
    val alertas = MotorAlertas(bd, config)
    val preguntasIa = ContadorDiario(config.maxPreguntasDia)

    suspend fun usuarioPorToken(token: String?): UsuarioSesion? {
        val id = token?.let(tokens::idDe) ?: return null
        return bd.usuarios.find(Filters.eq("_id", id)).firstOrNull()?.let { UsuarioSesion(it.id, it.role, it.name, it.email) }
    }
}

val jsonApi = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

fun ApplicationCall.usuario(): UsuarioSesion = principal<UsuarioSesion>() ?: falla(HttpStatusCode.Unauthorized, "No autorizado")

fun ApplicationCall.exigirAdmin(): UsuarioSesion = usuario().also { if (!it.esAdmin) falla(HttpStatusCode.Forbidden, "No autorizado") }

fun ApplicationCall.exigirSuperAdmin(): UsuarioSesion = usuario().also { if (!it.esSuperAdmin) falla(HttpStatusCode.Forbidden, "No autorizado - Solo SUPER_ADMIN") }

fun ApplicationCall.tokenBearer(): String? = request.header("Authorization")?.removePrefix("Bearer ")?.trim()?.ifBlank { null }

const val TAMANIO_MAXIMO = 1024 * 1024L
const val TAMANIO_MAXIMO_PDF = 12 * 1024 * 1024L
const val RUTA_PREAUDITORIA = "/api/auditorias/preauditorias"

fun Application.modulo(servicios: Servicios) {
    install(XForwardedHeaders) // Render y otros proxies: IP real del cliente para el límite de intentos
    install(CallLogging) { level = Level.INFO }
    install(ContentNegotiation) { json(jsonApi) }
    configurarErrores()
    install(Authentication) {
        jwt("jwt") {
            verifier(servicios.tokens.verificador)
            validate { credencial ->
                val id = credencial.payload.getClaim("id").asString() ?: return@validate null
                servicios.bd.usuarios.find(Filters.eq("_id", id)).firstOrNull()?.let { UsuarioSesion(it.id, it.role, it.name, it.email) }
            }
            challenge { _, _ -> call.respond(HttpStatusCode.Unauthorized, Msg("No autorizado - inicia sesión de nuevo")) }
        }
    }
    // El JSON de la API es pequeño: se rechazan cuerpos de más de 1 MB (12 MB solo para subir el PDF de la preauditoría).
    install(createApplicationPlugin("LimiteTamanio") {
        onCall { call ->
            val limite = if (call.request.local.uri.substringBefore('?') == RUTA_PREAUDITORIA) TAMANIO_MAXIMO_PDF else TAMANIO_MAXIMO
            if ((call.request.contentLength() ?: 0) > limite) {
                call.respond(HttpStatusCode.PayloadTooLarge, Msg("La petición es demasiado grande."))
            }
        }
    })
    routing {
        get("/") { call.respond(Msg("SIDII backend en funcionamiento")) }
        get("/api/salud") { call.respond(Msg("ok")) }
        rutasAuth(servicios)
        rutasDatos(servicios)
        rutasPeriodos(servicios)
        rutasAlertas(servicios)
        rutasIa(servicios)
    }
}

fun main() {
    val registro = LoggerFactory.getLogger("sidii")
    val config = Config.desdeEntorno()
    val (_, bd) = BaseDatos.conectar(config.mongoUri, config.baseDatos)
    runBlocking { bd.crearIndices() }
    val servicios = Servicios(config, bd)
    registro.info("Conectado a MongoDB (base '${config.baseDatos}'). Servidor en el puerto ${config.puerto}.")
    embeddedServer(Netty, port = config.puerto, host = "0.0.0.0") {
        modulo(servicios)
        if (config.tareasProgramadas) iniciarTareas(servicios.alertas)
    }.start(wait = true)
}
