package yabrp.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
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
import yabrp.shared.api.SavedSync
import yabrp.shared.api.SavedSyncReply
import yabrp.shared.api.SearchRequest
import yabrp.shared.api.SearchResult
import yabrp.shared.api.ShareLink
import yabrp.shared.api.ShareRequest
import yabrp.shared.api.ShownAverage
import yabrp.shared.api.ShownReply
import yabrp.shared.api.Status
import yabrp.shared.api.TelemetryReply
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarSettings
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.Preferences
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPOutputStream

private const val MIN_GZIP_BYTES = 1_000

// A newer server may send fields that this app does not know.
val json = Json { ignoreUnknownKeys = true }

/** The fields of a plan request or a replan that came after version 9, with the [Status.api] that takes them first. */
private val SINCE = mapOf("avoidSinglePlug" to 10, "month" to 10, "arriveBy" to 11, "leaveOut" to 11, "stayCharge" to 12, "skipped" to 13, "allWishes" to 14)

/** An older server refuses a field that it does not know. Without it, it plans as it always did. */
fun Status.takes(field: String) = (SINCE[field] ?: 0) <= api

/** Without the fields that [status] does not take. */
fun Preferences.forServer(status: Status?): Preferences =
    if (status == null) this else json.decodeFromJsonElement(Preferences.serializer(), JsonObject(json.encodeToJsonElement(Preferences.serializer(), this).jsonObject.filterKeys(status::takes)))

/** Where calls to the network wait for their answer. The tests put their own here, which knows when none is on its way. */
internal var network: CoroutineDispatcher = Dispatchers.IO

/** The tests put one here that asks for gzip and unpacks it, as Android does by itself and Java does not. */
internal var connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }

/** The default network of the phone, as ConnectivityManager names it. Null without one. */
@Volatile
private var onNetwork: Any? = null
private val NO_NETWORK = Any()

/** A call on its way, with the network that it began on. */
private class Pending(val began: Any) {
    val gone = CompletableDeferred<Unit>()
    @Volatile
    var connection: HttpURLConnection? = null
}

private val pending = ConcurrentHashMap.newKeySet<Pending>()

/**
 * The phone uses [now] from here on. A call that began on another network may never hear from it again and would wait for its whole
 * timeout, up to 3 minutes for a plan, so it ends at once with [NETWORK_CHANGED].
 */
fun networkChanged(now: Any?) {
    onNetwork = now
    // The JDK does not let a read go when another thread disconnects in the middle of an answer, so the call does not wait for it.
    pending.filter { it.began != (now ?: NO_NETWORK) }.forEach { it.gone.complete(Unit); it.connection?.disconnect() }
}

const val NETWORK_CHANGED = "NETWORK_CHANGED"

/** HTTP 413, from the server or a proxy before it. A smaller request can go. */
const val TOO_LARGE = "TOO_LARGE"

/** The start of the message of a read timeout, after the connection was made. */
const val SLOW_NETWORK = "Slow network."

/** So long a call may take before the screen says that the network is slow. A plan on N2 takes about 5 s. */
private const val SLOW_MS = 8_000L

/** The calls that have waited for 8 s and still wait. */
internal val waitingLong = MutableStateFlow(0)
private val timedOut = MutableStateFlow(false)

/** A call has waited for 8 s, or the last one ran out of time and none came through since. The drive goes on, so it is a sign. */
val slowNetwork: Flow<Boolean> = combine(waitingLong, timedOut) { waiting, out -> waiting > 0 || out }

/** [message] is for the user. [code] is UNREACHABLE, NETWORK_CHANGED, TOO_LARGE, NOT_YABRP or a code of the server. */
class ServerException(val code: String, message: String) : Exception(message)

/** Where the user finds the code. The app and the page say the same. */
const val FIND_CODE = "Your server shows it with the command \"yabrp code\", and in its log at the first start: \"docker compose logs yabrp\"."

