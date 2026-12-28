package yabrp.server.chargers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import yabrp.server.planner.Charger
import yabrp.server.planner.ChargerSource
import yabrp.server.planner.LatLon
import yabrp.server.plugs.FreePlugs
import yabrp.shared.api.LoadingCountry
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The free Overpass server took 90 to 138 seconds for Denmark and Norway. The second country counts as long as the first one took. */
private val USUAL = 150.seconds

/** A country that failed is asked for again after this time, by the next plan that needs it. */
private val TRY_AGAIN = 10.minutes

/**
 * The chargers along a road. Loads the countries on the road that the database does not have yet, so nobody has to know about
 * a setting. A search waits [patience] for them, enough for a file from a data server. A first plan waits [planPatience], enough for
 * most countries from OpenStreetMap and short enough for the 180 seconds of the app. The loading goes on when nobody waits.
 */
class RoadChargers(
    private val store: ChargerStore,
    private val scope: CoroutineScope,
    private val patience: Duration = 20.seconds,
    val planPatience: Duration = 90.seconds,
    private val plugs: FreePlugs? = null,
    /** Throws when it fails, after it has written down why. */
    private val load: suspend (String) -> Unit,
) : ChargerSource {
    private class Loading(val job: Job, val since: ComparableTimeMark)

    private val loading = ConcurrentHashMap<String, Loading>()

    @Volatile
    private var usual = USUAL
    private val failed = ConcurrentHashMap<String, ComparableTimeMark>()

    override suspend fun near(line: List<LatLon>, distanceM: Double): List<Charger> {
        wait(line, patience)
        return now(store.near(line, distanceM))
    }

    /** With the plugs that are free, where somebody knows it. */
    suspend fun now(chargers: List<Charger>) = plugs?.now(chargers) ?: chargers

    /** Starts to load what the road needs, before somebody asks for it. */
    suspend fun prepare(line: List<LatLon>) = (Borders.along(line) - store.countries().keys).mapNotNull(::start)

    suspend fun wait(line: List<LatLon>, time: Duration) {
        withTimeoutOrNull(time) { prepare(line).joinAll() }
    }

    fun loading(): List<LoadingCountry> = loading.filterValues { it.job.isActive }.map { (country, it) ->
        LoadingCountry(Borders.name(country), it.since.elapsedNow().inWholeSeconds, usual.inWholeSeconds)
    }

    private fun start(country: String): Job? = loading.compute(country) { _, now ->
        val failedNow = failed[country]?.let { it.elapsedNow() < TRY_AGAIN } == true
        if (now?.job?.isActive == true || failedNow) return@compute now
        val since = TimeSource.Monotonic.markNow()
        Loading(scope.launch {
            try {
                load(country)
                failed -= country
                usual = since.elapsedNow().coerceAtLeast(5.seconds)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) { // Also when a country does not fit in memory. load has logged it.
                failed[country] = TimeSource.Monotonic.markNow()
            }
        }, since)
    }?.job?.takeIf { it.isActive }

    override suspend fun missing(line: List<LatLon>): String? {
        val missing = Borders.along(line) - store.countries().keys
        if (missing.isEmpty()) return null
        val (broken, coming) = missing.partition { loading[it]?.job?.isActive != true && failed.containsKey(it) }
        return listOfNotNull(
            "yabrp has no charger data for ${names(missing)} yet",
            "It is loading ${names(coming)} now, so try again in a few minutes".takeIf { coming.isNotEmpty() },
            "Loading ${names(broken)} failed, and the log of the server says why".takeIf { broken.isNotEmpty() },
        ).joinToString(". ")
    }

    private fun names(countries: Collection<String>) = countries.map(Borders::name).let {
        if (it.size < 2) it.joinToString() else "${it.dropLast(1).joinToString()} and ${it.last()}"
    }
}
