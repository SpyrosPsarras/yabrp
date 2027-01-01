package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.MainThread
import yabrp.android.TinyServer
import yabrp.android.YabrpClient
import yabrp.shared.api.LiveSample
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.PlanResponse
import kotlin.random.Random

/**
 * Review A, V2: random drives go through v0.10.0 ([Old100Drive]) and through [LiveDrive] with the same samples and the same driver, who
 * ignores, charges on the way, says Charging, skips, types and goes over passes. Every low battery question of v0.10.0 comes in the new one
 * at the same moment, or the short Ignore of F13 holds it ([LiveDrive.holds]), and then the test counts it. None is missing or later else.
 */
class IgnoreGateTest {
    private val server = TinyServer { asked ->
        when {
            // No new plan: both follow the same plan all the way, and a question is the warning itself.
            "/replan" in asked.line -> 503 to """{"code":"SOURCE_UNAVAILABLE","message":"x"}"""
            "/telemetry" in asked.line -> 200 to """{"accepted":1,"dropped":0}"""
            "/chargers" in asked.line -> 200 to "[]"
            else -> 404 to """{"code":"NOT_FOUND","message":"x"}"""
        }
    }
    private val main = MainThread()

    /** Samples at which v0.10.0 asked about a low battery, so that the gate is not empty. */
    private var asked = 0

    @After
    fun close() = server.close()

    /** Flat, or a climb of [top] points from km [from] over 20 km and down again over 30 km. */
    private fun hill(km: Double, from: Double, top: Double) = when {
        top == 0.0 || km <= from -> 0.0
        km <= from + 20 -> (km - from) / 20 * top
        km <= from + 50 -> top - (km - from - 20) / 30 * top * 1.08
        else -> -top * 0.08
    }

    private fun plan(charger: Int, from: Double, top: Double): PlanResponse = roadPlan(chargerKm = charger, endKm = 200).run {
        if (top == 0.0) return@run this
        val profile = plan.profile!!
        val wh = List(profile.hillWh.size) { i -> ((hill((i + 1) / 2.0, from, top) - hill(i / 2.0, from, top)) * 320).toInt() }
        copy(plan = plan.copy(
            profile = profile.copy(hillWh = wh),
            battery = plan.battery.map { if (it.distanceM <= charger * 1000.0) it.copy(percent = it.percent - hill(it.distanceM / 1000, from, top)) else it },
            stops = plan.stops.mapIndexed { i, it -> if (i == 1) it.copy(arrivalPercent = it.arrivalPercent!! - hill(charger.toDouble(), from, top)) else it },
        ))
    }

    private class Both(val old: Old100Drive, val new: LiveDrive) {
        fun each(what: (Old100Drive) -> Unit, also: (LiveDrive) -> Unit) { what(old); also(new) }
    }

