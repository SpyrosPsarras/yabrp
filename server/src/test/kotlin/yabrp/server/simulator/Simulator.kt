package yabrp.server.simulator

import kotlinx.coroutines.runBlocking
import yabrp.server.google.ExternalSources
import yabrp.server.google.Place
import yabrp.server.google.PlaceSearch
import yabrp.server.planner.ChargerSource
import yabrp.server.planner.ElevationSource
import yabrp.server.planner.LatLon
import yabrp.server.planner.RouteSource
import yabrp.server.planner.Weather
import yabrp.server.planner.WeatherSource
import yabrp.server.planner.eGolf
import yabrp.server.plans.Plans
import yabrp.shared.api.LiveReply
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.ReplanRequest
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.ChargeStops
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.Stop
import java.time.Instant
import kotlin.math.floor
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toKotlinInstant

private val START = Instant.parse("2026-12-26T09:00:00Z")

/** The roads, hills and chargers a simulated drive uses. The planner has to guess the [tunnels] and bridges, and the car knows them. */
class World(val routes: RouteSource, val elevation: ElevationSource, val chargers: ChargerSource, private val tunnels: List<LatLon> = emptyList()) {
    private fun cell(lat: Double, lon: Double) = floor(lat * 2000).toInt() to floor(lon * 1000).toInt()
    private val near = tunnels.groupBy { cell(it.lat, it.lon) }
    private val known = mutableMapOf<List<LatLon>, List<Double>>()

    private fun inTunnel(place: LatLon) = (-1..1).any { y ->
        (-1..1).any { x -> cell(place.lat, place.lon).let { near[it.first + y to it.second + x] }.orEmpty().any { distanceM(it, place) < 15 } }
    }

    /** The real heights of places every 100 m along a road: the ground, and a straight line through a tunnel and over a bridge. */
    fun heights(road: List<LatLon>): List<Double> = known.getOrPut(road) {
        val ground = runBlocking { elevation.elevations(road) }
        val open = road.indices.filter { it == 0 || it == road.lastIndex || !inTunnel(road[it]) }
        // The line of the road and the map differ by some metres, so a short hole in a tunnel is still the tunnel.
        val outside = open.filterIndexed { k, i -> k < 3 || k > open.lastIndex - 3 || open[k + 3] - open[k - 3] < 12 || i - open[k - 3] == 3 || open[k + 3] - i == 3 }
        ground.indices.map { i ->
            val next = outside.binarySearch(i).let { if (it >= 0) return@map ground[i] else -it - 1 }
            val (a, b) = outside[next - 1] to outside[next]
            ground[a] + (ground[b] - ground[a]) * (i - a) / (b - a)
        }
    }
}

class Trip(val from: Stop, val to: Stop, val startPercent: Double, val minimum: Double = 30.0)

/** One simulated drive. The table is about the leg to the stop [leg], 1 is the first after the start. */
data class Drive(
    val name: String,
    val habits: Habits = Habits(),
    val forecast: Weather = Weather(5.0, 0.0, 0.0, 0.0),
    val real: Weather = forecast,
    /** The next forecast is right. */
    val forecastLearns: Boolean = false,
    val leg: Int = 1,
    /** Share of the leg where the phone loses the car, and for how long. */
    val gapAt: Double? = null,
    val gapMinutes: Double = 40.0,
    /** Points more than planned at the charger before the leg. */
    val extraCharge: Double = 0.0,
    /** The driver charges for as long as the plan says, not to its battery %. */
    val chargeByTime: Boolean = false,
    /** Share of the first leg where the driver takes another road, and then taps replan. */
    val leaveAt: Double? = null,
    val batteryStep: Double = 1.0,
    /** How late the car shows its battery. */
    val lateS: Int = 30,
)

/** Arrival % at the end of the leg, as three methods see it on the way. */
class Guess(val share: Double, val corrected: Double, val plain: Double, val naive: Double, val factor: Double)

/** A warning about a low arrival: how far before the stop it came, and how long it stayed on. */
class Warning(val kmBefore: Double, var kmOn: Double)

