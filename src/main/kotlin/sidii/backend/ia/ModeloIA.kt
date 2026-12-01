package sidii.backend.ia

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import sidii.backend.Config
import sidii.backend.falla
import sidii.backend.jsonApi
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/** Mensaje para el modelo: rol "system", "user" o "assistant". */
@Serializable
data class MensajeIA(val role: String, val content: String)

/** Modelo de lenguaje usado por el asistente y la preauditoría (Groq en producción; uno falso en las pruebas). */
interface ModeloIA {
    val nombre: String
    suspend fun completar(mensajes: List<MensajeIA>, respuestaJson: Boolean, maxTokens: Int): String
}

@Serializable
private data class PeticionChat(
    val model: String,
    val messages: List<MensajeIA>,
    val temperature: Double,
    val max_completion_tokens: Int,
    val response_format: Map<String, String>? = null,
)

/** Cliente de la API de Groq (formato compatible con OpenAI). La llave solo vive en el servidor. */
class ClienteGroq(
    private val llave: String,
    override val nombre: String,
    private val url: String,
) : ModeloIA {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
    private val registro = LoggerFactory.getLogger("ia")

    override suspend fun completar(mensajes: List<MensajeIA>, respuestaJson: Boolean, maxTokens: Int): String {
        val cuerpo = jsonApi.encodeToString(
            PeticionChat.serializer(),
            PeticionChat(nombre, mensajes, 0.2, maxTokens, if (respuestaJson) mapOf("type" to "json_object") else null),
        )
        val peticion = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(60))
            .header("Authorization", "Bearer $llave")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(cuerpo))
            .build()
        val respuesta = try {
            withContext(Dispatchers.IO) { http.send(peticion, HttpResponse.BodyHandlers.ofString()) }
        } catch (e: Exception) {
            registro.warn("Groq no respondió: ${e.javaClass.simpleName}")
            falla(HttpStatusCode.BadGateway, "El servicio de IA no respondió. Inténtalo de nuevo en un momento.")
        }
        val json = runCatching { jsonApi.parseToJsonElement(respuesta.body()).jsonObject }.getOrNull()
        if (respuesta.statusCode() !in 200..299) {
            // Se registra el código, nunca la llave ni el contenido enviado.
            registro.warn("Groq respondió HTTP ${respuesta.statusCode()}")
            when (respuesta.statusCode()) {
                401, 403 -> falla(HttpStatusCode.ServiceUnavailable, "La llave del servicio de IA no es válida. Revisa GROQ_API_KEY en el servidor.")
                429 -> falla(HttpStatusCode.TooManyRequests, "El servicio de IA está saturado. Inténtalo en unos minutos.")
                else -> falla(HttpStatusCode.BadGateway, "El servicio de IA tuvo un problema. Inténtalo de nuevo.")
            }
        }
        val texto = json?.get("choices")?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
            ?.get("content")?.jsonPrimitive?.contentOrNull?.trim()
        if (texto.isNullOrEmpty()) falla(HttpStatusCode.BadGateway, "El servicio de IA devolvió una respuesta vacía.")
        return texto
    }

    companion object {
        fun desde(config: Config): ClienteGroq? = config.groqApiKey?.let { ClienteGroq(it, config.groqModelo, config.groqUrl) }
    }
}

/** Cuenta usos por usuario y día (zona de México). Sirve para no gastar de más la cuota gratuita de la IA. */
class ContadorDiario(private val maximo: Int) {
    private val usos = ConcurrentHashMap<String, Pair<LocalDate, Int>>()

    /** Registra un uso; devuelve false si ya llegó al máximo de hoy. */
    fun intentar(usuario: String, hoy: LocalDate = LocalDate.now(ZoneId.of("America/Mexico_City"))): Boolean {
        var permitido = false
        usos.compute(usuario) { _, actual ->
            val cuenta = if (actual?.first == hoy) actual.second else 0
            permitido = cuenta < maximo
            hoy to (if (permitido) cuenta + 1 else cuenta)
        }
        return permitido
    }
}

/** Convierte la respuesta del modelo en objeto JSON aunque venga rodeada de texto o de ```json. */
fun extraerJson(texto: String): JsonObject? {
    val inicio = texto.indexOf('{')
    val fin = texto.lastIndexOf('}')
    if (inicio < 0 || fin <= inicio) return null
    return runCatching { jsonApi.parseToJsonElement(texto.substring(inicio, fin + 1)).jsonObject }.getOrNull()
}
