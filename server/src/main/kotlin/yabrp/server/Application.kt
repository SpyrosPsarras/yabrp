package yabrp.server

import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.routing.get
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
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.google.ExternalSources
import yabrp.server.google.externalSources
import yabrp.server.planner.ChargerSource
import yabrp.server.plans.CarSettingsStore
import yabrp.server.plans.Plans
import yabrp.server.plans.Telemetry
import yabrp.shared.Health
import java.nio.file.Path
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import yabrp.server.chargers.main as importChargers
import yabrp.server.dataserver.main as dataServer

const val VERSION = "0.1"

fun main(args: Array<String>) {
    if (args.firstOrNull() == "data-server") return dataServer()
    if (args.firstOrNull() == "import-chargers") return importChargers(args.drop(1).toTypedArray())
    val env = System.getenv()
    val dataDir = Path.of(env["YABRP_DATA_DIR"] ?: "/data")
    val database = Database(dataDir.resolve("yabrp.db"))
    database.migrate()
    val store = ChargerStore(database)
    val client = importClient()
    val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    background.launch { refreshChargers(env, dataDir, store, client) }
    val chargers = RoadChargers(store, background) { loadCountry(it, env, client, dataDir, store) }
    embeddedServer(Netty, host = listenAddress(env), port = listenPort(env)) { module(database, env, chargers = chargers) }.start(wait = true)
}

/** Without a token only this machine can connect. */
fun listenAddress(env: Map<String, String>) = if (env.token() == null) "127.0.0.1" else "0.0.0.0"

/** YABRP_PORT, or 8080. */
fun listenPort(env: Map<String, String>): Int {
    val port = env.setting("YABRP_PORT") ?: return 8080
    return checkNotNull(port.toIntOrNull()?.takeIf { it in 1..65535 }) { "YABRP_PORT must be a number from 1 to 65535" }
}

private fun Map<String, String>.token() = setting("YABRP_TOKEN")

private fun Map<String, String>.setting(name: String) = this[name]?.trim()?.ifEmpty { null }

fun Application.module(
    database: Database,
    env: Map<String, String> = System.getenv(),
    sources: ExternalSources = externalSources(database, env),
    // The free test servers can make a plan wait a minute for its turn.
    timeLimit: Duration = 2.minutes,
    clock: () -> Instant = Instant::now,
    chargers: ChargerSource = ChargerStore(database),
) {
    // With the defaults, so that a reader other than the app sees every field.
    install(ContentNegotiation) { json(Json { encodeDefaults = true }) }
    installErrorReplies()
    // Nobody waits for a plan whose page is gone.
    install(HttpRequestLifecycle) { cancelCallOnClose = true }

    val named = env.setting("YABRP_SOURCES")
    val sourcesName = named ?: if (env.setting("YABRP_GOOGLE_SERVER_KEY") == null) "missing" else "google"
    val plans = Plans(sources, sourcesName, chargers, timeLimit, clock)
    val telemetry = Telemetry(clock)
    routing {
        get("/healthz") { call.respond(Health("ok")) }
        apiRoutes(plans, CarSettingsStore(database), telemetry, sources.places, ChargerStore(database), chargers, sources.routes, sourcesName, env.setting("YABRP_GOOGLE_ANDROID_KEY"), env.token(), timeLimit)

        if (named != null) staticResources("/", "testpage")

        // I4: charger routes

        // I8: account routes

        // I9: vehicle routes
    }
}