/** [lowest] is the real battery at its lowest on the leg, [lowestKm] before the stop. */
class Outcome(
    val legKm: Double, val warnings: List<Warning>, val planned: Double, val guesses: List<Guess>, val real: Double, val notices: List<String>, val factors: List<Double>,
    val lowest: Double, val lowestKm: Double,
) {
    fun error(share: Double, guess: (Guess) -> Double) = kotlin.math.abs(guess(guesses.first { it.share == share }) - real)
}

/** Drives a plan through the same code as the server's API, in fast time. */
class Simulator(private val world: World, private val trip: Trip, private val shares: List<Double> = listOf(0.25, 0.5, 0.75, 0.95)) {
    private fun request(now: Instant) = PlanRequest(
        listOf(trip.from, trip.to), trip.startPercent, "vw-e-golf-2019", now.toKotlinInstant(),
        // High minimums, so that a thirsty car still arrives and the real arrival is a number.
        Preferences(minArrivalChargerPercent = trip.minimum, minArrivalDestinationPercent = trip.minimum, maxChargePercent = 95.0, chargeStops = ChargeStops.FEWEST),
    )

    private fun plans(forecast: () -> Weather, clock: () -> Instant): Plans {
        val weather = object : WeatherSource {
            override suspend fun weather(points: List<LatLon>, times: List<Instant>) = points.map { forecast() }
        }
        val nowhere = object : PlaceSearch {
            override suspend fun search(text: String) = emptyList<Place>()
        }
        return Plans(ExternalSources(world.routes, world.elevation, weather, nowhere), "simulator", world.chargers, 5.minutes, clock)
    }

    /** How many stops the plan has, with the start and the destination. */
    suspend fun stops(): Int = plans({ Drive("").forecast }, { START }).create(request(START), eGolf()).plan.takeIf { it.status == PlanStatus.OK }?.stops?.size ?: 0

