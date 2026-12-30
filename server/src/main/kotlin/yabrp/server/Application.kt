package yabrp.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ServerReady
import io.ktor.server.application.install
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.http.content.ETagProvider
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.CompressionConfig
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.compression.minimumSize
import io.ktor.server.plugins.compression.condition
import io.ktor.server.plugins.conditionalheaders.ConditionalHeaders
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.localPort
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import yabrp.server.abrp.abrpRoutes
import yabrp.server.api.apiRoutes
import yabrp.server.api.installErrorReplies
import yabrp.server.chargers.ChargerStore
import yabrp.server.chargers.RoadChargers
import yabrp.server.chargers.importClient
import yabrp.server.chargers.loadCountry
import yabrp.server.chargers.refreshChargers
import yabrp.server.chargers.setting
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.files.FileStore
import yabrp.server.google.ExternalSources
import yabrp.server.google.externalSources
import yabrp.server.planner.ChargerSource
import yabrp.server.plans.CarSettingsStore
import yabrp.server.plans.History
import yabrp.server.plans.PlanStore
import yabrp.server.plans.Plans
import yabrp.server.plans.SavedPlaces
import yabrp.server.plans.Telemetry
import yabrp.server.plans.learnCharge
import yabrp.server.plugs.freePlugs
import yabrp.server.share.LinkStore
import yabrp.server.places.PLACE_FILES
import yabrp.server.places.Amenities
import yabrp.server.places.SpeedCameras
import yabrp.server.places.speedCameras
import yabrp.server.places.amenityKeeper
import yabrp.server.structures.STRUCTURE_FILES
import yabrp.server.structures.structureKeeper
import yabrp.server.planner.FerryLine
import yabrp.server.structures.KnownTunnels
import yabrp.server.structures.RoadStructures
import yabrp.shared.Health
import java.nio.file.Path
import java.time.Instant
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import yabrp.server.chargers.main as importChargers
import yabrp.server.dataserver.main as dataServer
import yabrp.server.places.main as importPlaces
import yabrp.server.vehicles.OwnCars

const val VERSION = "0.1"

/** Smaller answers grow with gzip's own bytes and headers. */
private const val MIN_GZIP_BYTES = 1_000L

private const val COMMANDS = """Without a command, yabrp starts the server. The commands:
  code                    shows the access code
  new-code                makes a new access code. The old one stops at once
  send-token              shows a token for tools that may only send live data
  new-send-token          makes a new one. The old one stops at once
  backup                  writes a copy of the database to backup.db in the data folder
  import-chargers NO SE   loads the chargers of these countries now
  import-places NO        loads toilets, food, shops, playgrounds, hotels and speed cameras of these countries from OpenStreetMap. Norway is a download of 1.4 GB
  data-server             starts the shared charger data server"""

fun main(args: Array<String>) {
    val env = System.getenv()
    val dataDir = Path.of(env.setting("YABRP_DATA_DIR") ?: "/data")
    try {
        when (args.firstOrNull()) {
            null -> serve(env, dataDir)
            "code" -> println(checkNotNull(AccessCode.of(env, dataDir)) { "This server has no code, because YABRP_SOURCES is set" }.current())
            "new-code" -> println(checkNotNull(AccessCode.of(env, dataDir)) { "This server has no code, because YABRP_SOURCES is set" }.replace())
            "send-token" -> println(AccessCode.toSend(dataDir).current())
            "new-send-token" -> println(AccessCode.toSend(dataDir).replace())
            "backup" -> dataDir.resolve("backup.db").let { Database(dataDir.resolve("yabrp.db")).copyTo(it); println("The copy is in $it") }
            "import-chargers" -> importChargers(args.drop(1).toTypedArray())
            "import-places" -> importPlaces(args.drop(1).toTypedArray())
            "data-server" -> dataServer()
            else -> {
                System.err.println(COMMANDS)
                exitProcess(2)
            }
        }
    } catch (e: IllegalStateException) { // The checks of the settings, written for the user.
        System.err.println(e.message)
        exitProcess(1)
    }
}

