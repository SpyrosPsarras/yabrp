package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import yabrp.android.MainThread
import yabrp.android.TinyServer
import yabrp.android.YabrpClient
import yabrp.android.json
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.ReplanRequest
import yabrp.shared.api.StopVisit
import yabrp.shared.plan.Stop
import yabrp.shared.plan.StopKind
import kotlin.random.Random

private const val CHARGER_KM = 30
private const val END_KM = 90

/** Undo takes the stop out that the driver has just added. From then on everything is as if he had never added it. */
class UndoTest {
    private val main = MainThread()
    private var far = false

    /** It answers only the wish for a new place. Every other call fails, so both drives keep the plan that they have. */
    private val server = TinyServer { asked ->
        val request = if ("/replan" in asked.line) json.decodeFromString<ReplanRequest>(asked.body) else null
        if (request?.via?.label == "New place") 200 to json.encodeToString(if (far) farPlan(kmOf(request.lat), request.batteryPercent) else added(kmOf(request.lat), request.batteryPercent))
        else if ("/chargers" in asked.line) 200 to "[]"
        else 503 to """{"code":"SOURCE_UNAVAILABLE","message":"x"}"""
    }

    @After
    fun close() = server.close()

    /** The same road and the same charger, and the new place 20 km before the end. */
    private fun added(km: Double, percent: Double): PlanResponse {
        val made = roadPlan(chargerKm = (CHARGER_KM - km).toInt(), endKm = (END_KM - km).toInt(), start = percent, fromKm = km)
        val (start, charger, end) = made.plan.stops
        val there = at(END_KM - 20.0)
        val place = end.copy(kind = StopKind.STOP, name = "New place", lat = there.lat, lon = there.lon, distanceM = end.distanceM - 20_000, arrivalPercent = end.arrivalPercent!! + 9.4, departurePercent = end.arrivalPercent!! + 9.4)
        return made.copy(id = "added", plan = made.plan.copy(stops = listOf(start, charger, place, end.copy(distanceM = 20_000.0))))
    }

