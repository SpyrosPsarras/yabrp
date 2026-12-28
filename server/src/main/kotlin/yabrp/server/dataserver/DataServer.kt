package yabrp.server.dataserver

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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import yabrp.server.chargers.countries
import yabrp.server.chargers.importClient
import yabrp.server.chargers.setting
import yabrp.server.osm.OsmFiles
import yabrp.server.places.Places
import yabrp.server.places.geofabrikPlaces
import yabrp.server.structures.RoadStructures
import yabrp.server.structures.overpassStructures
import yabrp.server.visitor
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.hours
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
    val files = CountryFiles(dataDir.resolve("shared"), countries)
    val client = importClient()
    val imports = Imports(files, env, client, dataDir)
    val structures = RoadStructures(dataDir.resolve("structures"), overpassStructures(env, client))
    val kinds = mutableMapOf<String, OsmFiles<*>>("structures" to structures)
    // Not by itself, because it loads the whole map of each country.
    if (env.setting("YABRP_DATA_PLACES") == "1") kinds["places"] = Places(dataDir.resolve("places"), geofabrikPlaces(client, dataDir))
    // One kind after the other would leave the second one waiting for a day.
    for (files in kinds.values) CoroutineScope(Dispatchers.IO).launch { files.keepFresh { countries.toSet() } }
    CoroutineScope(Dispatchers.IO).launch {
        while (true) {
            imports.importDue()
            // Not more often: a large country costs the free Overpass server minutes, also when it fails.
            delay(6.hours)
        }
    }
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
        dataServer(files, env.setting("YABRP_DATA_BEHIND_PROXY") == "1", Metrics(imports.failures), osm = kinds)
    }.start(wait = true)
}

/** Whole countries and nothing else. No request is logged. */
fun Application.dataServer(
    files: CountryFiles,
    behindProxy: Boolean = false,
    metrics: Metrics = Metrics(),
    kilobytesPerMinute: Int = 100_000,
    osm: Map<String, OsmFiles<*>> = emptyMap(),
) {
    fun kilobytes(call: ApplicationCall): Int {
        val path = call.request.path()
        val name = path.substringAfterLast('/')
        val bytes = osm[path.substringBeforeLast('/').substringAfterLast('/')]?.bytes(name.removeSuffix(".json.gz")) ?: files.file(name)?.bytes
        return (bytes?.size ?: 0) / 1_000
    }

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
                get("/v1/countries.json") { call.send(files.list, ContentType.Application.Json) }
                get("/v1/chargers/{file}") {
                    val file = files.file(call.parameters["file"].orEmpty())
                    if (file == null) call.respond(HttpStatusCode.NotFound) else call.send(file, ContentType.Application.GZip)
                }
                for ((kind, countries) in osm) {
                    get("/v1/$kind.json") { call.send(Published(Json.encodeToString(countries.list).toByteArray()), ContentType.Application.Json) }
                    get("/v1/$kind/{file}") {
                        val bytes = countries.bytes(call.parameters["file"].orEmpty().removeSuffix(".json.gz"))
                        if (bytes == null) call.respond(HttpStatusCode.NotFound) else call.send(Published(bytes), ContentType.Application.GZip)
                    }
                }
            }
        }
        localPort(METRICS_PORT) { get("/metrics") { call.respondText(metrics.text(files)) } }
    }
}

private suspend fun ApplicationCall.send(file: Published, type: ContentType) {
    response.header(HttpHeaders.ETag, file.etag)
    response.cacheControl(CacheControl.MaxAge(3_600, visibility = CacheControl.Visibility.Public))
    val known = request.header(HttpHeaders.IfNoneMatch).orEmpty().split(',').map { it.trim().removePrefix("W/") }
    if (file.etag in known) respond(HttpStatusCode.NotModified) else respondBytes(file.bytes, type)
}

/** Numbers without addresses, in the Prometheus text format. */
class Metrics(private val importFailures: AtomicLong = AtomicLong()) {
    private val requests = ConcurrentHashMap<Int, AtomicLong>()
    private val sentBytes = AtomicLong()

    val plugin = createApplicationPlugin("DataServerMetrics") {
        on(ResponseSent) { call ->
            requests.computeIfAbsent(call.response.status()?.value ?: 0) { AtomicLong() }.incrementAndGet()
            call.response.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let(sentBytes::addAndGet)
        }
    }

    fun text(files: CountryFiles) = buildString {
        for ((status, count) in requests.toSortedMap()) appendLine("yabrp_data_requests_total{status=\"$status\"} $count")
        appendLine("yabrp_data_sent_bytes_total $sentBytes")
        appendLine("yabrp_data_import_failures_total $importFailures")
        for (entry in files.entries) {
            val labels = "{country=\"${entry.country}\",source=\"${entry.source}\"}"
            appendLine("yabrp_data_stations$labels ${entry.stations}")
            appendLine("yabrp_data_age_seconds$labels ${Duration.between(Instant.parse(entry.imported), Instant.now()).seconds}")
        }
    }
}