private fun serve(env: Map<String, String>, dataDir: Path) {
    val database = Database(dataDir.resolve("yabrp.db"))
    database.migrate()
    val code = AccessCode.of(env, dataDir)
    val store = ChargerStore(database)
    val client = importClient()
    val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    background.launch { refreshChargers(env, dataDir, store, client) }
    // A place from Google loses its position after 29 days, also when nobody opens it.
    background.launch { while (true) { SavedPlaces(database, System::currentTimeMillis).forgetGoogle(); delay(1.hours) } }
    val chargers = RoadChargers(store, background, plugs = freePlugs(env, client, background) { store.countries().keys }) { loadCountry(it, env, client, dataDir, store) }
    // After the chargers of a country, its tunnels and bridges.
    val files = FileStore(dataDir.resolve("files"), listOf(STRUCTURE_FILES, PLACE_FILES))
    background.launch { structureKeeper(env, client, files).keep { store.countries().keys } }
    amenityKeeper(env, client, files, dataDir)?.let { places -> background.launch { places.keep { store.countries().keys } } }
    // A road of Google is drawn a bit beside that of OpenStreetMap.
    val withinM = if (env.setting("YABRP_SOURCES") == null && env.setting("YABRP_GOOGLE_SERVER_KEY") != null || env.setting("YABRP_SOURCES") == "google") 20.0 else 8.0
    val structures = RoadStructures(files)
    val sources = externalSources(database, env, ferryLines = { here -> structures.ferriesNear(here).map { FerryLine(it.name, it.line, it.seconds.toDouble()) } })
        .run { ExternalSources(routes, KnownTunnels(elevation, structures, withinM), weather, places) }
    val port = listenPort(env)
    val server = embeddedServer(Netty, configure = { connectors(port, env, listenAddress(code)) }) { module(database, env, sources, chargers = chargers, code = code, sending = AccessCode.toSend(dataDir), amenities = Amenities(files), cameras = speedCameras(env, files)) }
    server.monitor.subscribe(ServerReady) { println(welcome(port, code)) }
    server.start(wait = true)
}

/** The code itself only when it is new, because logs are often kept elsewhere. A container does not know its address on the network. */
internal fun welcome(port: Int, code: AccessCode?) = """

    yabrp runs. Type this in the app, or open the address in a browser:

      Address      http://ADDRESS-OF-THIS-COMPUTER:$port
      Access code  ${if (code == null) "none, only this machine can connect" else if (code.isNew) code.current() else "as before. The command \"yabrp code\" shows it"}
""".trimIndent() + "\n"

/** The port for everybody, and with YABRP_METRICS_PORT the one for Prometheus. Never publish that one. */
fun ApplicationEngine.Configuration.connectors(number: Int, env: Map<String, String>, address: String = "127.0.0.1") {
    for (one in listOfNotNull(number, metricsPort(env))) {
        connector {
            host = address
            port = one
        }
    }
}

/** Without a code only this machine can connect. */
fun listenAddress(code: AccessCode?) = if (code == null) "127.0.0.1" else "0.0.0.0"

/** YABRP_PORT, or 8080. */
fun listenPort(env: Map<String, String>): Int = port(env, "YABRP_PORT") ?: 8080

private fun metricsPort(env: Map<String, String>) = port(env, "YABRP_METRICS_PORT")

private fun port(env: Map<String, String>, name: String): Int? {
    val port = env.setting(name) ?: return null
    return checkNotNull(port.toIntOrNull()?.takeIf { it in 1..65535 }) { "$name must be a number from 1 to 65535" }
}

