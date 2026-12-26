package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.planner.Charger
import java.nio.file.Path
import java.util.Locale
import kotlin.system.exitProcess

/** The program argument `import-chargers NO SE`. Ends the process with 1 when a country failed. */
fun main(args: Array<String>) {
    if (args.isEmpty()) {
        System.err.println("Name the countries, for example: import-chargers NO SE")
        exitProcess(2)
    }
    val dataDir = Path.of(System.getenv("YABRP_DATA_DIR") ?: "/data")
    val database = Database(dataDir.resolve("yabrp.db"))
    database.migrate()
    val client = HttpClient(CIO) {
        // The Overpass and NOBIL terms ask for a name and a way to reach the project.
        install(UserAgent) { agent = "yabrp/0.1 (+https://github.com/SpyrosPsarras/yabrp)" }
        install(HttpTimeout) {
            requestTimeoutMillis = 300_000
            socketTimeoutMillis = 300_000
        }
    }
    val failed = client.use {
        args.filter { country ->
            runCatching {
                runBlocking { println(importCountry(country, System.getenv(), client, dataDir, ChargerStore(database))) }
            }.onFailure { System.err.println("$country: import failed, the old chargers stay. ${it.message}") }.isFailure
        }
    }
    if (failed.isNotEmpty()) exitProcess(1)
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

// shortcut: one source per country, so there are no duplicates. Match stations by position and network
// when Norway must have Open Charge Map stations that NOBIL does not list (P13).
fun chargerImporter(country: String, env: Map<String, String>, client: HttpClient, dataDir: Path): ChargerImporter {
    fun setting(name: String) = env[name]?.takeIf { it.isNotBlank() }
    val named = setting("YABRP_CHARGER_SOURCE")
    if (named == "osm") {
        // Its terms allow use by apps without a key. It has Europe only.
        val url = setting("YABRP_OVERPASS_URL") ?: "https://ovp.dresel.systems/api/interpreter"
        return OsmImporter(client, url, dataDir.resolve("charger-cache"))
    }
    check(named == null) { "YABRP_CHARGER_SOURCE can only be osm" }
    val nobilKey = setting("YABRP_NOBIL_KEY")
    if (nobilKey != null && country in nobilCountries) return NobilImporter(client, nobilKey)
    val ocmKey = checkNotNull(setting("YABRP_OCM_KEY")) {
        "No charger source for $country. Set YABRP_OCM_KEY, YABRP_NOBIL_KEY (Norway and Sweden) or YABRP_CHARGER_SOURCE=osm"
    }
    return OcmImporter(client, ocmKey)
}

internal suspend fun HttpResponse.textOrFail(source: String): String {
    check(status.isSuccess()) { "$source answered with HTTP status ${status.value}" }
    return bodyAsText()
}

internal fun JsonObject.text(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

internal fun JsonObject.child(name: String): JsonObject? = this[name] as? JsonObject
