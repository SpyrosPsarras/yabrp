package yabrp.shared

import kotlinx.serialization.Serializable

/** Reply of `GET /healthz`. The status is "ok" while the server process is up. */
@Serializable
data class Health(val status: String)
