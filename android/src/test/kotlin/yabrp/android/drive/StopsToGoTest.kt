package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.MainThread
import yabrp.android.TinyServer
import yabrp.android.YabrpClient
import yabrp.android.stopsToGo
import yabrp.shared.api.LiveSample
import yabrp.shared.api.StopVisit

/** The stops that the button sends to Google Maps. None of them may be behind the car, and on a drive there is always one. */
class StopsToGoTest {
    private val server = TinyServer { 503 to """{"code":"SOURCE_UNAVAILABLE","message":"x"}""" }
    private val main = MainThread()
    private var utc = 1_000.0
    private val drive = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(server.url, "") }, { "e-golf" }, {}) { utc }
    private val names get() = drive.state.value.stopsToGo.map { it.name }

    @After fun close() = server.close()

    private fun go(km: Double, soc: Double, kmh: Double = 90.0, east: Double = 0.0, charging: Int? = null) {
        utc += 20
        drive.add(at(km, east).let { LiveSample(utc, soc, speed = kmh, lat = it.lat, lon = it.lon, isCharging = charging) })
        main.idle()
    }

    private fun leavesTheRoad(km: Double, soc: Double) {
        for (i in 1..4) go(km, soc, east = i * 1.0)
        assertTrue("off the road", drive.state.value.status!!.offRoute)
    }

    @Test
    fun `off the road the stops that are left are still there`() {
        drive.start(roadPlan())
        for (i in 1..40) go(i * 0.5, 90 - 0.469 * i * 0.5)
        val before = names
        assertEquals(listOf("Charger A", "End"), before)
        leavesTheRoad(20.0, 80.0)
        assertEquals(before, names)
    }

    /** The app starts again, and there is no position yet. */
    private fun restarted(kept: KeptDrive) {
        drive.start(roadPlan(), kept = kept)
        assertEquals("before the first position", null, drive.state.value.status)
    }

    @Test
    fun `after a restart the charger that the car has left is not one of them`() {
        restarted(KeptDrive("p1", 0, passed = 1, visits = mapOf(1 to StopVisit.CHARGED)))
        assertEquals(listOf("End"), names)
    }

    @Test
    fun `nor one where it has charged and still stands`() {
        restarted(KeptDrive("p1", 0, visits = mapOf(1 to StopVisit.CHARGED)))
        assertEquals(listOf("End"), names)
    }

    @Test
    fun `after a restart before the charger it is still there`() {
        restarted(KeptDrive("p1", 0, visits = mapOf(1 to StopVisit.OPEN)))
        assertEquals(listOf("Charger A", "End"), names)
    }

    @Test
    fun `off the road after a charge the charger is not one of them`() {
        drive.start(roadPlan(chargerKm = 20, endKm = 100, start = 60.0))
        for (i in 1..40) go(i * 0.5, 60 - 0.469 * i * 0.5)
        for (i in 1..40) go(20.0, 50.0 + i, kmh = 0.0, charging = 1)
        for (i in 1..20) go(20 + i * 0.5, 90 - 0.469 * i * 0.5)
        assertEquals(listOf("End"), names)
        leavesTheRoad(30.0, 85.0)
        assertEquals(listOf("End"), names)
    }
}