    private var utc = 1_000.0
    private fun drive() = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(server.url, "") }, { "e-golf" }, {}) { utc }
    private fun start() = roadPlan(chargerKm = CHARGER_KM, endKm = END_KM, start = 60.0)

    private fun LiveDrive.addPlace() {
        goTo(Stop(at(END_KM - 20.0).lat, at(END_KM - 20.0).lon, "New place"))
        main.until({ state.value.offer != null }) { state.value.copy(plan = null) }
        accept()
        assertNotNull(state.value.undo)
    }

    /** What the driver sees, and what a restart of the app would go on with. */
    private fun LiveDrive.seen() = state.value.run {
        listOf(
            "plan" to plan?.id, "status" to status, "notice" to notice, "passed" to passed, "typed" to typed, "filling" to filling, "position" to position, "heading" to headingDeg, "speed" to speedKmh,
            "toRoad" to toRoad, "reason" to reason, "liveLost" to liveLost, "arrived" to arrived, "unseenCharge" to unseenCharge, "instead" to unseenInstead, "leftBefore" to leftBefore, "urgency" to urgency?.level,
            "kept battery" to batterySample, "skipped" to skippedChargers,
        )
    }

    private fun random(seed: Int): String? {
        val random = Random(seed)
        utc = 1_000.0
        far = random.nextInt(4) == 0
        val drives = listOf(drive(), drive())
        val (never, undone) = drives
        drives.forEach { it.start(start()) }
        val steps = mutableListOf<String>()
        fun both(what: String, tell: (LiveDrive) -> Unit) { steps += "$utc $what"; drives.forEach(tell); main.idle() }

        // The car uses more or less than the plan says. The dongle can be silent for the whole drive, or for a part of it.
        val use = 0.469 * random.nextDouble(0.8, 1.6)
        var battery = 60.0 - random.nextInt(0, 12)
        var km = 0.0
        val dongle = random.nextInt(3) > 0
        val silent = random.nextDouble(0.0, 40.0).let { it..it + random.nextDouble(2.0, 20.0) }
        val acceptKm = random.nextInt(1, 29)
        var acceptedAt: Double? = null
        var undoneAt: Double? = null
        // The plan with the new place can see a charge at a charger that was skipped before. That ends the skip, and Undo does not bring it back.
        var chargedThere = false
        val undoAfterS = random.nextInt(10, 295)
        var charges = random.nextInt(3) > 0
        val tells = random.nextBoolean()
        while (km < 55) {
            val undo = acceptedAt?.let { utc - it >= undoAfterS } == true && undoneAt == null
            if (undo) {
                steps += "$utc undo"
                chargedThere = StopVisit.CHARGED in undone.state.value.status!!.visits.values
                undone.undo()
                main.idle()
                undoneAt = utc
                if (undone.state.value.plan?.id != "p1") return "seed $seed: no old plan\n${steps.joinToString("\n")}"
            }
            if (undoneAt != null) never.seen().zip(undone.seen()).firstOrNull { (a, b) -> a != b && !(chargedThere && a.first == "skipped") }?.let { (a, b) -> return "seed $seed at $km km, far $far\n  never added: $a\n  undone:      $b\n${steps.takeLast(25).joinToString("\n")}" }
            if (acceptedAt == null && km >= acceptKm) {
                if (never.state.value.notice != null) both("ignore") { it.ignore() }
                steps += "$utc accept"
                undone.addPlace()
                acceptedAt = utc
            }
            val stands = charges && km >= CHARGER_KM && km < CHARGER_KM + 0.3
            if (stands) {
                // Six minutes at the charger.
                battery = (battery + 2.5).coerceAtMost(95.0)
                if (battery > 70) charges = false
            } else {
                val metres = random.nextInt(200, 501)
                km += metres / 1000.0
                battery = (battery - use * metres / 1000).coerceAtLeast(1.0)
            }
            utc += 20
            val value = battery.takeIf { dongle && km !in silent && random.nextInt(5) > 0 }
            val sample = at(km).let { LiveSample(utc, value?.let { Math.round(it * 2) / 2.0 }, speed = if (stands) 0.0 else 90.0, lat = it.lat, lon = it.lon, isCharging = if (stands && tells && dongle) 1 else null) }
            both("$km km $sample") { it.add(sample) }
            if (random.nextInt(25) == 0) both("types ${battery.toInt()}") { it.type(battery.toInt()) }
            if (random.nextInt(60) == 0) both("says that it charges") { if (stands) it.charges() }
            // The same tap is about the same charger, whatever number it has in the plan.
            val asks = drives.all { one -> one.state.value.run { ahead.firstOrNull()?.let { plan!!.plan.stops[it.index].charger?.id } == "Charger A" } }
            if (asks && random.nextInt(30) == 0) both("skips") { it.goOn(it.state.value.ahead.first().index) }
            if (drives.all { it.state.value.unseenCharge != null } && random.nextInt(4) == 0) {
                if (random.nextBoolean()) both("did not charge") { it.notCharged() } else both("charged") { it.charged(70) }
            }
            drives.forEach { it.tick(utc) }
        }
        return null
    }

    @Test
    fun `after Undo everything is as in a drive without the stop, in random drives`() {
        val wrong = (1..SEEDS).mapNotNull(::random)
        assertEquals("${wrong.size} of $SEEDS differ\n${wrong.take(4).joinToString("\n\n")}", 0, wrong.size)
    }

    private fun LiveDrive.go(from: Double, to: Double, soc: Double? = null) {
        for (i in 1..((to - from) * 2).toInt()) {
            utc += 20
            at(from + i * 0.5).let { add(LiveSample(utc, soc, speed = 90.0, lat = it.lat, lon = it.lon)) }
            main.idle()
            tick(utc)
        }
    }

    @Test
    fun `a battery typed after Accept stays, also through a restart after Undo`() {
        val drive = drive()
        drive.start(start())
        drive.type(60)
        drive.go(0.0, 10.0)
        drive.addPlace()
        val typed = drive.state.value.status!!.batteryPercent.toInt() - 40
        drive.type(typed)
        drive.go(10.0, 14.5)
        val before = drive.state.value.status!!.batteryPercent
        drive.undo()
        assertEquals("p1", drive.state.value.plan!!.id)
        assertEquals(before, drive.state.value.status!!.batteryPercent, 1.0)
        assertNotNull("the trip does not work any more, and he hears it", drive.state.value.low)

        val state = drive.state.value
        val kept = KeptDrive("p1", 0, state.passed, state.status!!.visits, state.status!!.correction, drive.batterySample, passedChargers = drive.passedChargers, skippedChargers = drive.skippedChargers)
        val next = drive()
        next.start(state.plan!!, kept = json.decodeFromString<KeptDrive>(json.encodeToString(kept)))
        next.go(14.5, 15.0)
        assertEquals(before, next.state.value.status!!.batteryPercent, 1.5)
    }

    @Test
    fun `after a restart the drive goes on with the new plan, and there is no Undo`() {
        val drive = drive()
        drive.start(start())
        drive.go(0.0, 10.0, 55.0)
        drive.addPlace()
        val state = drive.state.value
        val next = drive()
        next.start(state.plan!!, kept = KeptDrive("added", 0, state.passed, state.status!!.visits, state.status!!.correction, drive.batterySample))
        next.go(10.0, 11.0, 55.0)
        assertNull(next.state.value.undo)
        next.undo()
        assertEquals("added", next.state.value.plan!!.id)
    }

    private companion object {
        const val SEEDS = 60
    }
}
