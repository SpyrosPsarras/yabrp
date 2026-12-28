package yabrp.server.google

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import java.nio.file.Path
import org.slf4j.LoggerFactory
import yabrp.server.chargers.setting
import yabrp.server.db.Database
import yabrp.server.devsources.FakeElevation
import yabrp.server.devsources.FakePlaces
import yabrp.server.devsources.FakeRoutes
import yabrp.server.devsources.FakeWeather
import yabrp.server.devsources.OsrmRoutes
import yabrp.server.devsources.PhotonSearch
import yabrp.server.devsources.TerrainTiles
import yabrp.server.planner.ElevationSource
import yabrp.server.planner.FerryLine
import yabrp.server.planner.RouteSource
import yabrp.server.planner.WeatherSource
import yabrp.server.weather.OpenMeteoWeather
import yabrp.shared.geo.LatLon

class ExternalSources(
    val routes: RouteSource,
    val elevation: ElevationSource,
    val weather: WeatherSource,
    val places: PlaceSearch,
)

/**
 * Google with `YABRP_GOOGLE_SERVER_KEY`. Without it, free services that a small private server may use, or your own road server and place
 * search in `YABRP_OSRM_URL` and `YABRP_PHOTON_URL`.
 * `YABRP_SOURCES` names a set for developers: `dev` is the free services also with a key, `fake` a made-up world without a network.
 * Nothing falls back from one set to another.
 */
fun externalSources(
    database: Database,
    env: Map<String, String> = System.getenv(),
    engine: HttpClientEngine = Java.create(),
    /** The car ferries near a place on the water. */
    ferryLines: suspend (LatLon) -> List<FerryLine> = { emptyList() },
): ExternalSources {
    val log = LoggerFactory.getLogger("yabrp.server.sources")
    val http = HttpClient(engine) {
        // The public servers ask for a user agent that names the application.
        install(UserAgent) { agent = "yabrp/0.1 (+https://github.com/SpyrosPsarras/yabrp)" }
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = 30_000
        }
    }
    val data = env.setting("YABRP_DATA_DIR")?.let(Path::of)
    fun free(cache: String) = ExternalSources(
        OsrmRoutes(http, data?.resolve(cache), env.setting("YABRP_OSRM_URL"), ferryLines), TerrainTiles(http, data?.resolve("terrain")),
        OpenMeteoWeather(http), PhotonSearch(http, env.setting("YABRP_PHOTON_URL")),
    )
    return when (val name = env["YABRP_SOURCES"].orEmpty()) {
        "" -> {
            val key = env.setting("YABRP_GOOGLE_SERVER_KEY") ?: return free("roads")
            val google = GoogleApi(key, http, GoogleUsage(database))
            ExternalSources(GoogleRoutes(google), GoogleElevation(google), OpenMeteoWeather(http), GoogleGeocoding(google))
        }
        "dev" -> {
            log.warn("YABRP_SOURCES=dev is for testing only. Without YABRP_TOKEN, only this machine can connect")
            free("dev-cache")
        }
        "fake" -> {
            log.warn("YABRP_SOURCES=fake is for testing only. Roads, hills, weather and places are made up")
            ExternalSources(FakeRoutes, FakeElevation, FakeWeather, FakePlaces)
        }
        else -> error("YABRP_SOURCES is \"$name\". Use dev or fake for testing, or leave it out")
    }
}
