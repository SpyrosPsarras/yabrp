package yabrp.android

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import yabrp.shared.api.ApiError
import yabrp.shared.api.CarNumbers
import yabrp.shared.api.ChargerSearch
import yabrp.shared.api.FoundCharger
import yabrp.shared.api.RoadReply
import yabrp.shared.api.RoadRequest
import yabrp.shared.api.Network
import yabrp.shared.api.Position
import yabrp.shared.api.LiveReply
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.PlanWhy
import yabrp.shared.api.ReplanRequest
import yabrp.shared.api.SearchRequest
import yabrp.shared.api.SearchResult
import yabrp.shared.api.ShownAverage
import yabrp.shared.api.ShownReply
import yabrp.shared.api.Status
import yabrp.shared.api.TelemetryReply
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarSettings
import yabrp.shared.plan.PlanRequest
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPOutputStream

private const val MIN_GZIP_BYTES = 1_000

// A newer server may send fields that this app does not know.
val json = Json { ignoreUnknownKeys = true }

/** Where calls to the network wait for their answer. The tests put their own here, which knows when none is on its way. */
internal var network: CoroutineDispatcher = Dispatchers.IO

/** [message] is for the user. [code] is UNREACHABLE, NOT_YABRP or a code of the server. */
class ServerException(val code: String, message: String) : Exception(message)

/** Where the user finds the code. The app and the page say the same. */
const val FIND_CODE = "Your server shows it with the command \"yabrp code\", and in its log at the first start: \"docker compose logs yabrp\"."

/** [refused] hears of each answer: true when the server did not take the code. */
class YabrpClient(private val server: String, private val code: String, private val refused: (Boolean) -> Unit = {}) {
    suspend fun status(): Status = call("status")
    suspend fun vehicles(): List<VehicleSummary> = call("vehicles/catalogue")
    suspend fun search(text: String): List<SearchResult> = call("destinations/search", json.encodeToString(SearchRequest(text)))

    /** Sends the numbers of the car and gets the newest ones. */
    suspend fun carSettings(vehicleId: String, settings: CarSettings): CarSettings = call("vehicles/$vehicleId/settings", json.encodeToString(settings), method = "PUT")
    suspend fun shown(vehicleId: String, average: ShownAverage): ShownReply = call("vehicles/$vehicleId/shown", json.encodeToString(average))

    /** Own cars. A new one gets its ID from the server. */
    suspend fun addCar(numbers: CarNumbers): VehicleSummary = call("vehicles", json.encodeToString(numbers))
    suspend fun changeCar(vehicleId: String, numbers: CarNumbers): VehicleSummary = call("vehicles/$vehicleId", json.encodeToString(numbers), method = "PUT")
    suspend fun deleteCar(vehicleId: String): Unit = call("vehicles/$vehicleId", method = "DELETE")

    /** What is at this position. */
    suspend fun at(position: Position): SearchResult = call("places/at", json.encodeToString(position))

    suspend fun road(ask: RoadRequest): RoadReply = call("road", json.encodeToString(ask), timeoutMs = 60_000)

    /** The first search in a country can wait until the server has loaded its chargers. */
    suspend fun chargers(search: ChargerSearch): List<FoundCharger> = call("chargers", json.encodeToString(search), timeoutMs = 60_000)
    suspend fun networks(): List<Network> = call("networks")

    /** A plan can need several slow sources. */
    suspend fun plan(request: PlanRequest, why: PlanWhy = PlanWhy.START): PlanResponse = call("plans?why=${why.name.lowercase()}", json.encodeToString(request), timeoutMs = 180_000)

    /** [gzip] only to a server that said it takes it, with [LiveReply.nextS]. */
    suspend fun live(planId: String, request: LiveRequest, gzip: Boolean = false): LiveReply = call("plans/$planId/live", json.encodeToString(request), gzip = gzip)
    suspend fun replan(planId: String, request: ReplanRequest, why: PlanWhy): PlanResponse = call("plans/$planId/replan?why=${why.name.lowercase()}", json.encodeToString(request), timeoutMs = 180_000)

    /** Forgets a drive with its samples. */
    suspend fun forgetDrive(id: String): Unit = call("drives/$id", method = "DELETE")

    /** Samples outside a trip. */
    suspend fun telemetry(samples: List<LiveSample>): TelemetryReply = call("telemetry", json.encodeToString(samples))

    private suspend inline fun <reified T> call(path: String, body: String? = null, timeoutMs: Int = 20_000, method: String = "POST", gzip: Boolean = false): T {
        val (status, text) = withContext(network) { send(path, body, timeoutMs, method, gzip) }
        refused(status == 401)
        if (status == 204 && T::class == Unit::class) return Unit as T
        if (status == 401) throw ServerException("UNAUTHORIZED", if (code.isEmpty()) "This server needs its access code.\n$FIND_CODE" else "This is not the access code of your server.\nCompare it letter by letter. Capitals and lines do not matter. $FIND_CODE")
        if (status == 429 && "TOO_MANY_TRIES" in text) throw ServerException("TOO_MANY_TRIES", "Too many wrong codes from this network.\nThe right one works at once. $FIND_CODE")
        val answer = runCatching { json.decodeFromString<T>(text) }
        if (status == 200 && answer.isSuccess) return answer.getOrThrow()
        val error = runCatching { json.decodeFromString<ApiError>(text) }.getOrNull()
        if (status == 200 || error == null) {
            throw ServerException("NOT_YABRP", "This is not a yabrp server.\nSomething answers at ${name()}, but not a yabrp server that this app understands (HTTP $status).")
        }
        throw ServerException(error.code, explain(error.code, error.message))
    }

    private fun send(path: String, body: String?, timeoutMs: Int, method: String, gzip: Boolean): Pair<Int, String> = try {
        val connection = URL("$server/api/v1/$path").openConnection() as HttpURLConnection
        try {
            // A redirect could carry the code to another server.
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("Accept", "application/json")
            if (code.isNotEmpty()) connection.setRequestProperty("Authorization", "Bearer $code")
            if (method == "DELETE") connection.requestMethod = method
            if (body != null) {
                connection.requestMethod = method
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                val bytes = body.toByteArray()
                // A small body grows with gzip.
                if (gzip && bytes.size >= MIN_GZIP_BYTES) {
                    connection.setRequestProperty("Content-Encoding", "gzip")
                    connection.outputStream.use { out -> GZIPOutputStream(out).use { it.write(bytes) } }
                } else {
                    connection.outputStream.use { it.write(bytes) }
                }
            }
            val status = connection.responseCode
            val stream = if (status < 400) connection.inputStream else connection.errorStream
            status to stream?.use { it.readBytes().decodeToString() }.orEmpty()
        } finally {
            connection.disconnect()
        }
    } catch (_: IOException) {
        throw ServerException("UNREACHABLE", "Cannot reach your server.\nCheck that it runs at ${name()}, and that this phone is on the right network.")
    }

    private fun name() = server.substringAfter("://")
}
