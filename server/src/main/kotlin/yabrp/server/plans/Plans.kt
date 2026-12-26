package yabrp.server.plans

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import yabrp.server.google.ExternalSources
import yabrp.server.google.SOURCE_UNAVAILABLE
import yabrp.server.planner.ChargerSource
import yabrp.server.planner.ElevationSource
import yabrp.server.planner.LatLon
import yabrp.server.planner.Planner
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteSource
import yabrp.server.planner.SourceException
import yabrp.server.planner.WeatherSource
import yabrp.shared.api.PlanResponse
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.VehicleProfile
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private const val KEPT_PLANS = 200

/** Why a plan came out as it did. Design 12.1, without the parts that the prototype does not have. */
@Serializable
data class PlanTrace(
    val id: String,
    val created: String,
    val request: PlanRequest,
    val sources: String,
    val calls: List<TracedCall>,
    val stops: List<PlanStop>,
    val status: PlanStatus,
    val code: String?,
    val reason: String?,
    val durationMs: Long,
)

/** [result] starts with ok, is an error code, or is "stopped" at the time limit. */
@Serializable
data class TracedCall(val source: String, val startMs: Long, val durationMs: Long, val result: String)

/** Makes plans and keeps the last ones with their traces. */
// shortcut: in memory, so a restart forgets them. Move them to the database when plans get owners (I8).
class Plans(
    private val sources: ExternalSources,
    private val sourcesName: String,
    private val chargers: ChargerSource,
    private val timeLimit: Duration,
) {
    private class Saved(val response: PlanResponse, val trace: PlanTrace)

    private val log = LoggerFactory.getLogger("yabrp.server.plans")
    private val saved = Collections.synchronizedMap(object : LinkedHashMap<String, Saved>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Saved>) = size > KEPT_PLANS
    })

    fun find(id: String) = saved[id]?.response

    fun trace(id: String) = saved[id]?.trace

    @OptIn(ExperimentalUuidApi::class)
    suspend fun create(request: PlanRequest, vehicle: VehicleProfile): PlanResponse {
        val id = Uuid.generateV7().toString()
        val created = Instant.now()
        val calls = Calls(id)
        val planner = Planner(calls.Routes(), calls.Elevation(), calls.Weather(), calls.Chargers())
        val bestSoFar = AtomicReference<Plan>()
        val plan = try {
            withTimeoutOrNull(timeLimit) { withContext(Dispatchers.Default) { planner.plan(request, vehicle, bestSoFar::set) } }
                ?: bestSoFar.get()
                ?: Plan(PlanStatus.ERROR, code = SOURCE_UNAVAILABLE, reason = "Planning took too long, more than $timeLimit. Try again later")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("plan {} failed", id, e)
            throw e
        }
        val durationMs = calls.passedMs()
        val trace = PlanTrace(id, created.toString(), request, sourcesName, calls.done.toList(), plan.stops, plan.status, plan.code, plan.reason, durationMs)
        // The reason can name a place, so it is only in the trace.
        log.info("plan {} {} {} stops={} calls={} ms={}", id, plan.status.name.lowercase(), plan.code ?: "-", plan.stops.size, trace.calls.size, durationMs)
        return PlanResponse(id, plan).also { saved[id] = Saved(it, trace) }
    }

    /** Passes everything on to the sources and writes down how each call went, without places. */
    private inner class Calls(private val id: String) {
        private val start = TimeSource.Monotonic.markNow()
        val done = CopyOnWriteArrayList<TracedCall>()

        fun passedMs() = start.elapsedNow().inWholeMilliseconds

        private suspend fun <T> call(source: String, ask: suspend () -> T, describe: (T) -> String): T {
            val startMs = passedMs()
            var result = "stopped"
            try {
                return ask().also { result = "ok, ${describe(it)}" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                result = (e as? SourceException)?.code ?: e.javaClass.simpleName
                throw e
            } finally {
                val call = TracedCall(source, startMs, passedMs() - startMs, result)
                done += call
                log.info("plan {} {} {} ms={}", id, source, result, call.durationMs)
            }
        }

        inner class Routes : RouteSource by sources.routes {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions) =
                call("routes", { sources.routes.route(waypoints, options) }) { route ->
                    "${route.legs.size} legs, ${route.legs.sumOf { it.steps.size }} steps, ${route.legs.sumOf { it.distanceM }.toInt() / 1000} km"
                }
        }

        inner class Elevation : ElevationSource by sources.elevation {
            override suspend fun elevations(points: List<LatLon>) =
                call("elevation", { sources.elevation.elevations(points) }) { "${it.size} heights" }
        }

        inner class Weather : WeatherSource by sources.weather {
            override suspend fun weather(points: List<LatLon>, times: List<Instant>) =
                call("weather", { sources.weather.weather(points, times) }) { "${it.size} forecasts" }
        }

        inner class Chargers : ChargerSource by chargers {
            override suspend fun near(line: List<LatLon>, distanceM: Double) =
                call("chargers", { chargers.near(line, distanceM) }) { "${it.size} stations" }
        }
    }
}
