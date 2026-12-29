package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.pingInterval
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.slf4j.LoggerFactory
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.files.SharedFiles
import yabrp.server.planner.Charger
import java.nio.file.Path
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

private val log = LoggerFactory.getLogger("yabrp.chargers")

/** The program argument `import-chargers NO SE`. Ends the process with 1 when a country failed. */
fun main(args: Array<String>) {
    if (args.isEmpty()) {
        System.err.println("Name the countries, for example: import-chargers NO SE")
        exitProcess(2)
    }
    val dataDir = Path.of(System.getenv("YABRP_DATA_DIR") ?: "/data")
    val database = Database(dataDir.resolve("yabrp.db"))
    database.migrate()
    val failed = importClient().use { client ->
        args.filter { country ->
            runCatching {
                runBlocking { println(importCountry(country, System.getenv(), client, dataDir, ChargerStore(database))) }
            }.onFailure { System.err.println("$country: import failed, the old chargers stay. ${reason(it, System.getenv())}") }.isFailure
        }
    }
    if (failed.isNotEmpty()) exitProcess(1)
}

// Not CIO, which cannot speak TLS 1.3.
fun importClient() = HttpClient(Java) {
    // The Overpass and NOBIL terms ask for a name and a way to reach the project.
    install(UserAgent) { agent = "yabrp/0.1 (+https://github.com/SpyrosPsarras/yabrp)" }
    // For NOBIL's stream.
    install(WebSockets) { pingInterval = 30.seconds }
    install(HttpTimeout) {
        connectTimeoutMillis = 30_000
        requestTimeoutMillis = 300_000
    }
}

/**
 * Imports every country that is not here or a day old, and then all once a day, until it is cancelled. The countries are those of
 * YABRP_CHARGER_COUNTRIES and those that a trip has loaded. After a failure it tries that country again in an hour or two. The
 * random part keeps the servers of all households from asking at the same moment.
 */
suspend fun refreshChargers(
    env: Map<String, String>,
    dataDir: Path,
    store: ChargerStore,
    client: HttpClient = importClient(),
    wait: suspend (Duration) -> Unit = { delay(it) },
) {
    val yesterday = Instant.now() - 1.days.toJavaDuration()
    var fresh = store.countries().filterValues { it > yesterday }.keys
    while (true) {
        val due = countries(env.setting("YABRP_CHARGER_COUNTRIES")).toSet() + store.countries().keys - fresh
        val failed = due.filter { country ->
            try {
                loadCountry(country, env, client, dataDir, store)
                false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                true
            }
        }
        fresh = if (failed.isEmpty()) emptySet() else fresh + due - failed.toSet()
        wait((if (failed.isEmpty()) 24.hours else 1.hours) + Random.nextInt(60).minutes)
    }
}

/** [importCountry] with its result in the log. */
suspend fun loadCountry(country: String, env: Map<String, String>, client: HttpClient, dataDir: Path, store: ChargerStore) {
    try {
        log.info(importCountry(country, env, client, dataDir, store))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) { // Also when a country does not fit in memory. The next day may be better.
        log.warn("$country: import failed, the old chargers stay. ${reason(e, env)}")
        throw e
    }
}

/** "NO, SE" */
fun countries(setting: String?) = setting.orEmpty().split(',', ' ').filter { it.isNotEmpty() }.distinct()

/** What went wrong, without a key and without the reply, which can hold contact details. */
fun reason(error: Throwable, env: Map<String, String>): String {
    // Parsers quote the text that they could not read.
    val quotes = error is SerializationException || error is NumberFormatException
    val text = if (quotes) "The reply has an unexpected format" else error.message ?: error.javaClass.simpleName
    return sources.mapNotNull { source -> source.keySetting?.let(env::setting) }.fold(text) { it, key -> it.replace(key, "***") }
}

/** Replaces the chargers of one country, or throws and changes nothing. Returns a line for the log. */
suspend fun importCountry(
    country: String,
    env: Map<String, String>,
    client: HttpClient,
    dataDir: Path,
    store: ChargerStore,
): String {
    require(country in Locale.getISOCountries()) { "$country is not a country code such as NO" }
    val importer = chargerImporter(country, env, client, dataDir)
    // Only the countries of one source take turns, so a slow source does not hold up the others.
    return turns.computeIfAbsent(importer.javaClass) { Mutex() }.withLock { import(country, importer, store) }
}

/** A large country takes a good part of a small server's memory, and the free servers want one request at a time. */
private val turns = ConcurrentHashMap<Class<*>, Mutex>()

private suspend fun import(country: String, importer: ChargerImporter, store: ChargerStore): String {
    val chargers = importer.chargers(country)
    check(chargers.isNotEmpty()) { "The source has no chargers for $country" }
    withContext(Dispatchers.IO) { store.replace(country, chargers, importer.asOf ?: Instant.now()) }
    return "$country: ${chargers.size} stations, ${chargers.count { it.usable }} with a known plug and power"
}

interface ChargerImporter {
    /**
     * The stations that the public can use. A connector without a known power is left out, because any guess would give
     * a wrong charge time. A station that has only such connectors comes with an empty list. OpenStreetMap keeps the fast ones, marked.
     */
    suspend fun chargers(country: String): List<Charger>

    /** After [chargers], when the source itself got them. Null when they are of now. */
    val asOf: Instant? get() = null
}

/**
 * YABRP_CHARGER_SOURCE is `shared`, `own` for only sources with a key of your own, `open` for the best source without the shared
 * data server, or `osm`. Without it, a country comes from the source that has your key, else from the shared data server, and as long
 * as that has no address, from the best open source.
 */
// shortcut: one source per country, so there are no duplicates. Match stations by position and network
// when Norway must have Open Charge Map stations that NOBIL does not list (P13).
fun chargerImporter(country: String, env: Map<String, String>, client: HttpClient, dataDir: Path): ChargerImporter {
    val own = keyedSource(country, env)
    val shared = env.setting("YABRP_DATA_URL") ?: SHARED_DATA_SERVER
    val source = when (env.setting("YABRP_CHARGER_SOURCE")) {
        null -> own ?: if (shared == null) bestSource(country, env) else null
        "shared" -> null
        "own" -> checkNotNull(own) { "No own key for $country. Set YABRP_NOBIL_KEY (Norway and Sweden) or YABRP_OCM_KEY" }
        "open" -> bestSource(country, env)
        "osm" -> sources.single { it.name == "osm" }
        else -> error("YABRP_CHARGER_SOURCE can be shared, own, open or osm")
    }
    return source?.open(Access(client, env, dataDir, forSharing = false))
        ?: SharedImporter(SharedFiles(client, checkNotNull(shared) { "The shared data server has no address yet. Set YABRP_DATA_URL" }), dataDir.resolve("charger-cache"))
}

internal suspend fun HttpResponse.textOrFail(source: String): String {
    check(status.isSuccess()) { "$source answered with HTTP status ${status.value}" }
    return bodyAsText()
}

internal fun JsonObject.text(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

internal fun JsonObject.child(name: String): JsonObject? = this[name] as? JsonObject
