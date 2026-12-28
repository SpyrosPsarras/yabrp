package yabrp.server.dataserver

import io.ktor.client.HttpClient
import io.ktor.http.CacheControl
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.application.install
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.response.cacheControl
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.localPort
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import yabrp.server.chargers.Access
import yabrp.server.chargers.CHARGER_FILES
import yabrp.server.chargers.bestSource
import yabrp.server.chargers.countries
import yabrp.server.chargers.importClient
import yabrp.server.chargers.open
import yabrp.server.chargers.readCountryFile
import yabrp.server.chargers.setting
import yabrp.server.chargers.writeCountryFile
import yabrp.server.files.FileKeeper
import yabrp.server.files.FileStore
import yabrp.server.files.Made
import yabrp.server.files.StoredFile
import yabrp.server.files.sha256
import yabrp.server.plugs.LiveFeed
import yabrp.server.plugs.NobilStream
import yabrp.server.plugs.PLUG_FILES
import yabrp.server.plugs.openPlugFeeds
import yabrp.server.plugs.writePlugs
import yabrp.server.places.PLACE_FILES
import yabrp.server.places.placeKeeper
import yabrp.server.structures.STRUCTURE_FILES
import yabrp.server.structures.overpassStructureKeeper
import yabrp.server.visitor
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.minutes

private const val PORT = 8090

/** For Prometheus. Never publish it. */
private const val METRICS_PORT = 8091

private val perAddress = RateLimitName("address")
private val inTotal = RateLimitName("total")

/** The program argument `data-server`. Settings are in docs/data-server.md. */
fun main() {
    val env = System.getenv()
    val countries = countries(env.setting("YABRP_DATA_COUNTRIES"))
    require(countries.isNotEmpty() && countries.all { it in Locale.getISOCountries() }) {
        "Set YABRP_DATA_COUNTRIES to country codes, for example NO,SE"
    }
    val dataDir = Path.of(env.setting("YABRP_DATA_DIR") ?: "/data")
    val files = FileStore(dataDir.resolve("shared"), listOf(CHARGER_FILES, STRUCTURE_FILES, PLUG_FILES, PLACE_FILES), countries.toSet())
    val client = importClient()
    // To add a kind of data, add it to the list above and its keeper here.
    val keepers = listOfNotNull(
        chargerKeeper(env, client, files, dataDir), overpassStructureKeeper(env, client, files),
        // Not by itself, because it loads the whole map of each country.
        if (env.setting("YABRP_DATA_PLACES") == "1") placeKeeper(client, files, dataDir) else null,
    )
    val background = CoroutineScope(Dispatchers.IO)
    for (keeper in keepers) background.launch { keeper.keep { countries.toSet() } }
    val nobil = env.setting("YABRP_NOBIL_LIVE_KEY")?.let { key -> NobilStream(client, key).also { background.launch { it.run() } } }
    val plugs = plugKeeper(env, client, files, nobil)
    val open = env.setting("YABRP_DATA_PLUGS") == "all"
    background.launch { plugs.keep { plugCountries(files, countries.toSet(), nobil, open) } }
    val address = env.setting("YABRP_DATA_HOST") ?: "0.0.0.0"
    embeddedServer(
        Netty,
        configure = {
            for (number in listOf(PORT, METRICS_PORT)) {
                connector {
                    host = address
                    port = number
                }
            }
            // A visitor that sends or reads too slowly loses the connection.
            requestReadTimeoutSeconds = 60
            responseWriteTimeoutSeconds = 60
        },
    ) {
        dataServer(files, env.setting("YABRP_DATA_BEHIND_PROXY") == "1", Metrics { (keepers + plugs).sumOf { it.failures.get() } })
    }.start(wait = true)
}

/** The chargers from the best source for each country, once a day. After a failure not before 6 hours, because a large country costs the free Overpass server minutes. */
fun chargerKeeper(env: Map<String, String>, client: HttpClient, files: FileStore, dataDir: Path) = FileKeeper(
    files, CHARGER_FILES, every = Duration.ofDays(1), retry = Duration.ofHours(6), env, outdated = { it.entry.source != bestSource(it.entry.country, env).name },
) { country ->
    val source = bestSource(country, env)
    val importer = source.open(Access(client, env, dataDir, forSharing = true))
    Made(writeCountryFile(country, source, importer.chargers(country)), importer.asOf)
}

/** The countries that have a feed of free plugs for the chargers that are here. With [open] also those without a key, which a yabrp server asks itself. */
fun plugCountries(files: FileStore, countries: Set<String>, nobil: LiveFeed?, open: Boolean) = countries.filter { country ->
    val source = files.find(CHARGER_FILES.name, country)?.entry?.source
    if (nobil != null && source in nobil.sources) nobil.snapshot() != null else open && openPlugFeeds.any { country in it.countries && source in it.sources }
}.toSet()

