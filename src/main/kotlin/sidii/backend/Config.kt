package sidii.backend

/** Configuración leída de variables de entorno (ver .env.example). */
data class Config(
    val puerto: Int = 8080,
    val mongoUri: String,
    val baseDatos: String = "sidii",
    val jwtSecreto: String,
    val tareasProgramadas: Boolean = true,
    val diasProrroga: Int = 15,
    val horasPosponer: Int = 24,
    val diasAvisoCierre: List<Int> = listOf(7, 2),
    val maxIntentosAcceso: Int = 10,
    // IA (Groq). Sin GROQ_API_KEY el asistente y la preauditoría responden 503 y la app usa su modo sin IA.
    val groqApiKey: String? = null,
    val groqModelo: String = "openai/gpt-oss-20b",
    val groqUrl: String = "https://api.groq.com/openai/v1/chat/completions",
    val maxPreguntasDia: Int = 60,
    val maxPreauditoriasDia: Int = 10,
    val maxCaracteresPdf: Int = 24000,
) {
    companion object {
        fun desdeEntorno(env: Map<String, String> = System.getenv()): Config {
            val secreto = env["JWT_SECRET"]?.trim().orEmpty()
            require(secreto.length >= 16) { "Define JWT_SECRET con al menos 16 caracteres." }
            val uri = env["MONGO_URI"]?.trim().orEmpty()
            require(uri.startsWith("mongodb://") || uri.startsWith("mongodb+srv://")) {
                "Define MONGO_URI (debe empezar con mongodb:// o mongodb+srv://)."
            }
            fun entero(nombre: String, porDefecto: Int) = env[nombre]?.toIntOrNull()?.takeIf { it > 0 } ?: porDefecto
            return Config(
                puerto = entero("PORT", 8080),
                mongoUri = uri,
                baseDatos = env["MONGO_DB"]?.trim()?.ifBlank { null } ?: "sidii",
                jwtSecreto = secreto,
                tareasProgramadas = env["ALERTAS_CRON"] != "off",
                diasProrroga = entero("ALERTA_DIAS_PRORROGA", 15),
                horasPosponer = entero("ALERTA_HORAS_POSPONER", 24),
                diasAvisoCierre = env["ALERTA_DIAS_AVISO_CIERRE"]?.split(",")?.mapNotNull { it.trim().toIntOrNull() }?.takeIf { it.isNotEmpty() } ?: listOf(7, 2),
                maxIntentosAcceso = entero("LOGIN_MAX_INTENTOS", 10),
                groqApiKey = env["GROQ_API_KEY"]?.trim()?.ifBlank { null },
                groqModelo = env["GROQ_MODEL"]?.trim()?.ifBlank { null } ?: "openai/gpt-oss-20b",
                groqUrl = env["GROQ_URL"]?.trim()?.ifBlank { null } ?: "https://api.groq.com/openai/v1/chat/completions",
                maxPreguntasDia = entero("IA_MAX_PREGUNTAS_DIA", 60),
                maxPreauditoriasDia = entero("IA_MAX_PREAUDITORIAS_DIA", 10),
                maxCaracteresPdf = entero("IA_MAX_CARACTERES_PDF", 24000),
            )
        }
    }
}
