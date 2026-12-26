package yabrp.android

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import yabrp.shared.Health

// A newer server may send fields that this app does not know.
private val json = Json { ignoreUnknownKeys = true }

/** Reads the reply of the server's `/healthz`. */
fun isHealthy(body: String): Boolean = try {
    json.decodeFromString<Health>(body).status == "ok"
} catch (_: SerializationException) {
    false
}