/** Which plugs are free, every five minutes. Only of the chargers that this server hands out. */
fun plugKeeper(env: Map<String, String>, client: HttpClient, files: FileStore, nobil: LiveFeed?) = FileKeeper(files, PLUG_FILES, every = Duration.ofMinutes(5), retry = Duration.ofMinutes(5), env) { country ->
    val chargers = files.find(CHARGER_FILES.name, country)!!
    val feed = openPlugFeeds.find { country in it.countries && chargers.entry.source in it.sources }
    val snapshot = feed?.read(client) ?: checkNotNull(nobil?.snapshot()) { "NOBIL's stream has said nothing yet" }
    val stations = readCountryFile(chargers.bytes, country).chargers
    val has = if (snapshot.byStation) stations.map { it.id.substringAfter(':') } else stations.flatMap { it.connectors }.flatMap { it.ids }
    Made(writePlugs(country, chargers.entry.source, snapshot, has.toSet()), snapshot.at)
}

/** Whole countries and nothing else. No request is logged. */
fun Application.dataServer(
    files: FileStore,
    behindProxy: Boolean = false,
    metrics: Metrics = Metrics(),
    kilobytesPerMinute: Int = 100_000,
) {
    fun file(call: ApplicationCall): StoredFile? {
        val (kind, name) = call.request.path().removePrefix("/v1/").split('/').takeIf { it.size == 2 } ?: return null
        return if (name.endsWith(".json.gz")) files.find(kind, name.removeSuffix(".json.gz")) else null
    }
    fun kilobytes(call: ApplicationCall) = (file(call)?.bytes?.size ?: 0) / 1_000

    // Both limits count kilobytes. A yabrp server asks once a day for the list and for the countries that changed.
    // The addresses are in memory only, for some minutes.
    install(RateLimit) {
        register(perAddress) {
            // 60 small requests, or 15 files of 2 MB.
            rateLimiter(limit = 30_000, refillPeriod = 10.minutes)
            requestKey { it.visitor(behindProxy) }
            requestWeight { call, _ -> maxOf(500, kilobytes(call)) }
        }
        register(inTotal) {
            // 100 MB a minute is 13 Mbit/s.
            rateLimiter(limit = kilobytesPerMinute, refillPeriod = 1.minutes)
            requestWeight { call, _ -> maxOf(10, kilobytes(call)) }
        }
    }
    install(metrics.plugin)
    routing {
        get("/healthz") { call.respondText("""{"status":"ok"}""", ContentType.Application.Json) }
        // The address comes first, so that one visitor cannot use up the total.
        rateLimit(perAddress) {
            rateLimit(inTotal) {
                get("/v1/files.json") { files.list().let { call.send(it, "\"${sha256(it)}\"", ContentType.Application.Json) } }
                get("/v1/{kind}/{file}") {
                    val file = file(call)
                    if (file == null) call.respond(HttpStatusCode.NotFound) else call.send(file.bytes, file.etag, ContentType.Application.GZip)
                }
            }
        }
        localPort(METRICS_PORT) { get("/metrics") { call.respondText(metrics.text(files)) } }
    }
}

private suspend fun ApplicationCall.send(bytes: ByteArray, etag: String, type: ContentType) {
    response.header(HttpHeaders.ETag, etag)
    response.cacheControl(CacheControl.MaxAge(3_600, visibility = CacheControl.Visibility.Public))
    val known = request.header(HttpHeaders.IfNoneMatch).orEmpty().split(',').map { it.trim().removePrefix("W/") }
    if (etag in known) respond(HttpStatusCode.NotModified) else respondBytes(bytes, type)
}

/** Numbers without addresses, in the Prometheus text format. */
class Metrics(private val importFailures: () -> Long = { 0 }) {
    private val requests = ConcurrentHashMap<Int, AtomicLong>()
    private val sentBytes = AtomicLong()

    val plugin = createApplicationPlugin("DataServerMetrics") {
        on(ResponseSent) { call ->
            requests.computeIfAbsent(call.response.status()?.value ?: 0) { AtomicLong() }.incrementAndGet()
            call.response.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let(sentBytes::addAndGet)
        }
    }

    fun text(files: FileStore) = buildString {
        for ((status, count) in requests.toSortedMap()) appendLine("yabrp_data_requests_total{status=\"$status\"} $count")
        appendLine("yabrp_data_sent_bytes_total $sentBytes")
        appendLine("yabrp_data_import_failures_total ${importFailures()}")
        for (file in files.all) {
            val entry = file.entry
            val labels = "{kind=\"${entry.kind}\",country=\"${entry.country}\",source=\"${entry.source}\"}"
            appendLine("yabrp_data_count$labels ${entry.count}")
            appendLine("yabrp_data_age_seconds$labels ${Duration.between(Instant.parse(entry.asOf), Instant.now()).seconds}")
            appendLine("yabrp_data_check_age_seconds$labels ${Duration.between(file.checked, Instant.now()).seconds}")
        }
    }
}
