package yabrp.server.google

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import org.slf4j.LoggerFactory
import yabrp.server.db.Database
import yabrp.server.devsources.FakeElevation
import yabrp.server.devsources.FakePlaces
import yabrp.server.devsources.FakeRoutes
import yabrp.server.devsources.FakeWeather
import yabrp.server.devsources.OsrmRoutes
import yabrp.server.devsources.PhotonSearch
import yabrp.server.devsources.TerrainTiles
import yabrp.server.planner.ElevationSource
import yabrp.server.planner.RouteSource
import yabrp.server.planner.WeatherSource
import yabrp.server.weather.OpenMeteoWeather
import java.nio.file.Path

class ExternalSources(
    val routes: RouteSource,
    val elevation: ElevationSource,
    val weather: WeatherSource,
    val places: PlaceSearch,
)

/**
 * Google with `YABRP_GOOGLE_SERVER_KEY`, unless `YABRP_SOURCES` names a set for testing:
 * `dev` uses free public servers without a key, `fake` a made-up world without a network.
 * Nothing falls back from one set to another. Without a key, each Google call fails with a message that names the setting.
 */
fun externalSources(
    database: Database,
    env: Map<String, String> = System.getenv(),
    engine: HttpClientEngine = Java.create(),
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
    return when (val name = env["YABRP_SOURCES"].orEmpty()) {
        "" -> {
            val key = env["YABRP_GOOGLE_SERVER_KEY"]?.trim()?.ifEmpty { null }
            if (key == null) log.warn("YABRP_GOOGLE_SERVER_KEY is not set. The server runs, but cannot plan or search")
            val google = GoogleApi(key, http, GoogleUsage(database))
            ExternalSources(GoogleRoutes(google), GoogleElevation(google), OpenMeteoWeather(http), GoogleGeocoding(google))
        }
        "dev" -> {
            log.warn("YABRP_SOURCES=dev is for testing only. Roads, heights and place search come from free public servers, not from Google")
            val data = env["YABRP_DATA_DIR"]?.let(Path::of)
            ExternalSources(OsrmRoutes(http, data?.resolve("dev-cache")), TerrainTiles(http, data?.resolve("terrain")), OpenMeteoWeather(http), PhotonSearch(http))
        }
        "fake" -> {
            log.warn("YABRP_SOURCES=fake is for testing only. Roads, hills, weather and places are made up")
            ExternalSources(FakeRoutes, FakeElevation, FakeWeather, FakePlaces)
        }
        else -> error("YABRP_SOURCES is \"$name\". Use dev or fake for testing, or leave it out for Google")
    }
}