fun Application.module(
    database: Database,
    env: Map<String, String> = System.getenv(),
    sources: ExternalSources = externalSources(database, env),
    // The free servers can make a plan wait a minute for its turn, and the first chargers of a country up to 110 seconds. The app waits 180.
    timeLimit: Duration = 170.seconds,
    clock: () -> Instant = Instant::now,
    chargers: ChargerSource = ChargerStore(database),
    code: AccessCode? = if (env.setting("YABRP_TOKEN") == null) null else AccessCode.of(env, Path.of("")),
    sending: AccessCode? = null,
    amenities: Amenities? = null,
    cameras: SpeedCameras? = null,
) {
    // With the defaults, so that a reader other than the app sees every field.
    install(ContentNegotiation) { json(Json { encodeDefaults = true }) }
    // A plan shrinks to a third. Never an answer with a secret: mixed with text of somebody else, its size gives the secret away (BREACH).
    install(Compression) {
        mode = CompressionConfig.Mode.CompressResponse
        gzip {
            minimumSize(MIN_GZIP_BYTES)
            condition { request.path().let { it != "/api/v1/status" && !it.endsWith("/links") } }
        }
    }
    // Answers with an ETag become "not modified" when the browser has them.
    install(ConditionalHeaders)
    installErrorReplies()
    // Nobody waits for a plan whose page is gone.
    install(HttpRequestLifecycle) { cancelCallOnClose = true }

    val sourcesName = env.setting("YABRP_SOURCES") ?: if (env.setting("YABRP_GOOGLE_SERVER_KEY") == null) "open" else "google"
    val metrics = Metrics()
    val behindProxy = env.setting("YABRP_BEHIND_PROXY") == "1"
    // Google's times and distances may never be on a disk (design 9.1).
    // Drives keep no Google content: the labels of the user, battery % and metres.
    val history = History(database, clock)
    val plans = Plans(sources, sourcesName, chargers, timeLimit, clock, if (sourcesName == "google") null else PlanStore(database), metrics, history, amenities, cameras)
    val cars = CarSettingsStore(database)
    val own = OwnCars(database)
    val telemetry = Telemetry(clock, history) { charge ->
        val car = withContext(Dispatchers.IO) { (plans.lastVehicle() ?: cars.newestVehicle())?.let(own::find) }
        if (car != null) learnCharge(charge, car, cars, clock().toEpochMilli())
    }
    routing {
        get("/healthz") { call.respond(Health("ok")) }
        apiRoutes(
            plans, cars, own, telemetry, history, sources.places, ChargerStore(database), chargers, sources.routes, sourcesName, env.setting("YABRP_GOOGLE_ANDROID_KEY"),
            code, behindProxy, metrics, timeLimit, if (sourcesName == "google") null else LinkStore(database), clock, SavedPlaces(database) { clock().toEpochMilli() }, amenities, speedCameras = cameras != null,
        )
        abrpRoutes(telemetry, { token -> code == null || code.matches(token) || sending?.matches(token) == true }, behindProxy, metrics)
        metricsPort(env)?.let { localPort(it) { get("/metrics") { call.respondText(metrics.text(ChargerStore(database))) } } }

        // Only the page itself. All it shows comes through the API, with the code.
        webPage()

        // I9: vehicle routes
    }
}

/**
 * The pages name each file with its hash, so that a browser keeps the files until they change and asks again only for the page, which
 * is small.
 */
private fun Route.webPage() {
    fun text(name: String) = checkNotNull(object {}.javaClass.getResource("/webpage/$name")) { "$name is missing" }.readBytes()
    val hashes = listOf("app.js", "shared.js", "style.css").associateWith { tag(text(it)).take(12) }
    for ((path, name) in listOf("/" to "index.html", "/index.html" to "index.html", "/shared.html" to "shared.html")) {
        val page = hashes.entries.fold(text(name).decodeToString()) { page, (file, hash) -> page.replace("\"$file\"", "\"$file?v=$hash\"") }
        val etag = "W/\"${tag(page.toByteArray())}\""
        get(path) {
            call.response.header(HttpHeaders.ETag, etag)
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.respondText(page, ContentType.Text.Html)
        }
    }
    staticResources("/", "webpage") {
        etag(ETagProvider.StrongSha256)
        modify { _, call -> call.response.header(HttpHeaders.CacheControl, if ("v" in call.request.queryParameters) "max-age=31536000, immutable" else "no-cache") }
    }
}

/** A short hash for an ETag or an address. */
internal fun tag(bytes: ByteArray): String =
    java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(bytes).copyOf(15))
