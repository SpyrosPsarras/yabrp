package yabrp.shared.live

import yabrp.shared.api.LiveSample
import yabrp.shared.api.StopVisit
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.Plan
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val CHARGER_KM = 20.0
private const val NAME = "charger"

/** A driver who passes his charger, with the new plans that yabrp makes meanwhile. Each plan has a tracker of its own, as in the app. */
class PassedChargersTest {
    /** From [km] on to a place [exits] km further than needed, back to the charger, and north again. */
    private fun back(km: Double, exits: Int): Pair<Plan, Double> {
        val past = km - CHARGER_KM
        val n = ceil(past).toInt() + 1 + 2 * exits
        val turn = km + (n - past) / 2
        val made = plan(chargerKm = n, endKm = n + 60, start = 60.0)
        val line = listOf(at(km), at(turn)) + (0..60).map { at(CHARGER_KM + it) }
        val stops = made.stops.mapIndexed { i, stop -> if (i == 0) stop.copy(lat = at(km).lat) else at(if (i == 1) CHARGER_KM else CHARGER_KM + 60).let { stop.copy(lat = it.lat, lon = it.lon) } }
        return made.copy(polyline = encodePolyline(line), stops = stops) to turn
    }

    /** What came out of one drive: how far past the charger each way back began, how often he heard of it, and the last tracker. */
    private class Outcome(val led: List<Double>, val told: Int, val tracker: TripTracker, val passed: PassedChargers)

    private fun drive(seed: Int, follows: Boolean): Outcome {
        val random = Random(seed)
        val everyS = random.nextInt(1, 11)
        val kmh = random.nextDouble(30.0, 125.0)
        val exits = random.nextInt(0, 6)
        val restartKm = random.nextDouble(20.5, 30.0)
        var passed = PassedChargers()
        var tracker = TripTracker(plan(chargerKm = CHARGER_KM.toInt(), endKm = 80, start = 60.0))
        val led = mutableListOf<Double>()
        var told = 0
        var utc = 1_000.0
        var tookAt = 0.0
        var km = 15.0
        var turn: Double? = null
        var north = true
        var restarted = false
        while (if (follows) north || km > CHARGER_KM + 0.05 else km < CHARGER_KM + 10) {
            utc += everyS
            val step = kmh / 3600 * everyS
            km += if (north) step else -step
            if (follows && north && turn != null && km >= turn) {
                km = turn
                north = false
            }
            val gps = random.nextDouble(-0.01, 0.01)
            at(km + gps).let { tracker.add(LiveSample(utc, null, lat = it.lat, lon = it.lon, speed = kmh)) }
            if (!restarted && km > restartKm) {
                restarted = true
                passed = PassedChargers(passed.all)
            }
            val status = tracker.status()
            if (!status.pastChargeStop) continue
            if (passed.tell(NAME)) told++
            if (utc < tookAt + 30) continue
            tookAt = utc
            if (!passed.leadsTo(NAME, status.chargeStopM!!, status.pastChargeStop)) {
                tracker.goOn()
                continue
            }
            val (new, turns) = back(km, exits)
            led += km - CHARGER_KM
            passed.leadsBack(NAME)
            turn = turns
            tracker = TripTracker(new)
        }
        return Outcome(led, told, tracker, passed)
    }

    @Test
    fun `who drives on against each plan is led back only near the charger, and hears it once`() {
        for (seed in 1..400) drive(seed, follows = false).run {
            assertEquals(1, told, "seed $seed")
            assertTrue(led.isNotEmpty(), "seed $seed: the first new road leads back")
            // The first one can come late, when the positions are far apart.
            assertTrue(led.drop(1).all { it <= 2.1 }, "seed $seed: $led")
            assertFalse(tracker.status().visits.values.any { it == StopVisit.CHARGED }, "seed $seed")
        }
    }

    @Test
    fun `who follows the way back over a far exit gets to the charger`() {
        for (seed in 1..400) drive(seed, follows = true).run {
            assertEquals(1, led.size, "seed $seed: $led")
            assertFalse(passed.isGone(NAME), "seed $seed")
            assertEquals(StopVisit.OPEN, tracker.status().visits[1], "seed $seed")
            assertTrue(abs(tracker.status().chargeStopM!!) < 500, "seed $seed: ${tracker.status().chargeStopM}")
        }
    }
}
