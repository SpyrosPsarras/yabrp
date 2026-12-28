package yabrp.server

import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ServerReady
import io.ktor.server.application.install
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.localPort
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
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
import yabrp.server.google.ExternalSources
import yabrp.server.google.externalSources
import yabrp.server.planner.ChargerSource
import yabrp.server.plans.CarSettingsStore
import yabrp.server.plans.PlanStore
import yabrp.server.plans.Plans
import yabrp.server.plans.Telemetry
import yabrp.server.osm.SharedFiles
import yabrp.server.osm.sharedServer
import yabrp.server.places.Places
import yabrp.server.structures.RoadStructures
import yabrp.server.structures.structureSource
import yabrp.shared.Health
import java.nio.file.Path
import java.time.Instant
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import yabrp.server.chargers.main as importChargers
import yabrp.server.dataserver.main as dataServer
import yabrp.server.places.main as importPlaces

const val VERSION = "0.1"

private const val COMMANDS = """Without a command, yabrp starts the server. The commands:
  code                    shows the access code
  new-code                makes a new access code. The old one stops at once
  backup                  writes a copy of the database to backup.db in the data folder
  import-chargers NO SE   loads the chargers of these countries now
  import-places NO        loads toilets, food, hotels and speed cameras of these countries from OpenStreetMap. Norway is a download of 1.4 GB
  data-server             starts the shared charger data server"""

fun main(args: Array<String>) {
    val env = System.getenv()
    val dataDir = Path.of(env.setting("YABRP_DATA_DIR") ?: "/data")
    try {
        when (args.firstOrNull()) {
            null -> serve(env, dataDir)
            "code" -> println(checkNotNull(AccessCode.of(env, dataDir)) { "This server has no code, because YABRP_SOURCES is set" }.current())
            "new-code" -> println(checkNotNull(AccessCode.of(env, dataDir)) { "This server has no code, because YABRP_SOURCES is set" }.replace())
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
    val chargers = RoadChargers(store, background) { loadCountry(it, env, client, dataDir, store) }
    // After the chargers of a country, its tunnels and bridges.
    val structures = RoadStructures(dataDir.resolve("structures"), structureSource(env, client))
    background.launch { structures.keepFresh { store.countries().keys } }
    // Only from a data server, where the file of a country is small. Else the user has to ask for them with import-places.
    val shared = sharedServer(env)
    val places = Places(dataDir.resolve("places")) { SharedFiles(client, checkNotNull(shared), "places").file(it, bytes(it)) }
    background.launch { places.keepFresh { if (shared == null) emptySet() else store.countries().keys } }
    val port = listenPort(env)
    val server = embeddedServer(Netty, configure = { connectors(port, env, listenAddress(code)) }) { module(database, env, chargers = chargers, code = code) }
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
) {
    // With the defaults, so that a reader other than the app sees every field.
    install(ContentNegotiation) { json(Json { encodeDefaults = true }) }
    installErrorReplies()
    // Nobody waits for a plan whose page is gone.
    install(HttpRequestLifecycle) { cancelCallOnClose = true }

    val sourcesName = env.setting("YABRP_SOURCES") ?: if (env.setting("YABRP_GOOGLE_SERVER_KEY") == null) "open" else "google"
    val metrics = Metrics()
    // Google's times and distances may never be on a disk (design 9.1).
    val plans = Plans(sources, sourcesName, chargers, timeLimit, clock, if (sourcesName == "google") null else PlanStore(database), metrics)
    val telemetry = Telemetry(clock)
    routing {
        get("/healthz") { call.respond(Health("ok")) }
        apiRoutes(
            plans, CarSettingsStore(database), telemetry, sources.places, ChargerStore(database), chargers, sources.routes, sourcesName, env.setting("YABRP_GOOGLE_ANDROID_KEY"),
            code, env.setting("YABRP_BEHIND_PROXY") == "1", metrics, timeLimit,
        )
        metricsPort(env)?.let { localPort(it) { get("/metrics") { call.respondText(metrics.text(ChargerStore(database))) } } }

        // Only the page itself. All it shows comes through the API, with the code.
        staticResources("/", "webpage")

        // I9: vehicle routes
    }
}
