package yabrp.server.planner

import yabrp.shared.geo.distanceM
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.VehicleProfile
import java.time.Instant
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private const val WEATHER_POINTS = 20
private const val PIECE_M = 500.0

/** New weather also explains the road just driven, because the live correction learned from it. */
private const val EXPLAINED_M = 20_000.0

/** The checked road of a plan with its heights and speeds, kept in memory while the car drives it (design 8.5). */
class Drive internal constructor(
    internal val track: Track,
    internal val heights: Heights,
    private val vehicle: VehicleProfile,
    private val preferences: Preferences,
    /** With its turns, for a car that goes on while the server plans. */
    internal val route: Route? = null,
) {
    private val consumption = Consumption(vehicle)

    /** The newest weather along the road. Null when no source gave one. */
    @Volatile
    internal var forecast: List<Pair<LatLon, Weather>>? = null

    /** The point where each piece ends. A piece never crosses a stop. */
    private val ends = buildList {
        val stops = track.legEnds.toSet() + track.points.lastIndex
        var from = 0
        for (i in 1..track.points.lastIndex) {
            // The segments are at most 200 m.
            if (track.along[i] - track.along[from] >= PIECE_M - 1 || i in stops) {
                add(i)
                from = i
            }
        }
    }

    /** For a car on board: the port it gets to, and the seconds until then. */
    fun landing(distanceM: Double): Pair<LatLon, Double>? {
        val ferry = track.ferries.find { distanceM > track.along[it.from] + 200 && distanceM < track.along[it.to] - 50 } ?: return null
        val here = track.along.indexOfFirst { it >= distanceM }
        return track.points[ferry.to] to track.seconds[ferry.to] - track.seconds[here]
    }

    internal fun profile(weather: (LatLon) -> Weather): EnergyProfile {
        val energy = List(track.points.size - 1) { track.energy(it, consumption, heights, weather) }
        return EnergyProfile(
            batteryWh = vehicle.batteryWh,
            floorPercent = preferences.minArrivalChargerPercent,
            distanceM = pieces { track.along[it + 1] - track.along[it] },
            lineM = pieces { track.drawn[it + 1] - track.drawn[it] },
            seconds = pieces { track.moving[it + 1] - track.moving[it] },
            airWh = pieces { energy[it].airWh },
            rollWh = pieces { energy[it].rollWh },
            hillWh = pieces { energy[it].hillWh },
            heatWh = pieces { energy[it].heatWh },
            heightM = (listOf(0) + ends).map { heights.metres[it].roundToInt() },
        )
    }

    /** Rounds the sums from the start, not the pieces, so that rounding does not add up. */
    private fun pieces(segment: (Int) -> Double): List<Int> {
        var sum = 0.0
        var before = 0L
        var from = 0
        return ends.map { to ->
            for (i in from until to) sum += segment(i)
            from = to
            val now = sum.roundToLong()
            (now - before).toInt().also { before = now }
        }
    }

    /** The [old] profile with a new forecast for the road ahead of a car that is at [atM] now. */
    suspend fun refresh(source: WeatherSource, old: EnergyProfile, atM: Double, now: Instant): EnergyProfile {
        val here = track.along.indexOfFirst { it >= atM }.let { if (it == -1) track.points.lastIndex else it }
        val ahead = source.along(track, here, now)
        forecast = ahead
        val new = profile(ahead::near)
        val keep = ends.count { track.along[it] < atM - EXPLAINED_M }
        fun merge(list: (EnergyProfile) -> List<Int>) = list(old).take(keep) + list(new).drop(keep)
        return new.copy(airWh = merge { it.airWh }, rollWh = merge { it.rollWh }, hillWh = merge { it.hillWh }, heatWh = merge { it.heatWh })
    }
}

internal fun Track.weatherSamples(from: Int): List<Int> {
    val length = points.lastIndex - from
    return List(WEATHER_POINTS) { from + (it * length / (WEATHER_POINTS - 1.0)).roundToInt() }.distinct()
}

/** Asks for the weather at up to 20 places from the point [from] to the end, for the time the car passes them. */
internal suspend fun WeatherSource.along(track: Track, from: Int, start: Instant, chargingS: (Int) -> Double = { 0.0 }): List<Pair<LatLon, Weather>> {
    val samples = track.weatherSamples(from)
    val points = samples.map { track.points[it] }
    return points.zip(weather(points, samples.map { start.plusMillis(((track.seconds[it] - track.seconds[from] + chargingS(it)) * 1000).toLong()) }))
}

// shortcut: the nearest forecast in space, so a road driven twice gets one hour's weather. Upgrade for long return trips.
internal fun List<Pair<LatLon, Weather>>.near(point: LatLon) = minBy { distanceM(it.first, point) }.second
