package yabrp.server.google

import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import yabrp.server.planner.SourceException

/** What the three Google clients share: the server key, the spending guard and the error codes. */
class GoogleApi(private val key: String?, private val http: HttpClient, private val usage: GoogleUsage) {
    /** Counts one [sku] call, sends [request] with the key and gives the reply to [read]. */
    internal suspend fun <T> call(sku: Sku, request: suspend HttpClient.(key: String) -> HttpResponse, read: (JsonObject) -> T): T {
        if (key == null) {
            throw SourceException(
                "GOOGLE_KEY_REJECTED",
                "YABRP_GOOGLE_SERVER_KEY is not set on this server. Set it to a Google server key, or set YABRP_SOURCES=dev for local tests without a key.",
            )
        }
        usage.count(sku)
        return orFail("Google") {
            val response = http.request(key)
            val status = response.status.value
            val reply = try {
                Json.parseToJsonElement(response.bodyAsText()).jsonObject
            } catch (e: IllegalArgumentException) {
                throw SourceException(SOURCE_UNAVAILABLE, "Google answered HTTP $status without a readable reply")
            }
            googleError(status, reply)?.let { throw it }
            read(reply)
        }
    }
}

/**
 * Routes reports errors in "error" with a reason, Elevation and Geocoding in "status" with a free text.
 * Google's own text stays out of the message, so that nothing it repeats from the request can leak.
 */
private fun googleError(http: Int, reply: JsonObject): SourceException? {
    val error = reply["error"]?.jsonObject
    val status = (error ?: reply)["status"]?.jsonPrimitive?.contentOrNull
    if (http == 200 && error == null && status in setOf(null, "OK", "ZERO_RESULTS")) return null

    val reason = error?.get("details")?.jsonArray?.firstNotNullOfOrNull { it.jsonObject["reason"] }?.jsonPrimitive?.contentOrNull
    val text = (error?.get("message") ?: reply["error_message"])?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
    fun says(vararg parts: String) = parts.any { it in text }
    return when {
        reason == "BILLING_DISABLED" || says("billing") ->
            SourceException("GOOGLE_API_DISABLED", "Billing is not enabled on the Google Cloud project of the server key")
        reason == "SERVICE_DISABLED" || says("not activated", "not enabled", "has not been used", "api project is not authorized") ->
            SourceException("GOOGLE_API_DISABLED", "A Google API is not enabled. yabrp needs Routes, Elevation and Geocoding")
        http == 429 || status == "RESOURCE_EXHAUSTED" || status == "OVER_QUERY_LIMIT" ->
            SourceException("GOOGLE_GUARD_LIMIT", "Google's own quota for the server key is used up")
        http == 401 || http == 403 || reason?.startsWith("API_KEY") == true || status == "REQUEST_DENIED" || status == "OVER_DAILY_LIMIT" ->
            SourceException("GOOGLE_KEY_REJECTED", "Google rejected YABRP_GOOGLE_SERVER_KEY. Check the key and its API and IP restrictions")
        else -> SourceException(SOURCE_UNAVAILABLE, "Google answered with an error (HTTP $http)")
    }
}
