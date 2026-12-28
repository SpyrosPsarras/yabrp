package yabrp.server.planner

import kotlinx.coroutines.runBlocking
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.Stop
import yabrp.shared.plan.VehicleProfile
import java.time.Instant
import kotlin.math.abs
import kotlin.math.cos
import kotlin.time.toKotlinInstant

private const val KM_PER_DEGREE = 111.19492664455873

/** A place on a made-up straight road that runs north from 60°N 10°E. */
fun at(km: Double, eastKm: Double = 0.0): LatLon {
    val lat = 60 + km / KM_PER_DEGREE
    return LatLon(lat, 10 + eastKm / KM_PER_DEGREE / cos(Math.toRadians(lat)))
}

val LatLon.km get() = (lat - 60) * KM_PER_DEGREE
val LatLon.eastKm get() = (lon - 10) * KM_PER_DEGREE * cos(Math.toRadians(lat))

fun stop(km: Double, label: String = "", chargeHere: Boolean = false) =
    at(km).let { Stop(it.lat, it.lon, label, chargeHere = chargeHere) }

fun charger(name: String, km: Double, kw: Double, eastKm: Double = 0.0, plug: Plug = Plug.CCS2, network: String? = null) =
    Charger("test:$name", name, at(km, eastKm), network, listOf(Connector(plug, kw, 2)), "test", "Test data", null)

/** Straight roads at 110 km/h. [roadKm] gets the number of the call, 0 for the base route, and may bend the truth. */
class FakeRoutes(
    private val traffic: Double = 1.0,
    private val roadKm: (Int, LatLon, LatLon) -> Double = { _, a, b -> abs(b.km - a.km) },
) : RouteSource {
    val calls = mutableListOf<List<LatLon>>()
    val options = mutableListOf<RouteOptions>()

    override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
        val legs = waypoints.zipWithNext { a, b ->
            val distance = roadKm(calls.size, a, b) * 1000
            val seconds = distance / KMH_110
            RouteLeg(distance, seconds * traffic, seconds, listOf(RouteStep(distance, seconds, listOf(a, b))))
        }
        calls += waypoints
        this.options += options
        return Route(waypoints, legs)
    }
}

class FakeElevations(private val height: (LatLon) -> Double = { 0.0 }) : ElevationSource {
    val calls = mutableListOf<List<LatLon>>()

    override suspend fun elevations(points: List<LatLon>): List<Double> {
        calls += points
        return points.map(height)
    }
}

class FakeWeather(private val weather: Weather = Weather(20.0, 0.0, 0.0, 0.0)) : WeatherSource {
    val calls = mutableListOf<Pair<List<LatLon>, List<Instant>>>()

    override suspend fun weather(points: List<LatLon>, times: List<Instant>): List<Weather> {
        calls += points to times
        return points.map { weather }
    }
}

class FakeChargers(private vararg val chargers: Charger) : ChargerSource {
    override suspend fun near(line: List<LatLon>, distanceM: Double) = chargers.toList()
}

/** The limits behind the hand-worked numbers of the tests. They stay when the defaults change. */
val testLimits = Preferences(minArrivalDestinationPercent = 15.0, maxChargePercent = 80.0)

fun plan(
    vararg stops: Stop,
    start: Double = 90.0,
    chargers: ChargerSource = FakeChargers(),
    routes: RouteSource = FakeRoutes(),
    elevations: ElevationSource = FakeElevations(),
    weather: WeatherSource = FakeWeather(),
    preferences: Preferences = testLimits,
    vehicle: VehicleProfile = testCar,
    departure: Instant? = null,
): Plan = runBlocking {
    Planner(routes, elevations, weather, chargers)
        .plan(PlanRequest(stops.toList(), start, vehicle.id, departure?.toKotlinInstant(), preferences), vehicle)
}

val Plan.names get() = stops.map { it.name }
