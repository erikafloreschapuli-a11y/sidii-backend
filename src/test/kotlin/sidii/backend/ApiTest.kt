package sidii.backend

import com.mongodb.client.model.Filters
import io.ktor.client.HttpClient
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Prueba de punta a punta de la API contra un MongoDB real con una base temporal (se borra al terminar). */
class ApiTest {
    private val uri = System.getenv("SIDII_TEST_MONGO") ?: "mongodb://127.0.0.1:27017"
    private val nombreBase = "sidii_prueba_${System.currentTimeMillis()}"
    private lateinit var servicios: Servicios

    @BeforeTest fun preparar() = runBlocking {
        val (_, bd) = BaseDatos.conectar(uri, nombreBase)
        bd.crearIndices()
        servicios = Servicios(Config(mongoUri = uri, baseDatos = nombreBase, jwtSecreto = "secreto-de-pruebas-123456", maxIntentosAcceso = 6), bd)
    }

    @AfterTest fun limpiar() = runBlocking { servicios.bd.db.drop() }

    private fun ApplicationTestBuilder.cliente(): HttpClient {
        application { modulo(servicios) }
        return createClient { install(ContentNegotiation) { json(jsonApi) } }
    }

    private suspend fun HttpResponse.obj() = jsonApi.parseToJsonElement(bodyAsText()).jsonObject
    private suspend fun HttpResponse.arr() = jsonApi.parseToJsonElement(bodyAsText()).jsonArray
    private fun JsonElement.txt(campo: String) = jsonObject[campo]!!.jsonPrimitive.content