    suspend fun run(drive: Drive, seed: Int): Outcome {
        val random = Random(seed)
        var forecast = drive.forecast
        val car = SimulatedCar(drive.habits, drive.real, random, trip.startPercent)
        car.utc = START.epochSecond.toDouble()
        fun clock() = Instant.ofEpochMilli((car.utc * 1000).toLong())
        val plans = plans({ forecast }, ::clock)
        var made: PlanResponse = plans.create(request(clock()), eGolf())
        check(made.plan.status == PlanStatus.OK) { "${made.plan.status} ${made.plan.reason}" }
        if (drive.forecastLearns) forecast = drive.real
        var road = SimulatedRoad(made.plan, world::heights)
        val sensors = SimulatedSensors(random, drive.batteryStep, lateS = drive.lateS)
        val waiting = mutableListOf<LiveSample>()
        val notices = mutableListOf<String>()
        val factors = mutableListOf<Double>()
        val warnings = mutableListOf<Warning>()
        var warned = false
        var legStop = 1
        var last: LiveReply? = null
        var at = 0.0
        var warnedAt = 0.0
        var silent = false
        var legStart = car.percent
        var gapStart: Double? = null

        suspend fun send() {
            if (silent) return waiting.clear()
            val reply = plans.live(made.id, LiveRequest(waiting.toList()))!!
            waiting.clear()
            last = reply
            factors += reply.status!!.correction.driving
            for (notice in reply.status!!.notices) {
                val name = notice.kind.name.lowercase() + if (notice.canSkip) " (can skip)" else ""
                if (notices.lastOrNull() != name) notices += name
            }
            // Just before a stop the warning can already be about the next leg.
            val low = reply.status!!.notices.any { (it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY) && it.stopIndex == legStop }
            if (low && !warned) {
                val stop = reply.status!!.notices.first { it.kind != NoticeKind.SURPLUS && it.stopIndex != null }.stopIndex
                warnings += Warning(reply.status!!.stops.first { it.index == stop }.distanceM / 1000, 0.0)
                warnedAt = at
            }
            if (low) warnings.last().kmOn = (at - warnedAt) / 1000
            warned = low
            if (reply.ended.isNotEmpty() && reply.status!!.notices.isEmpty()) notices += "ended"
        }

        suspend fun tick(place: LatLon, charging: Boolean = false) {
            if (car.utc.toLong() % 5 == 0L) sensors.sample(car, place, charging)?.let { waiting += it }
            if (car.utc.toLong() % 30 == 0L) send()
        }

        fun guess(share: Double, stop: Int): Guess {
            val status = last!!.status!!
            // What the model says without any correction, also after a replan.
            val restPlanned = road.modelPercent(status.distanceM, road.stopsM[stop])
            val usedPlanned = road.modelPercent(road.stopsM[stop - 1], status.distanceM)
            val start = legStart
            val corrected = status.stops.first { it.index == stop }.let { it.arrivalPercent - it.missingPercent }
            val ratio = if (usedPlanned > 0.5) (start - status.batteryPercent) / usedPlanned else 1.0
            return Guess(share, corrected, status.batteryPercent - restPlanned, status.batteryPercent - ratio * restPlanned, status.correction.driving)
        }

        suspend fun leg(stop: Int, record: Boolean, leaveAt: Double? = null): Outcome? {
            val from = road.stopsM[stop - 1]
            val to = road.stopsM[stop]
            val shares = ArrayDeque(if (record) this.shares else emptyList())
            val guesses = mutableListOf<Guess>()
            legStart = car.percent
            if (record) warnings.clear()
            if (record) warned = false
            legStop = stop
            var lowest = car.percent
            var lowestAt = at
            while (at < to) {
                val share = (at - from) / (to - from)
                if (leaveAt != null && share >= leaveAt) return null
                if (record && drive.gapAt != null && share >= drive.gapAt) {
                    val start = gapStart ?: car.utc.also { gapStart = it }
                    // On a short leg it ends earlier, or there is nothing to see after it.
                    silent = car.utc < start + drive.gapMinutes * 60 && share < 0.7
                }
                at += car.drive(drive.habits.drives?.invoke((at - from) / 1000, road.kmh(at)) ?: road.kmh(at), road.slope(at), road.heading(at))
                if (car.percent < lowest) {
                    lowest = car.percent
                    lowestAt = at.coerceAtMost(to)
                }
                tick(road.place(at.coerceAtMost(to)))
                if (shares.isNotEmpty() && share >= shares.first()) {
                    send()
                    guesses += guess(shares.removeFirst(), stop)
                }
            }
            at = to
            return Outcome((to - from) / 1000, warnings.toList(), made.plan.stops[stop].arrivalPercent!!, guesses, car.percent, notices, factors, lowest, (to - lowestAt) / 1000)
        }

        send()
        if (drive.leaveAt != null) {
            leg(1, record = false, leaveAt = drive.leaveAt)
            // A side road, 3 km away from the planned one.
            val turn = road.place(at)
            var side = 0.0
            fun away() = LatLon(turn.lat + side / 111_195 * 0.5, turn.lon - side / 111_195 * 1.7)
            while (side < 3000) {
                side += car.drive(60.0, 0.0, 300.0)
                tick(away())
            }
            check(last!!.status!!.replan) { "Nobody asked for a replan" }
            made = plans.replan(made.id, ReplanRequest(away().lat, away().lon, last!!.status!!.batteryPercent, last!!.status!!.correction, last!!.profileVersion))!!
            check(made.plan.status == PlanStatus.OK) { "${made.plan.status} ${made.plan.reason}" }
            road = SimulatedRoad(made.plan, world::heights)
            at = 0.0
            waiting.clear()
            last = null
            notices += "replanned with factor %.2f".format(made.plan.correction.driving)
            send()
            return leg(1, record = true)!!
        }
        for (stop in 1 until drive.leg) {
            leg(stop, record = false)
            val target = made.plan.stops[stop].departurePercent!! + if (stop == drive.leg - 1) drive.extraCharge else 0.0
            val until = car.utc + made.plan.stops[stop].chargeMinutes * 60
            while (if (drive.chargeByTime) car.utc < until && car.percent < 98 else car.percent < target.coerceAtMost(98.0)) {
                car.stand(1, chargeKw = 38.0)
                tick(road.place(at), charging = true)
            }
        }
        return leg(drive.leg, record = true)!!
    }
}

fun Outcome.row(name: String): String {
    val values = guesses.joinToString(" | ") { "%.0f (%.0f, %.0f)".format(it.corrected, it.plain, it.naive) }
    val end = "%.1f | %.2f".format(real, guesses.last().factor)
    return "| $name | " + "%.0f".format(planned) + " | $values | $end | ${notices.joinToString().ifEmpty { "none" }} |"
}
