package yabrp.android.drive

import android.Manifest
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import yabrp.android.leadWithMaps
import yabrp.android.leavesMaps
import yabrp.android.mapsLink
import yabrp.android.shareText
import yabrp.android.stopsLeft
import yabrp.android.stopsText
import yabrp.shared.api.LiveSample
import yabrp.shared.api.StopVisit
import yabrp.shared.geo.LatLon
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.PlanTotals
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.StopKind

/** Sharing, and a drive in which Google Maps leads. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = DriveApp::class)
class ShareTest {
    private val app = RuntimeEnvironment.getApplication() as DriveApp
    private val driving = app.driving
    private val state get() = driving.live.state.value
    private val gps = shadowOf(app.getSystemService(LocationManager::class.java))

    @After
    fun end() {
        driving.end()
        wait(1.0)
        driving.dongle.show(sample = null)
    }

    private fun start() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
        app.model.setLocation(true)
        driving.begin(roadPlan(), activity = null)
        goTo(0.0)
        goTo(1.0)
    }

    private fun goTo(km: Double) {
        val here = at(km)
        for (from in listOf("fused", "gps")) gps.simulateLocation(Location(from).apply {
            latitude = here.lat; longitude = here.lon; accuracy = 5f; speed = 25f; time = System.currentTimeMillis(); elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        // The trip takes one position in 5 seconds.
        wait(5.0)
    }

    /** The car stands, at a charger or at a red light. */
    private fun stand(km: Double) {
        driving.live.add(at(km).let { LiveSample(System.currentTimeMillis() / 1000.0, lat = it.lat, lon = it.lon, speed = 0.0) })
        wait(1.0)
    }

    private fun stop(i: Int) = PlanStop(StopKind.STOP, "Stop $i", 60.0 + i, 10.0, 0.0, 0.0, 50.0)

    @Test
    fun `Google gets the stops in their order and what the plan avoids`() {
        val link = mapsLink(listOf(stop(1), stop(2), stop(3)), Preferences(avoidFerries = true, avoidTolls = true))
        assertEquals("https://www.google.com/maps/dir/?api=1&travelmode=driving&destination=63.000000%2C10.000000&waypoints=61.000000%2C10.000000%7C62.000000%2C10.000000&avoid=ferries%2Ctolls", link)
        assertEquals("https://www.google.com/maps/dir/?api=1&travelmode=driving&origin=60.000000%2C10.000000&destination=61.000000%2C10.000000", mapsLink(listOf(stop(1)), Preferences(), stop(0)))
    }

    @Test
    fun `more stops than Google takes - the first ones, and it says so`() {
        val link = mapsLink((1..12).map(::stop), Preferences())
        assertTrue(link, "destination=70.0" in link && "71.0" !in link)
        assertEquals(9, link.substringAfter("waypoints=").split("%7C").size)
        assertTrue("${link.length}", link.length < 2_048)
        assertEquals(listOf("First 10 of 12 stops", "10 stops", "1 stop", "First 4 of 5 stops"), listOf(stopsText(12, 10), stopsText(10, 10), stopsText(1, 10), stopsText(5, 4)))
    }

    @Test
    fun `Google Maps leads and the drive goes on without turns`() {
        start()
        assertEquals(listOf("Charger A", "End"), state.stopsLeft.map { it.name })
        app.leadWithMaps("button")
        wait(1.0)
        val sent = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, sent.action)
        assertTrue(sent.dataString!!, "origin=" !in sent.dataString!! && "dir_action=navigate" in sent.dataString!!)
        assertTrue(driving.yielded.value)
        assertNull(driving.turn.value)
        goTo(5.0)
        assertTrue(state.running)
        assertNull(driving.turn.value)
        assertEquals("the battery follows the car", 5_000.0, state.status!!.distanceM, 100.0)
        assertFalse(state.leavesMaps(driving.handed.value!!))
        driving.takeTurns()
        assertFalse(driving.yielded.value)
        assertNull(driving.handed.value)
    }

    /** He starts in a garage, where there is no GPS. */
    @Test
    fun `before the first position the whole plan goes to Google`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
        app.model.setLocation(true)
        driving.begin(roadPlan(), activity = null)
        assertNull(state.status)
        app.leadWithMaps("button")
        assertEquals(2, driving.handed.value!!.size)
        goTo(0.0)
        goTo(1.0)
        assertFalse("the first position is no change", state.leavesMaps(driving.handed.value!!))
    }

    @Test
    fun `yabrp says when Google leads to other stops than its own`() {
        start()
        val given = state.stopsLeft.map { LatLon(it.lat, it.lon) }
        assertFalse(state.leavesMaps(given))
        assertFalse("a passed stop is behind", state.leavesMaps(listOf(at(0.5)) + given))
        assertTrue("another charger", state.leavesMaps(listOf(at(70.0), given.last())))
        assertTrue("one stop more in yabrp", state.leavesMaps(given.drop(1)))
        assertTrue("a stop that is gone in yabrp", state.leavesMaps(given + at(190.0)))
        assertFalse("Google took only the first ones", state.leavesMaps(given.take(1)))
        app.leadWithMaps("button")
        driving.goOn(1)
        assertTrue("a skipped charger", state.leavesMaps(driving.handed.value!!))
    }

    @Test
    fun `a charger stays in what goes to Google until its charge is known`() {
        start()
        goTo(99.0)
        // A red light 400 m before the charger.
        stand(99.6)
        assertTrue("$state", state.atCharger)
        assertEquals(listOf("Charger A", "End"), state.stopsLeft.map { it.name })
        assertTrue("Charger A" in shareText(state, Preferences(), 1_798_000_000_000))
        app.leadWithMaps("button")
        assertEquals(2, driving.handed.value!!.size)
        stand(100.0)
        driving.dongle.show(LiveSample(System.currentTimeMillis() / 1000.0, 50.0, power = -38.0, isCharging = 1, isDcfc = 1, source = "obd"))
        wait(1.0)
        assertEquals("${state.status}", StopVisit.CHARGED, state.status!!.visits[1])
        assertEquals(listOf("End"), state.stopsLeft.map { it.name })
        assertFalse("Google is at the charger", state.leavesMaps(driving.handed.value!!))
    }

    @Test
    fun `another charger near the one that Google has makes the stops new`() {
        start()
        goTo(99.0)
        stand(99.6)
        // For example the one that the driver has just refused with Others.
        assertTrue(state.leavesMaps(listOf(at(100.2), at(180.0))))
    }

    @Test
    fun `the shared text of a drive has only what is left, and no position`() {
        start()
        val text = shareText(state, Preferences(), 1_798_000_000_000)
        assertEquals("On the way to End", text.lines().first())
        assertTrue(text, text.lines()[1].contains("Charger A") && "to 80%, 30 min" in text.lines()[1])
        assertTrue(text, "End" in text.lines()[2])
        assertFalse(text, "origin=" in text || "Start" in text || "127.0.0.1" in text)
        app.model.replace(roadPlan().run { copy(plan = plan.copy(totals = PlanTotals(180_000.0, 120.0, 30.0, 155.0))) })
        val plan = shareText(app.model.state.value)
        assertFalse(plan, "origin=" in plan || "Start" in plan || "127.0.0.1" in plan || "#trip=" in plan)
        assertEquals("To End: 2 h 35 min, 180 km", plan.lines().first())
        assertTrue(plan, "Charger A" in plan)
    }
}