/** [refused] hears of each answer: true when the server did not take the code. */
class YabrpClient(
    private val server: String,
    private val code: String,
    private val refused: (Boolean) -> Unit = {},
    /** The last status of the server, so that a plan has only what that server takes. */
    private val known: () -> Status? = { null },
) {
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
    suspend fun plan(request: PlanRequest, why: PlanWhy = PlanWhy.START): PlanResponse {
        val status = known()
        val sent = request.copy(
            stops = if (status?.takes("stayCharge") != false) request.stops else request.stops.map { it.copy(stayCharge = null) },
            preferences = request.preferences.forServer(status), arriveBy = request.arriveBy.takeIf { status?.takes("arriveBy") != false },
        )
        val response: PlanResponse = call("plans?why=${why.name.lowercase()}", json.encodeToString(sent), timeoutMs = 180_000)
        // A server of 9.1 takes own weather and does not say that it is to try. The phone knows what it asked for.
        val tried = sent.preferences.weather != null || sent.preferences.month != null
        return if (tried && !response.plan.weatherToTry) response.copy(plan = response.plan.copy(weatherToTry = true)) else response
    }

    /** A page with the plan for somebody without the access code. The start stays hidden. */
    suspend fun shareLink(planId: String): ShareLink = call("plans/$planId/links", json.encodeToString(ShareRequest()))

    /** [gzip] only to a server that said it takes it, with [LiveReply.nextS]. */
    suspend fun live(planId: String, request: LiveRequest, gzip: Boolean = false): LiveReply = call("plans/$planId/live", json.encodeToString(request), gzip = gzip)
    suspend fun replan(planId: String, request: ReplanRequest, why: PlanWhy): PlanResponse {
        // On the road a refused call costs a plan, so a server that nobody knows yet does not get the field.
        fun takes(field: String) = known()?.takes(field) == true
        val sent = request.copy(skipped = if (takes("skipped")) request.skipped else emptySet(), allWishes = request.allWishes && takes("allWishes"))
        return call("plans/$planId/replan?why=${why.name.lowercase()}", json.encodeToString(sent), timeoutMs = 180_000)
    }

    /** The saved places and trips of the phone, for those of the server. In gzip: a first join can have 200 entries, and a server with them takes it. */
    suspend fun syncSaved(sync: SavedSync): SavedSyncReply = call("saved/sync", json.encodeToString(sync), gzip = true)

    /** Forgets a drive with its samples. */
    suspend fun forgetDrive(id: String): Unit = call("drives/$id", method = "DELETE")

    /** Samples outside a trip. */
    suspend fun telemetry(samples: List<LiveSample>): TelemetryReply = call("telemetry", json.encodeToString(samples))

    private suspend inline fun <reified T> call(path: String, body: String? = null, timeoutMs: Int = 20_000, method: String = "POST", gzip: Boolean = false): T {
        val waiting = Pending(onNetwork ?: NO_NETWORK).also(pending::add)
        val long = CoroutineScope(Dispatchers.Default).launch {
            delay(SLOW_MS)
            waitingLong.update { it + 1 }
            try { awaitCancellation() } finally { waitingLong.update { it - 1 } }
        }
        val (status, text) = try {
            val sent = CoroutineScope(network).async { send(path, body, timeoutMs, method, waiting, gzip) }
            select<Pair<Int, String>?> { sent.onAwait { it }; waiting.gone.onAwait { null } } ?: throw networkChanged()
        } catch (e: CancellationException) {
            // Nobody waits for the answer any more, for example a plan that a new one replaced. It must not take the line from that one.
            waiting.connection?.disconnect()
            throw e
        } catch (e: Exception) {
            // The new network closes the connection under the call. How the call fails then is chance, for Java also with a NullPointerException.
            if (waiting.gone.isCompleted) throw networkChanged()
            if (e is ServerException && e.message?.startsWith(SLOW_NETWORK) == true) timedOut.value = true
            throw e
        } finally {
            pending.remove(waiting)
            long.cancel()
        }
        timedOut.value = false
        refused(status == 401)
        if (status == 204 && T::class == Unit::class) return Unit as T
        if (status == 401) throw ServerException("UNAUTHORIZED", if (code.isEmpty()) "This server needs its access code.\n$FIND_CODE" else "This is not the access code of your server.\nCompare it letter by letter. Capitals and lines do not matter. $FIND_CODE")
        if (status == 413) throw ServerException(TOO_LARGE, "The request is too large.")
        if (status == 429 && "TOO_MANY_TRIES" in text) throw ServerException("TOO_MANY_TRIES", "Too many wrong codes from this network.\nThe right one works at once. $FIND_CODE")
        val answer = runCatching { json.decodeFromString<T>(text) }
        if (status == 200 && answer.isSuccess) return answer.getOrThrow()
        val error = runCatching { json.decodeFromString<ApiError>(text) }.getOrNull()
        if (status == 200 || error == null) {
            throw ServerException("NOT_YABRP", "This is not a yabrp server.\nSomething answers at ${name()}, but not a yabrp server that this app understands (HTTP $status).")
        }
        throw ServerException(error.code, explain(error.code, error.message))
    }

    private fun send(path: String, body: String?, timeoutMs: Int, method: String, waiting: Pending, gzip: Boolean): Pair<Int, String> {
        val connection = try { connect(URL("$server/api/v1/$path")) } catch (_: IOException) { throw unreachable() }
        var connected = false
        waiting.connection = connection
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
                // A small body grows with gzip.
                if (gzip && body.length >= MIN_GZIP_BYTES) connection.setRequestProperty("Content-Encoding", "gzip")
            }
            connection.connect()
            connected = true
            if (body != null) connection.outputStream.use { out -> if (gzip && body.length >= MIN_GZIP_BYTES) GZIPOutputStream(out).use { it.write(body.toByteArray()) } else out.write(body.toByteArray()) }
            val status = connection.responseCode
            val stream = if (status < 400) connection.inputStream else connection.errorStream
            return status to stream?.use { it.readBytes().decodeToString() }.orEmpty()
        } catch (e: IOException) {
            if (connected && e is SocketTimeoutException) throw ServerException("UNREACHABLE", "$SLOW_NETWORK\nYour server at ${name()} did not answer in time.")
            throw unreachable()
        } finally {
            connection.disconnect()
        }
    }

    private fun networkChanged() = ServerException(NETWORK_CHANGED, "The phone changed its network.\nAsk again.")

    private fun unreachable() = ServerException("UNREACHABLE", "Cannot reach your server.\nCheck that it runs at ${name()}, and that this phone is on the right network.")

    private fun name() = server.substringAfter("://")
}
