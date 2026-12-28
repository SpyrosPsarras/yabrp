package yabrp.server.plugs

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import yabrp.server.chargers.SHARED_DATA_SERVER
import yabrp.server.chargers.reason
import yabrp.server.chargers.setting
import yabrp.server.files.SharedFiles
import yabrp.server.planner.Charger
import yabrp.shared.plan.PlugsNow
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** An older value helps nobody. */
private val OLDEST = Duration.ofMinutes(30)
private val TRY_AGAIN = Duration.ofMinutes(2)

/** A feed that brings its news by itself. */
interface LiveFeed : PlugFeed {
    fun snapshot(): Snapshot?
}

/**
 * Says how many plugs of a charger are free. It asks a feed only when a plan needs its country, for the whole country in one call, and at
 * most as often as the feed allows. A plan waits [patience] for it and takes the value before when it is not too old.
 */
class FreePlugs(
    private val feeds: List<PlugFeed>,
    private val client: HttpClient,
    private val scope: CoroutineScope,
    private val patience: kotlin.time.Duration = 5.seconds,
    private val clock: () -> Instant = Instant::now,
) {
    private val log = LoggerFactory.getLogger("yabrp.plugs")
    private val newest = ConcurrentHashMap<PolledFeed, Snapshot>()
    private val asked = ConcurrentHashMap<PolledFeed, Instant>()
    private val running = ConcurrentHashMap<PolledFeed, Job>()

    /** These chargers with what is known about their plugs now. */
    suspend fun now(chargers: List<Charger>): List<Charger> {
        val needed = chargers.mapTo(HashSet()) { it.source }
        val here = feeds.filter { feed -> feed.sources.any { it in needed } }
        if (here.isEmpty()) return chargers
        withTimeoutOrNull(patience) { here.filterIsInstance<PolledFeed>().mapNotNull(::refresh).joinAll() }
        val now = clock()
        val known = here.mapNotNull { feed ->
            val snapshot = if (feed is LiveFeed) feed.snapshot() else newest[feed]
            snapshot?.let { feed to it }
        }
        return chargers.map { charger -> known.firstNotNullOfOrNull { (feed, snapshot) -> if (charger.source in feed.sources) charger.with(snapshot, now) else null } ?: charger }
    }

    private fun refresh(feed: PolledFeed): Job? = running.compute(feed) { _, job ->
        val now = clock()
        val last = asked[feed]
        if (job?.isActive == true) return@compute job
        val wait = if (newest[feed] == null) TRY_AGAIN else feed.every
        if (last != null && last.plus(wait).isAfter(now)) return@compute null
        asked[feed] = now
        scope.launch {
            try {
                newest[feed] = feed.read(client, now)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.warn("No news about free plugs from ${feed.sources.joinToString()}. ${reason(e, emptyMap())}")
            }
        }
    }

    private fun Charger.with(snapshot: Snapshot, now: Instant): Charger? {
        fun count(plugs: List<PlugStatus>, at: Instant): PlugsNow? {
            if (Duration.between(at, now) > OLDEST) return null
            val states = plugs.mapNotNull { it.believable(now) }
            if (states.isEmpty()) return null
            return PlugsNow(states.count { it == PlugState.FREE }, states.size, states.count { it == PlugState.BROKEN }, at.toEpochMilli(), snapshot.byStation)
        }
        if (snapshot.byStation) {
            val station = snapshot.plugs[id.substringAfter(':')]?.let { count(it, snapshot.stationAt(id.substringAfter(':'))) } ?: return null
            return copy(connectors = connectors.map { it.copy(now = station) })
        }
        return copy(connectors = connectors.map { plug -> plug.copy(now = count(plug.ids.mapNotNull { snapshot.plugs[it]?.single() }, snapshot.at)) })
    }
}

/** NOBIL through a yabrp data server. It is asked on a fixed schedule, or the server would learn when somebody plans a trip. */
class SharedPlugs(private val shared: SharedFiles, override val countries: Set<String>, private val clock: () -> Instant = Instant::now) : LiveFeed {
    private val log = LoggerFactory.getLogger("yabrp.plugs")
    override val sources = setOf("nobil")
    private val newest = ConcurrentHashMap<String, Snapshot>()

    override fun snapshot(): Snapshot? = newest.values.toList().takeIf { it.isNotEmpty() }?.let { all ->
        // A station has the time of its country.
        Snapshot(all.minOf { it.at }, all.flatMap { it.plugs.entries }.associate { it.key to it.value }, byStation = true, stationTimes = all.flatMap { one -> one.plugs.keys.map { it to one.at } }.toMap())
    }

    suspend fun run(wanted: suspend () -> Set<String>) {
        while (true) {
            for (country in wanted() intersect countries) {
                try {
                    newest[country] = readPlugs(shared.file(PLUG_FILES, country).bytes, country)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    log.warn("No news about free plugs in $country. ${reason(e, emptyMap())}")
                }
            }
            delay(10.minutes)
        }
    }
}

/**
 * What the settings allow. The open feeds need nothing. NOBIL needs YABRP_NOBIL_LIVE_KEY, or YABRP_FREE_PLUGS=shared for the data
 * server. YABRP_FREE_PLUGS=off asks nobody.
 */
fun freePlugs(env: Map<String, String>, client: HttpClient, scope: CoroutineScope, countries: suspend () -> Set<String>): FreePlugs? {
    val setting = env.setting("YABRP_FREE_PLUGS")
    check(setting in listOf(null, "off", "shared")) { "YABRP_FREE_PLUGS can be off or shared" }
    if (setting == "off") return null
    val key = env.setting("YABRP_NOBIL_LIVE_KEY")
    val server = env.setting("YABRP_DATA_URL") ?: SHARED_DATA_SERVER
    val nobil: LiveFeed? = when {
        key != null -> NobilStream(client, key).also { scope.launch { it.run() } }
        setting == "shared" -> SharedPlugs(SharedFiles(client, checkNotNull(server) { "The shared data server has no address yet. Set YABRP_DATA_URL" }), setOf("NO", "SE")).also { scope.launch { it.run(countries) } }
        else -> null
    }
    return FreePlugs(openPlugFeeds + listOfNotNull(nobil), client, scope)
}