    private suspend fun HttpClient.enviar(metodo: String, ruta: String, cuerpo: JsonObject? = null, token: String? = null, encabezados: Map<String, String> = emptyMap()): HttpResponse {
        val bloque: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
            token?.let { bearerAuth(it) }
            encabezados.forEach { (k, v) -> header(k, v) }
            if (cuerpo != null) { contentType(ContentType.Application.Json); setBody(cuerpo) }
        }
        return when (metodo) {
            "GET" -> get(ruta, bloque)
            "POST" -> post(ruta, bloque)
            "PUT" -> put(ruta, bloque)
            else -> delete(ruta, bloque)
        }
    }

    private fun cuenta(nombre: String, correo: String, contrasena: String = "abc12345") = buildJsonObject {
        put("name", nombre); put("email", correo); put("password", contrasena)
    }

    private fun registro(resumen: String, vararg periodos: Triple<String, Double, Double>) = buildJsonObject {
        put("tipo", "actividad"); put("subtipo", "Actividad 1.1"); put("resumen", resumen); put("indicador", "Alumnos con tutoría")
        put("periodos", buildJsonArray {
            periodos.forEach { (n, p, r) -> add(buildJsonObject { put("nombre", n); put("programado", p); put("realizado", r) }) }
        })
    }

    /** Las alertas se generan en segundo plano: espera hasta que se cumpla la condición. */
    private suspend fun esperar(condicion: suspend () -> Boolean) {
        repeat(50) { if (condicion()) return; delay(100) }
        error("La condición no se cumplió a tiempo")
    }

    private suspend fun HttpClient.alertas(token: String, todas: Boolean = false) =
        enviar("GET", "/api/alertas?filtro=${if (todas) "todas" else "activas"}", token = token).arr().map { it.jsonObject }

    private fun acciones(alerta: JsonObject) = alerta["acciones"]!!.jsonArray.map { it.txt("id") }

    @Test fun flujoCompleto() = testApplication {
        val c = cliente()

        // ---------- Registro y acceso
        assertEquals("false", c.enviar("GET", "/api/auth/super-admin-exists").obj()["exists"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.BadRequest, c.enviar("POST", "/api/auth/register", cuenta("R", "r@x.mx", "corta")).status)
        val rector = c.enviar("POST", "/api/auth/register", cuenta("Rector", "rector@x.mx")).obj()
        assertEquals(Roles.SUPER_ADMIN, rector.txt("role"))
        val tRector = rector.txt("token")
        assertEquals(HttpStatusCode.Unauthorized, c.enviar("POST", "/api/auth/register", cuenta("Intruso", "i@x.mx")).status)
        assertEquals(HttpStatusCode.OK, c.enviar("POST", "/api/auth/register", cuenta("Ana", "ana@x.mx"), tRector).status)
        assertEquals(HttpStatusCode.OK, c.enviar("POST", "/api/auth/register", cuenta("Beto", "beto@x.mx"), tRector).status)
        assertEquals(HttpStatusCode.BadRequest, c.enviar("POST", "/api/auth/register", cuenta("Ana 2", "ANA@x.mx"), tRector).status)
        val ana = c.enviar("POST", "/api/auth/login", buildJsonObject { put("email", " Ana@X.mx "); put("password", "abc12345") }).obj()
        assertEquals("Ana", ana.txt("nombre"))
        val tAna = ana.txt("token")
        val tBeto = c.enviar("POST", "/api/auth/login", buildJsonObject { put("email", "beto@x.mx"); put("password", "abc12345") }).obj().txt("token")
        assertEquals(HttpStatusCode.Forbidden, c.enviar("POST", "/api/auth/register", cuenta("Otro", "o@x.mx"), tAna).status)
        assertEquals("Correo o contraseña incorrectos", c.enviar("POST", "/api/auth/login", buildJsonObject { put("email", "nadie@x.mx"); put("password", "abc12345") }).obj().txt("msg"))
        assertEquals(HttpStatusCode.Unauthorized, c.enviar("GET", "/api/data").status)

        // ---------- Alerta de nuevo usuario para el Rector
        esperar { c.alertas(tRector).any { it.txt("tipo") == "NUEVO_USUARIO" } }
        val nuevoUsuario = c.alertas(tRector).first { it.txt("tipo") == "NUEVO_USUARIO" && it["mensaje"]!!.jsonPrimitive.content.startsWith("Ana") }
        assertEquals(listOf("hacer_admin", "mantener_usuario"), acciones(nuevoUsuario))

        // ---------- Validación de datos
        assertEquals(HttpStatusCode.BadRequest, c.enviar("POST", "/api/data/guardar", buildJsonObject { put("tipo", "inventado") }, tAna).status)
        assertEquals(HttpStatusCode.BadRequest, c.enviar("POST", "/api/data/guardar", registro("x", Triple("Enero - Abril", -1.0, 0.0)), tAna).status)

        // ---------- Captura con semáforo: rojo (30 %), inconsistente (meta 0) y excedido (130 %)
        val datosAna = registro("Ana", Triple("Enero - Abril", 10.0, 3.0), Triple("Mayo - Agosto", 0.0, 5.0), Triple("Septiembre - Diciembre", 10.0, 13.0))
        val guardado = c.enviar("POST", "/api/data/guardar", datosAna, tAna, mapOf("X-SIDII-Operation-Id" to "op-1"))
        assertEquals(HttpStatusCode.Created, guardado.status)
        assertEquals("insuficiente", guardado.obj()["semaforo"]!!.jsonObject["periodos"]!!.jsonArray[0].txt("clave"))
        // Reenvío de la misma operación sin conexión: no se duplica
        assertEquals(HttpStatusCode.OK, c.enviar("POST", "/api/data/guardar", datosAna, tAna, mapOf("X-SIDII-Operation-Id" to "op-1")).status)
        assertEquals(HttpStatusCode.Created, c.enviar("POST", "/api/data/guardar", registro("Beto", Triple("Enero - Abril", 10.0, 9.0)), tBeto).status)

        // ---------- Lectura por rol
        assertEquals(listOf("Ana"), c.enviar("GET", "/api/data", token = tAna).arr().map { it.txt("resumen") })
        val todos = c.enviar("GET", "/api/data", token = tRector).arr()
        assertEquals(2, todos.size)
        val idAna = todos.first { it.txt("resumen") == "Ana" }.txt("_id")
        val idBeto = todos.first { it.txt("resumen") == "Beto" }.txt("_id")

        esperar { c.alertas(tAna).size == 3 }
        assertEquals(setOf("SEMAFORO_ROJO", "DATO_INCONSISTENTE", "SOBRECUMPLIMIENTO"), c.alertas(tAna).map { it.txt("tipo") }.toSet())
        val rojoAna = c.alertas(tAna).first { it.txt("tipo") == "SEMAFORO_ROJO" }
        assertEquals(listOf("corregir", "solicitar_prorroga"), acciones(rojoAna))
        val rojo = c.alertas(tRector).first { it.txt("tipo") == "SEMAFORO_ROJO" }
        assertEquals(listOf("aprobar_prorroga", "solicitar_revision"), acciones(rojo))
        assertEquals("30.0", rojo["metadata"]!!.jsonObject["porcentaje"]!!.jsonPrimitive.content)

        // ---------- Permisos de edición
        assertEquals(HttpStatusCode.Forbidden, c.enviar("PUT", "/api/data/$idBeto", buildJsonObject { put("resumen", "hackeado") }, tAna).status)
        assertEquals(HttpStatusCode.Forbidden, c.enviar("DELETE", "/api/data/$idBeto", token = tAna).status)

        // ---------- Acciones: el responsable no aprueba su propia prórroga; el Rector sí, una sola vez
        assertEquals(HttpStatusCode.Conflict, c.enviar("POST", "/api/alertas/${rojo.txt("id")}/accion", buildJsonObject { put("accion", "aprobar_prorroga") }, tAna).status)
        val aprobada = c.enviar("POST", "/api/alertas/${rojo.txt("id")}/accion", buildJsonObject { put("accion", "aprobar_prorroga") }, tRector)
        assertEquals(HttpStatusCode.OK, aprobada.status)
        assertTrue(aprobada.obj().txt("msg").startsWith("Prórroga aprobada hasta el"))
        assertEquals(HttpStatusCode.Conflict, c.enviar("POST", "/api/alertas/${rojo.txt("id")}/accion", buildJsonObject { put("accion", "solicitar_revision") }, tRector).status)
        val historialAna = c.alertas(tAna, todas = true)
        assertEquals("prorroga", historialAna.first { it.txt("tipo") == "SEMAFORO_ROJO" }.txt("estado"))
        assertNotNull(historialAna.firstOrNull { it.txt("tipo") == "RESPUESTA_RECTORIA" })

        // ---------- Confirmar el excedido y corregir los datos: todo se resuelve y lo confirmado no vuelve
        val excedido = c.alertas(tAna).first { it.txt("tipo") == "SOBRECUMPLIMIENTO" }
        assertEquals(HttpStatusCode.OK, c.enviar("POST", "/api/alertas/${excedido.txt("id")}/accion", buildJsonObject { put("accion", "confirmar_dato") }, tAna).status)
        val corregido = registro("Ana", Triple("Enero - Abril", 10.0, 10.0), Triple("Mayo - Agosto", 5.0, 5.0), Triple("Septiembre - Diciembre", 10.0, 13.0))
        assertEquals(HttpStatusCode.OK, c.enviar("PUT", "/api/data/$idAna", corregido, tAna).status)
        esperar { c.alertas(tAna).none { it.txt("tipo") in setOf("SEMAFORO_ROJO", "DATO_INCONSISTENTE", "SOBRECUMPLIMIENTO") } }

        // ---------- Edición por otra persona y reporte a Rectoría
        assertEquals(HttpStatusCode.OK, c.enviar("PUT", "/api/data/$idAna", buildJsonObject { put("resumen", "Ana (revisado)") }, tRector).status)
        esperar { c.alertas(tAna).any { it.txt("tipo") == "REGISTRO_MODIFICADO" } }
        val modificado = c.alertas(tAna).first { it.txt("tipo") == "REGISTRO_MODIFICADO" }
        assertEquals(listOf("ver", "reportar_cambio"), acciones(modificado))
        assertEquals(HttpStatusCode.OK, c.enviar("POST", "/api/alertas/${modificado.txt("id")}/accion", buildJsonObject { put("accion", "reportar_cambio") }, tAna).status)
        assertTrue(c.alertas(tRector).any { it.txt("tipo") == "CAMBIO_REPORTADO" })

        // ---------- Hacer ADMIN desde la alerta
        assertEquals(HttpStatusCode.OK, c.enviar("POST", "/api/alertas/${nuevoUsuario.txt("id")}/accion", buildJsonObject { put("accion", "hacer_admin") }, tRector).status)
        esperar { c.alertas(tAna, todas = true).any { it.txt("tipo") == "CAMBIO_ROL" } }

        // ---------- Periodos guardados en la base
        val otro = (0..2).first { it != Periodos.actual() }
        assertEquals(HttpStatusCode.Forbidden, c.enviar("PUT", "/api/periods", buildJsonObject { put("index", otro); put("habilitado", true) }, tAna).status)
        val periodos = c.enviar("PUT", "/api/periods", buildJsonObject { put("index", otro); put("habilitado", true) }, tRector).obj()
        assertEquals(listOf(otro), periodos["forcedPeriods"]!!.jsonArray.map { it.jsonPrimitive.content.toInt() })
        assertEquals(listOf(otro), c.enviar("GET", "/api/periods", token = tBeto).obj()["forcedPeriods"]!!.jsonArray.map { it.jsonPrimitive.content.toInt() })
        esperar { c.alertas(tBeto, todas = true).any { it.txt("tipo") == "PERIODO_ACTUALIZADO" } }

        // ---------- Contador y marcar leídas
        assertTrue(c.enviar("GET", "/api/alertas/resumen", token = tAna).obj()["total"]!!.jsonPrimitive.content.toInt() > 0)
        c.enviar("POST", "/api/alertas/leidas", token = tAna)
        assertEquals("0", c.enviar("GET", "/api/alertas/resumen", token = tAna).obj()["total"]!!.jsonPrimitive.content)

        // ---------- Usuarios: el SUPER_ADMIN no se toca; quien tiene registros no se borra
        val usuarios = c.enviar("GET", "/api/auth/users", token = tRector).arr()
        assertTrue(usuarios.none { it.jsonObject.containsKey("passwordHash") })
        val idRector = usuarios.first { it.txt("role") == Roles.SUPER_ADMIN }.txt("_id")
        val idUsuarioBeto = usuarios.first { it.txt("name") == "Beto" }.txt("_id")
        assertEquals(HttpStatusCode.BadRequest, c.enviar("DELETE", "/api/auth/users/$idRector", token = tRector).status)
        assertEquals(HttpStatusCode.Conflict, c.enviar("DELETE", "/api/auth/users/$idUsuarioBeto", token = tRector).status)
        assertEquals(HttpStatusCode.OK, c.enviar("DELETE", "/api/data/$idBeto", token = tRector).status)
        assertEquals(HttpStatusCode.OK, c.enviar("DELETE", "/api/auth/users/$idUsuarioBeto", token = tRector).status)
        assertEquals(HttpStatusCode.Unauthorized, c.enviar("GET", "/api/data", token = tBeto).status) // la sesión deja de valer

        // ---------- Cambio de contraseña
        assertEquals(HttpStatusCode.OK, c.enviar("PUT", "/api/auth/cambiar-contrasena", buildJsonObject { put("contrasenaActual", "abc12345"); put("nuevaContrasena", "nueva12345") }, tAna).status)
        assertEquals(HttpStatusCode.OK, c.enviar("POST", "/api/auth/login", buildJsonObject { put("email", "ana@x.mx"); put("password", "nueva12345") }).status)

        // ---------- Límite de intentos fallidos (6 en esta prueba)
        var ultimo = HttpStatusCode.OK
        repeat(8) { ultimo = c.enviar("POST", "/api/auth/login", buildJsonObject { put("email", "ana@x.mx"); put("password", "mala1234") }).status }
        assertEquals(HttpStatusCode.TooManyRequests, ultimo)
    }

    @Test fun avisosPorFecha() = testApplication {
        application { modulo(servicios) }
        startApplication()
        val bd = servicios.bd
        val motor = servicios.alertas
        val ana = UsuarioDoc("u-ana", "Ana", "ana@x.mx", "ana@x.mx", Contrasenas.hash("abc12345"), Roles.USER, 0)
        bd.usuarios.insertOne(ana)
        bd.registros.insertOne(RegistroDoc("r1", ana.id, "fin", anio = 2026, indicador = "Egresados",
            periodos = listOf(PeriodoDoc("Enero - Abril"), PeriodoDoc("Mayo - Agosto"), PeriodoDoc("Septiembre - Diciembre", 20.0, 0.0)), createdAt = 0, updatedAt = 0))

        // 24 de diciembre: faltan 7 días → aviso; la misma fecha otra vez no lo repite; el 29 (2 días) lo recuerda
        motor.revisionGeneral(Instant.parse("2026-12-24T15:00:00Z"))
        motor.revisionGeneral(Instant.parse("2026-12-24T21:00:00Z"))
        var avisos = bd.alertas.find(Filters.eq("tipo", "PERIODO_POR_CERRAR")).toListaSuspend()
        assertEquals(1, avisos.size)
        assertTrue(avisos[0].titulo.contains("en 7 días"))
        motor.revisionGeneral(Instant.parse("2026-12-29T15:00:00Z"))
        avisos = bd.alertas.find(Filters.eq("tipo", "PERIODO_POR_CERRAR")).toListaSuspend()
        assertEquals(1, avisos.size)
        assertTrue(avisos[0].titulo.contains("en 2 días"))
        assertEquals(2, avisos[0].historial.count { it.accion in setOf("creada", "recordatorio") })

        // Posponer: se reactiva a su hora
        val pospuesta = avisos[0].copy(estado = "pospuesta", pospuestaHasta = Instant.parse("2026-12-29T16:00:00Z").toEpochMilli(), version = avisos[0].version + 1)
        bd.alertas.replaceOne(Filters.eq("_id", pospuesta.id), pospuesta)
        assertEquals(0, motor.reactivarVencidas(Instant.parse("2026-12-29T15:30:00Z").toEpochMilli()))
        assertEquals(1, motor.reactivarVencidas(Instant.parse("2026-12-29T16:30:00Z").toEpochMilli()))

        // 1 de enero: el aviso se resuelve, el periodo pasado sin avance queda en rojo y el aviso de inicio es único
        motor.revisionGeneral(Instant.parse("2027-01-01T15:00:00Z"))
        motor.revisionGeneral(Instant.parse("2027-01-01T18:00:00Z"))
        assertEquals("resuelta", bd.alertas.find(Filters.eq("_id", pospuesta.id)).firstOrNull()!!.estado)
        assertEquals(1L, bd.alertas.countDocuments(Filters.eq("tipo", "PERIODO_ACTUALIZADO")))
        assertEquals(1L, bd.alertas.countDocuments(Filters.and(Filters.eq("tipo", "SEMAFORO_ROJO"), Filters.eq("activa", true))))
    }
}

private suspend fun <T : Any> com.mongodb.kotlin.client.coroutine.FindFlow<T>.toListaSuspend(): List<T> {
    val lista = mutableListOf<T>()
    collect { lista += it }
    return lista
}