    /** One drive. Returns how often the short Ignore held a question of v0.10.0. */
    private fun drive(seed: Int): Int {
        val random = Random(seed)
        var utc = 1_000.0
        fun client() = YabrpClient(server.url, "")
        val both = Both(Old100Drive(CoroutineScope(SupervisorJob() + main), ::client, { "e-golf" }, {}) { utc }, LiveDrive(CoroutineScope(SupervisorJob() + main), ::client, { "e-golf" }, {}) { utc })
        val charger = random.nextInt(90, 160)
        val from = random.nextDouble(20.0, 80.0)
        val top = if (random.nextBoolean()) random.nextDouble(8.0, 25.0) else 0.0
        val plan = plan(charger, from, top)
        both.each({ it.start(plan) }, { it.start(plan) })
        // Percent for a km: as planned or up to 60 % more, and the pass costs a bit more or less than planned.
        val rate = 0.469 * random.nextDouble(1.0, 1.6)
        val back = random.nextDouble(0.7, 1.1)
        var soc = 90.0
        var km = 0.0
        var held = 0
        var skipped = false
        var lastHill = 0.0
        while (km < 199) {
            val old = both.old.state.value
            val asked = old.notice?.takeIf { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }
            // The driver answers what v0.10.0 shows, and the new one gets the same tap.
            if (asked != null && random.nextDouble() < 0.6) {
                when (random.nextInt(10)) {
                    in 0..6 -> both.each({ it.ignore() }, { it.ignore() })
                    7 -> both.each({ it.charges() }, { it.charges() })
                    else -> Unit
                }
                main.idle()
            }
            val charges = random.nextDouble() < 0.01 && soc < 70
            if (charges) {
                // A charge on the way that no plan has.
                val steps = random.nextInt(5, 60)
                repeat(steps) {
                    utc += 30
                    soc = minOf(95.0, soc + random.nextDouble(0.2, 0.8))
                    val here = at(km)
                    val sample = LiveSample(utc, soc, speed = 0.0, lat = here.lat, lon = here.lon, isCharging = 1)
                    both.each({ it.add(sample) }, { it.add(sample) })
                    main.idle()
                    compare(both, seed, km)?.let { held++ }
                }
            }
            if (!skipped && old.status?.chargeStop == 1 && (old.status.chargeStopM ?: Double.MAX_VALUE) < 3_000 && random.nextDouble() < 0.3) {
                skipped = true
                both.each({ it.goOn(1) }, { it.goOn(1) })
                main.idle()
            }
            km += 0.5
            utc += 20
            val h = hill(km, from, top) * back
            soc -= rate * 0.5 + (h - lastHill)
            lastHill = h
            // At the charger of the plan most drivers charge.
            val atCharger = !skipped && kotlin.math.abs(km - charger) < 0.3
            val typed = random.nextDouble() < 0.03
            val shown = soc + if (typed) random.nextDouble(-2.0, 2.0) else 0.0
            val here = at(km)
            val sample = LiveSample(utc, shown.takeIf { typed || random.nextDouble() < 0.7 }, speed = if (atCharger) 0.0 else 90.0, lat = here.lat, lon = here.lon, source = if (typed) "manual" else null)
            both.each({ it.add(sample) }, { it.add(sample) })
            main.idle()
            compare(both, seed, km)?.let { held++ }
            if (atCharger && random.nextDouble() < 0.8) {
                repeat(40) {
                    utc += 30
                    soc = minOf(80.0, soc + 1.5)
                    val stand = LiveSample(utc, soc, speed = 0.0, lat = here.lat, lon = here.lon, isCharging = 1)
                    both.each({ it.add(stand) }, { it.add(stand) })
                    main.idle()
                    compare(both, seed, km)?.let { held++ }
                }
                km += 0.5
            }
            if (soc < -5) break
        }
        return held
    }

    /** A low battery question of v0.10.0 that the new one does not show is one that the short Ignore holds. Non-null when it held one. */
    private fun compare(both: Both, seed: Int, km: Double): Unit? {
        val old = both.old.state.value.notice?.takeIf { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY } ?: return null
        asked++
        val new = both.new.state.value.notice
        if (new != null && (new.kind == NoticeKind.LOW_ARRIVAL || new.kind == NoticeKind.LOW_ON_THE_WAY)) return null
        assertTrue("seed $seed km $km: v0.10.0 asks $old, the new one shows $new and nothing holds it", both.new.holds)
        return Unit
    }

    @Test
    fun `every low battery question of v0_10_0 comes, or the short Ignore holds it`() {
        var held = 0
        var drives = 0
        // 100 drives take some minutes. More seeds: change this.
        for (seed in 1..100) {
            held += drive(seed)
            drives++
        }
        // The plan stays the same here, so a warning seldom comes back under another name: most drives ask exactly as v0.10.0.
        println("IgnoreGate: $drives drives, v0.10.0 asked at $asked samples, the short Ignore held $held of them")
        assertTrue("v0.10.0 asked at $asked samples", asked > 200)
    }
}
