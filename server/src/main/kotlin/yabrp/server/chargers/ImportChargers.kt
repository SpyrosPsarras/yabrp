package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.slf4j.LoggerFactory
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.planner.Charger
import java.nio.file.Path
import java.util.Locale
import kotlin.random.Random
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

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
    install(HttpTimeout) {
        connectTimeoutMillis = 30_000
        requestTimeoutMillis = 300_000
    }
}

/**
 * Imports the countries of YABRP_CHARGER_COUNTRIES now and then once a day, until it is cancelled. After a failure it
 * tries again in an hour or two. The random part keeps the servers of all households from asking at the same moment.
 */
suspend fun refreshChargers(
    env: Map<String, String>,
    dataDir: Path,
    store: ChargerStore,
    client: HttpClient = importClient(),
    wait: suspend (Duration) -> Unit = { delay(it) },
) {
    val countries = countries(env.setting("YABRP_CHARGER_COUNTRIES"))
    while (countries.isNotEmpty()) {
        val failed = countries.count { country ->
            try {
                log.info(importCountry(country, env, client, dataDir, store))
                false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) { // Also when a country does not fit in memory. The next day may be better.
                log.warn("$country: import failed, the old chargers stay. ${reason(e, env)}")
                true
            }
        }
        wait((if (failed > 0) 1.hours else 24.hours) + Random.nextInt(60).minutes)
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
    val chargers = chargerImporter(country, env, client, dataDir).chargers(country)
    check(chargers.isNotEmpty()) { "The source has no chargers for $country" }
    withContext(Dispatchers.IO) { store.replace(country, chargers) }
    return "$country: ${chargers.size} stations, ${chargers.count { it.connectors.isNotEmpty() }} with a known plug and power"
}

interface ChargerImporter {
    /**
     * The stations that the public can use. A connector without a known power is left out, because any guess would give
     * a wrong charge time. A station that has only such connectors comes with an empty list.
     */
    suspend fun chargers(country: String): List<Charger>
}

/**
 * YABRP_CHARGER_SOURCE is `shared`, `own` for only sources with a key of your own, or `osm`. Without it, a country comes
 * from the source that has your key, and else from the shared data server.
 */
// shortcut: one source per country, so there are no duplicates. Match stations by position and network
// when Norway must have Open Charge Map stations that NOBIL does not list (P13).
fun chargerImporter(country: String, env: Map<String, String>, client: HttpClient, dataDir: Path): ChargerImporter {
    val own = keyedSource(country, env)
    val source = when (env.setting("YABRP_CHARGER_SOURCE")) {
        null -> own
        "shared" -> null
        "own" -> checkNotNull(own) { "No own key for $country. Set YABRP_NOBIL_KEY (Norway and Sweden) or YABRP_OCM_KEY" }
        "osm" -> sources.single { it.name == "osm" }
        else -> error("YABRP_CHARGER_SOURCE can be shared, own or osm")
    }
    return source?.open(Access(client, env, dataDir, forSharing = false))
        ?: SharedImporter(client, env.setting("YABRP_DATA_URL") ?: SHARED_DATA_SERVER, dataDir.resolve("charger-cache"))
}

internal suspend fun HttpResponse.textOrFail(source: String): String {
    check(status.isSuccess()) { "$source answered with HTTP status ${status.value}" }
    return bodyAsText()
}

internal fun JsonObject.text(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

internal fun JsonObject.child(name: String): JsonObject? = this[name] as? JsonObject
