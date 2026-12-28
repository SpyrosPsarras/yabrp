package yabrp.server.abrp

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.parseUrlEncodedParameters
import io.ktor.server.application.install
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import yabrp.server.Guesses
import yabrp.server.Metrics
import yabrp.server.plans.Telemetry
import yabrp.server.visitor
import yabrp.shared.api.LiveSample

private const val MAX_BODY_BYTES = 1_000_000L

/** ABRP's own words, so that its tools understand them. */
@Serializable
private class Reply(val status: String, val errors: List<String>? = null)

/** What is wrong with a request, in ABRP's way. */
private class Wrong(message: String, val status: HttpStatusCode = HttpStatusCode.OK) : Exception(message)

/**
 * Live data in the format of ABRP, for tools that were made for it (design 7.3 and 11.2). They need https://<server>/abrp/1 in place of
 * https://api.iternio.com/1. [mayBring] says whether a token is good.
 */
fun Route.abrpRoutes(telemetry: Telemetry, mayBring: (String) -> Boolean, behindProxy: Boolean, metrics: Metrics) = route("/abrp/1/tlm") {
    install(RequestBodyLimit) { bodyLimit { MAX_BODY_BYTES } }
    val guesses = Guesses()

    fun RoutingContext.check(token: String?) {
        if (token != null && mayBring(token)) return
        if (!token.isNullOrEmpty()) {
            val visitor = call.visitor(behindProxy)
            metrics.add("yabrp_wrong_codes_total")
            if (guesses.tooMany(visitor)) throw Wrong("Too many wrong tokens", HttpStatusCode.TooManyRequests)
            guesses.wrong(visitor, token)
        }
        throw Wrong("The token is not right. The command \"yabrp send-token\" on the server shows it", HttpStatusCode.Unauthorized)
    }

    suspend fun add(samples: List<JsonElement>) {
        val good = samples.map { sample(it as? JsonObject ?: throw Wrong("tlm must be a JSON object")) }
        telemetry.add(good, 0)
        metrics.add("yabrp_telemetry_samples_total", "source", "abrp", amount = good.size.toDouble())
    }

    suspend fun RoutingContext.send() = answer {
        val asked = asked()
        check(asked.text("token"))
        add(listOf(asked.json("tlm") ?: throw Wrong("tlm is missing")))
    }

    suspend fun RoutingContext.bulk() = answer {
        val cars = asked().json("data") as? JsonArray ?: throw Wrong("data must be a list")
        // All tokens first, so that a request counts as a whole or not at all.
        if (cars.isEmpty()) check(null)
        for (car in cars) check((car as? JsonObject)?.text("token"))
        add(cars.flatMap { (it as JsonObject).json("tlm_list") as? JsonArray ?: throw Wrong("tlm_list must be a list") })
    }

    get("/send") { send() }
    post("/send") { send() }
    get("/bulk") { bulk() }
    post("/bulk") { bulk() }
}

private suspend fun RoutingContext.answer(block: suspend () -> Unit) {
    val (status, reply) = try {
        block()
        HttpStatusCode.OK to Reply("ok")
    } catch (e: Wrong) {
        e.status to Reply("error", listOf(e.message!!))
    }
    call.respondText(Json.encodeToString(reply), ContentType.Application.Json, status)
}

/** Some tools put the token in the address and the point in the body, so both count. */
private suspend fun RoutingContext.asked(): JsonObject {
    fun texts(parameters: Parameters) = parameters.entries().associate { (name, values) -> name to JsonPrimitive(values.first()) }
    val body = call.receiveText()
    val fromBody = when {
        body.isBlank() -> emptyMap()
        call.request.contentType().match(ContentType.Application.FormUrlEncoded) -> texts(body.parseUrlEncodedParameters())
        else -> parse(body) as? JsonObject ?: throw Wrong("The body must be a JSON object")
    }
    return JsonObject(texts(call.request.queryParameters) + fromBody)
}

private fun parse(text: String): JsonElement = try {
    Json.parseToJsonElement(text)
} catch (_: SerializationException) {
    throw Wrong("This is not JSON")
}

private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull

/** A value that is JSON, or JSON inside of a text. */
private fun JsonObject.json(name: String): JsonElement? = this[name]?.let { if (it is JsonPrimitive && it.isString) parse(it.content) else it }

private val fields = LiveSample.serializer().descriptor.elementNames.toSet() - "source"
private val flags = setOf("is_charging", "is_dcfc", "is_parked")
private val lenient = Json { ignoreUnknownKeys = true }

/** Tools write numbers as texts, true for 1, and "" for what they do not know. A field without a number counts as missing. */
private fun sample(point: JsonObject): LiveSample {
    val numbers = point.filterKeys { it in fields }.mapNotNull { (name, value) ->
        val text = (value as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() ?: return@mapNotNull null
        val number = when (text) {
            "true" -> 1.0
            "false" -> 0.0
            else -> text.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return@mapNotNull null
        }
        name to if (name in flags) JsonPrimitive(if (number == 0.0) 0 else 1) else JsonPrimitive(number)
    }.toMap()
    return lenient.decodeFromJsonElement(LiveSample.serializer(), JsonObject(numbers)).copy(source = "abrp")
}
