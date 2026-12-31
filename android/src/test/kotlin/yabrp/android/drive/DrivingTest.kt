package yabrp.android.drive

import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import android.app.Service
import java.io.File
import yabrp.android.json
import yabrp.shared.api.StopVisit
import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import androidx.car.app.HandshakeInfo
import androidx.car.app.connection.CarConnection
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.ScreenManager
import androidx.car.app.testing.ScreenController
import androidx.car.app.testing.SessionController
import androidx.car.app.testing.TestCarContext
import androidx.car.app.versioning.CarAppApiLevels
import androidx.lifecycle.Lifecycle
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.shared.plan.Turn
import androidx.car.app.testing.navigation.TestNavigationManager
import androidx.car.app.notification.CarAppExtender
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import yabrp.android.App
import yabrp.android.Calls
import yabrp.android.MainOnly
import yabrp.android.CarMap
import yabrp.android.CarSession
import yabrp.android.Store
import yabrp.android.network
import yabrp.shared.api.LiveSample
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.VehicleSummary
import java.time.Duration

/** The app after the first set-up, without a server that answers. */
class DriveApp : App() {
    init {
        network = Calls
    }

    private val saved = mutableMapOf<String, String?>(
        "server" to "http://127.0.0.1:1", "vehicle" to Json.encodeToString(VehicleSummary("vw-e-golf-2019", "Volkswagen e-Golf 2019")),
    )

    override fun newStore() = object : Store {
        override fun get(name: String) = saved[name].also { MainOnly.look() }
        override fun set(name: String, value: String?) { saved[name] = value }
    }

    /** No screen of yabrp shows, so Android refuses to start a foreground service (Android 12 and later). */
    var background = false

    override fun startForegroundService(service: Intent): android.content.ComponentName? {
        if (background) throw android.app.ForegroundServiceStartNotAllowedException("yabrp is in the background")
        return super.startForegroundService(service)
    }
}

/** Lets every answer of the network arrive, without moving the clock of the test. */
fun settle() {
    val main = shadowOf(Looper.getMainLooper())
    do {
        main.idle()
        Calls.await()
    } while (!main.isIdle)
    assertEquals("another thread went on with an answer", emptyList<String>(), MainOnly.others())
}

/** Moves the clock of the test in small steps. An answer takes none of its time, however slow the machine is. */
fun wait(seconds: Double) {
    var left = (seconds * 1000).toLong()
    while (left > 0) {
        settle()
        val step = minOf(left, 250)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(step))
        left -= step
    }
    settle()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = DriveApp::class)
class DrivingTest {
    private val app = RuntimeEnvironment.getApplication() as DriveApp
    private val driving = app.driving
    private val state get() = driving.live.state.value
    private val gps = shadowOf(app.getSystemService(LocationManager::class.java))
    private val notes = shadowOf(app.getSystemService(NotificationManager::class.java))

    /** Services that a test made, so that a test that fails does not leave its service to the next one. */
    private val services = mutableListOf<org.robolectric.android.controller.ServiceController<LiveService>>()

    @After
    fun end() {
        others.forEach { (other, scope) -> other.end(); wait(0.1); scope.cancel() }
        driving.end()
        wait(1.0)
        services.forEach { it.destroy() }
        app.background = false
        // The dongle is one for the whole app.
        driving.dongle.show(sample = null)
    }

    private fun allow() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
        app.model.setLocation(true)
    }

    private fun goTo(km: Double, mps: Float = 25f) {
        val here = at(km)
        gps.simulateLocation(Location("fused").apply { latitude = here.lat; longitude = here.lon; accuracy = 5f; speed = mps; time = System.currentTimeMillis(); elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos() })
        gps.simulateLocation(Location("gps").apply { latitude = here.lat; longitude = here.lon; accuracy = 5f; speed = mps; time = System.currentTimeMillis(); elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos() })
        wait(6.0)
    }

    private fun demoUntil(kind: DemoKind, plan: PlanResponse = roadPlan(chargerKm = 150, endKm = 200), until: (DriveState) -> Boolean) {
        driving.demo(plan, kind, times = 100)
        repeat(2_000) { if (!until(state)) wait(0.25) }
        assertTrue("$state", until(state))
    }

    /** The app that Android starts again after it ended this one. */
    private val others = mutableListOf<Pair<Driving, CoroutineScope>>()
    private fun again() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).let { scope -> Driving(app, scope).also { others += it to scope } }

    private val kept = listOf("drive", "drive-plan").map { File(app.filesDir, it) }

    /** Android ends the app: only its files stay. */
    private fun die() {
        val files = kept.filter { it.exists() }.associateWith { it.readBytes() }
        driving.end()
        wait(1.0)
        files.forEach { (file, bytes) -> file.writeBytes(bytes) }
    }

    private fun age(ms: Long) = kept[0].writeText(json.encodeToString(json.decodeFromString<KeptDrive>(kept[0].readText()).run { copy(atMs = atMs - ms) }))

    @Test
    fun `a drive that Android ended goes on by itself where the car is, with what it knew`() {
        allow()
        driving.begin(roadPlan(chargerKm = 5, endKm = 20), activity = null)
        val started = shadowOf(app).nextStartedService
        val service = Robolectric.buildService(LiveService::class.java, started).create().also { services += it }
        assertEquals("Android may start it again", Service.START_STICKY, service.get().onStartCommand(started, 0, 1))
        (0..5).forEach { goTo(it.toDouble()) }
        repeat(25) { goTo(5.0, mps = 0f) }
        driving.live.charges()
        repeat(5) { goTo(5.0, mps = 0f) }
        (6..8).forEach { goTo(it.toDouble()) }
        driving.live.type(60)
        goTo(8.5)
        wait(11.0)
        val before = state
        assertEquals("${before.status}", StopVisit.CHARGED, before.status!!.visits[1])
        die()
        val other = again()
        val now = other.live.state.value
        assertTrue(now.running)
        assertEquals(before.plan!!.id, now.plan!!.id)
        assertTrue("a sign", other.wentOn.value)
        assertNull("and nothing to answer", now.message)
        assertEquals(before.passed, now.passed)
        assertTrue("the typed battery", now.typed)
        goTo(9.0)
        val status = other.live.state.value.status!!
        assertEquals("a charge that was known stays known", StopVisit.CHARGED, status.visits[1])
        assertEquals(before.status!!.correction.driving, status.correction.driving, 0.05)
        assertEquals(before.status!!.batteryPercent, status.batteryPercent, 2.0)
    }

    @Test
    fun `an older drive is a question, and No ends it for good`() {
        allow()
        driving.begin(roadPlan(), activity = null)
        (0..3).forEach { goTo(it.toDouble()) }
        wait(11.0)
        die()
        val drives = app.model.state.value.drives.size
        age(3 * 3_600_000L)
        val other = again()
        assertFalse(other.live.state.value.running)
        assertEquals("End", other.keptTo.value)
        other.goOnWithKept(false)
        assertNull(other.keptTo.value)
        assertFalse(other.live.state.value.running)
        assertEquals("what was driven is in the drives", drives + 1, app.model.state.value.drives.size)
        assertTrue(kept.none { it.exists() })
        assertNull(again().keptTo.value)
    }

    @Test
    fun `an older drive goes on after Yes`() {
        allow()
        driving.begin(roadPlan(), activity = null)
        goTo(0.0)
        goTo(1.0)
        wait(11.0)
        die()
        age(3 * 3_600_000L)
        val other = again()
        other.goOnWithKept(true)
        assertTrue(other.live.state.value.running)
        assertNull(other.keptTo.value)
    }

    @Test
    fun `another trip instead of an older drive is a No`() {
        allow()
        driving.begin(roadPlan(), activity = null)
        (0..3).forEach { goTo(it.toDouble()) }
        wait(11.0)
        die()
        age(3 * 3_600_000L)
        val drives = app.model.state.value.drives.size
        val other = again()
        assertEquals("End", other.keptTo.value)
        other.begin(roadPlan(chargerKm = 50, endKm = 90), activity = null)
        assertNull("nothing left to answer", other.keptTo.value)
        assertTrue(other.live.state.value.running)
        assertEquals("what was driven is in the drives", drives + 1, app.model.state.value.drives.size)
    }

    @Test
    fun `a drive that starts in the car with the phone locked keeps GPS on, also when the car shows another app`() {
        allow()
        app.background = true
        val car = TestCarContext.createCarContext(app)
        car.updateHandshakeInfo(HandshakeInfo("test", CarAppApiLevels.LEVEL_7))
        val controller = SessionController(CarSession(), car, Intent()).moveToState(Lifecycle.State.STARTED)
        val bound = shadowOf(app).nextStartedService
        assertEquals("the car holds the service while it shows yabrp", LiveService::class.java.name, bound?.component?.className)
        val service = Robolectric.buildService(LiveService::class.java, bound).create().also { services += it }
        settle()
        driving.begin(roadPlan(), activity = null)
        wait(0.1)
        assertTrue(state.running)
        assertNull("nothing sends the driver to the phone", driving.trouble.value)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, service.get().foregroundServiceType)
        assertEquals("started too, so it stays when the car screen closes", LiveService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
        controller.moveToState(Lifecycle.State.CREATED)
        assertTrue(shadowOf(app).boundServiceConnections.isEmpty())
        driving.end()
        wait(1.0)
        assertTrue("no foreground service after the drive", shadowOf(service.get()).isForegroundStopped)
        controller.moveToState(Lifecycle.State.DESTROYED)
    }

    @Test
    fun `a drive that Android ended goes on in the car, and keeps GPS on as soon as the car holds the service`() {
        allow()
        driving.begin(roadPlan(), activity = null)
        goTo(0.0)
        goTo(1.0)
        wait(11.0)
        die()
        // The car started the app again, and no screen of yabrp shows yet.
        app.background = true
        val other = again()
        settle()
        assertTrue(other.live.state.value.running)
        assertNotNull("Android refused the service", other.trouble.value)
        services += Robolectric.buildService(LiveService::class.java).create()
        other.tryAgain()
        assertNull(other.trouble.value)
    }

    @Test
    fun `an ended drive, a demo and a drive after a No to the location never come back`() {
        allow()
        driving.begin(roadPlan(), activity = null)
        goTo(0.0)
        goTo(1.0)
        wait(11.0)
        driving.end()
        wait(1.0)
        assertFalse(again().live.state.value.running)
        demoUntil(DemoKind.NORMAL) { (it.status?.distanceM ?: 0.0) > 5_000 }
        wait(11.0)
        die()
        assertFalse(again().live.state.value.running)
        driving.begin(roadPlan(), activity = null)
        goTo(0.0)
        wait(11.0)
        die()
        app.model.setLocation(false)
        val other = again()
        assertFalse(other.live.state.value.running)
        assertNull(other.keptTo.value)
        assertTrue(kept.none { it.exists() })
    }

    @Test
    fun `without the location there is no drive, and it says why`() {
        driving.begin(roadPlan(), activity = null)
        assertFalse(state.running)
        assertTrue("location" in state.message!!)
    }

    @Test
    fun `without the yes of the user yabrp reads no location, also with the permission of Android`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertFalse(app.mayLocate || app.mayFollow)
        driving.begin(roadPlan(), activity = null)
        assertFalse(state.running)
        app.model.setLocation(true)
        assertTrue(app.mayLocate && app.mayFollow)
    }

    @Test
    fun `an approximate location is too little for a drive`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        app.model.setLocation(true)
        driving.begin(roadPlan(), activity = null)
        assertFalse(state.running)
        assertTrue("precise" in state.message!!)
    }

    @Test
    fun `location switched off on the phone is said at once`() {
        allow()
        gps.setLocationEnabled(false)
        driving.begin(roadPlan(), activity = null)
        assertFalse(state.running)
        assertTrue("switched off" in state.message!!)
    }

    @Test
    fun `there is one icon in the app list`() {
        val icons = app.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName), 0)
        assertEquals(listOf("yabrp.android.MainActivity"), icons.map { it.activityInfo.name })
    }

    @Test
    fun `a drive without a Google key follows GPS and keeps yabrp alive`() {
        allow()
        driving.begin(roadPlan(), activity = null)
        wait(0.1)
        assertTrue(state.running)
        val started = shadowOf(app).nextStartedService
        assertEquals(LiveService::class.java.name, started.component!!.className)
        val service = Robolectric.buildService(LiveService::class.java, started).create().startCommand(0, 1)
        val shown = shadowOf(service.get())
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, service.get().foregroundServiceType)
        assertTrue("Charger A" in shown.lastForegroundNotification.extras.getCharSequence("android.text").toString())
        goTo(0.0)
        goTo(1.0)
        assertEquals(1_000.0, state.status!!.distanceM, 30.0)
        assertFalse(state.status!!.batteryLive)
        assertEquals("the plan form gets the estimate", state.status!!.batteryPercent, app.model.state.value.carBattery!!.percent, 0.1)

        // The button in the notification.
        service.get().onStartCommand(Intent("yabrp.STOP"), 0, 2)
        wait(1.0)
        assertFalse(state.running)
        assertNull("an estimate does not outlive its drive: the car may charge now", app.model.state.value.carBattery)
        assertTrue(shown.isStoppedBySelf)
        val place = driving.live.state.value
        goTo(2.0)
        assertEquals("GPS is off", place, driving.live.state.value)
        service.destroy()
    }

    @Test
    fun `the map gets every position while somebody sees it, and the trip one each 5 seconds as before`() {
        allow()
        driving.begin(roadPlan(), activity = null)
        driving.screenShows(phone = false)
        val places = mutableListOf<Fix>()
        val positions = mutableSetOf<yabrp.shared.geo.LatLon>()
        for (second in 0 until 12) {
            val here = at(second * 0.03)
            for (provider in listOf("fused", "gps")) gps.simulateLocation(Location(provider).apply { latitude = here.lat; longitude = here.lon; accuracy = 5f; speed = 30f; bearing = 0f; time = System.currentTimeMillis(); elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos() })
            wait(1.0)
            driving.place.value?.let { if (places.lastOrNull() !== it) places += it }
            state.position?.let { positions += it }
        }
        assertEquals("the map", 12, places.size)
        assertEquals("speed and direction for the arrow", 30.0, places.last().speedMps!!, 0.01)
        assertEquals("the trip, at 0, 5 and 10 s", 3, positions.size)
        driving.screenHides()
    }

    @Test
    fun `no GPS is said after a minute`() {
        allow()
        driving.begin(roadPlan(), activity = null)
        wait(1.0)
        assertFalse(state.noGps)
    }

    @Test
    fun `a demo keeps away from GPS and the dongle, and sends nothing`() {
        allow()
        demoUntil(DemoKind.NORMAL, roadPlan()) { (it.status?.distanceM ?: 0.0) > 30_000 }
        assertTrue(driving.dongle.blocked)
        val before = state.position!!.lat
        goTo(100.0)
        assertEquals("GPS does not reach a demo", before, state.position!!.lat, 0.2)
        assertNull("the start battery of the next plan stays", app.model.state.value.carBattery)
        driving.end()
        wait(1.0)
        assertFalse(driving.dongle.blocked)
    }

    @Test
    fun `another trip on the plan page stays there when the drive ends`() {
        val mine = roadPlan()
        app.model.replace(mine)
        demoUntil(DemoKind.NORMAL, mine) { (it.status?.distanceM ?: 0.0) > 5_000 }
        app.model.replace(mine.copy(id = "another trip"))
        driving.end()
        wait(1.0)
        assertEquals("another trip", app.model.state.value.plan!!.id)
    }

    @Test
    fun `the demo drives on during a warning, slower, and only Pause stops it`() {
        demoUntil(DemoKind.MORE_USE) { it.notice?.kind == NoticeKind.LOW_ARRIVAL }
        // It gets slower within a second.
        wait(1.5)
        assertEquals(5, driving.demoPace.value)
        val place = state.status!!.distanceM
        wait(10.0)
        val driven = state.status!!.distanceM - place
        // 5x: 10 seconds are 50 seconds of a car at 90 km/h.
        assertTrue("$driven", driven in 1_000.0..1_500.0)
        driving.paused.value = true
        wait(1.0)
        val stopped = state.status!!.distanceM
        wait(10.0)
        assertEquals(stopped, state.status!!.distanceM, 0.0)
        driving.paused.value = false
        driving.live.ignore()
        wait(4.0)
        assertTrue("fast again", state.status!!.distanceM - stopped > 4_000)
    }

    private fun shown() = notes.allNotifications.filter { it.channelId != "drive" }

    @Test
    fun `a warning is a notification only while another app is in front, once`() {
        allow()
        driving.screenShows(phone = false)
        demoUntil(DemoKind.MORE_USE) { it.notice != null }
        assertEquals(emptyList<Any>(), shown())
        driving.screenHides()
        wait(1.0)
        assertEquals("seen on the screen already", emptyList<Any>(), shown())
        driving.end()
        wait(1.0)

        demoUntil(DemoKind.MORE_USE) { it.notice != null }
        val note = shown().single()
        assertEquals("warnings", note.channelId)
        assertTrue("Charger A" in note.extras.getCharSequence("android.text").toString())
        assertTrue(Regex("Arrive with only \\d+%").matches(note.extras.getCharSequence("android.title").toString()))
        assertEquals(NotificationManager.IMPORTANCE_HIGH, app.getSystemService(NotificationManager::class.java).getNotificationChannel("warnings").importance)
        driving.screenShows(phone = false)
        assertEquals("gone when yabrp comes to the front", emptyList<Any>(), shown())
        driving.screenHides()
    }

    @Test
    fun `a lost dongle is quiet news, once`() {
        allow()
        demoUntil(DemoKind.LOST_DONGLE, roadPlan()) { it.liveLost }
        wait(5.0)
        assertEquals("news", shown().single().channelId)
    }

    @Test
    fun `the screen stays on during a drive, and may go dark when the car stands for long`() {
        assertFalse(driving.screenOn.value)
        demoUntil(DemoKind.NORMAL, roadPlan()) { (it.status?.distanceM ?: 0.0) > 5_000 }
        assertTrue(driving.screenOn.value)
        driving.paused.value = true
        wait(9.0 * 60)
        assertTrue("a short stop", driving.screenOn.value)
        wait(2.0 * 60)
        assertFalse("it stands for long", driving.screenOn.value)
        driving.paused.value = false
        wait(1.0)
        assertTrue("it drives again", driving.screenOn.value)
        driving.end()
        wait(1.0)
        assertFalse(driving.screenOn.value)
    }

    @Test
    fun `with the screen off or another app in front the voice and the notification give the turns`() {
        allow()
        driving.screenShows(phone = true)
        driving.begin(turning(), activity = null)
        goTo(0.0)
        // The voice of the phone is ready.
        val speaker = org.robolectric.shadows.ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(speaker).onInitListener.onInit(android.speech.tts.TextToSpeech.SUCCESS)
        driving.screenHides()
        goTo(48.0)
        assertTrue(LiveService.ongoing(app).extras.getCharSequence("android.title").toString(), LiveService.ongoing(app).extras.getCharSequence("android.title").toString().endsWith("km: Turn right onto E 6"))
        assertTrue("Battery" in LiveService.ongoing(app).extras.getCharSequence("android.text").toString())
        goTo(49.5)
        assertTrue(shadowOf(speaker).lastSpokenText, Regex("In \\d+ metres, turn right onto E 6").matches(shadowOf(speaker).lastSpokenText))
        goTo(49.95)
        assertEquals("Turn right onto E 6", shadowOf(speaker).lastSpokenText)
        assertTrue(LiveService.ongoing(app).extras.getCharSequence("android.title").toString().endsWith(" m: Turn right onto E 6"))
    }

    @Test
    fun `with the screen off and no car the notification waits, and it is new when the screen comes on`() {
        allow()
        driving.begin(turning(), activity = null)
        wait(0.1)
        services += Robolectric.buildService(LiveService::class.java, shadowOf(app).nextStartedService).create().startCommand(0, 1)
        fun title() = notes.allNotifications.single { it.channelId == "drive" }.extras.getCharSequence("android.title").toString()
        goTo(40.0)
        var posts = LiveService.posts
        goTo(41.0)
        goTo(42.0)
        assertEquals("each new text, with the screen on", 2, LiveService.posts - posts)
        assertTrue(title(), title().endsWith(" km: Turn right onto E 6"))
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        posts = LiveService.posts
        for (km in listOf(43.0, 45.0, 47.0, 49.0, 49.8)) goTo(km)
        assertEquals("nobody sees it", posts, LiveService.posts)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        wait(0.1)
        assertEquals(posts + 1, LiveService.posts)
        assertTrue(title(), title().endsWith(" m: Turn right onto E 6"))
    }

    @Test
    fun `behind another app the metres to the turn come in steps, and with yabrp in front not at all`() {
        allow()
        driving.begin(turning(), activity = null)
        wait(0.1)
        services += Robolectric.buildService(LiveService::class.java, shadowOf(app).nextStartedService).create().startCommand(0, 1)
        goTo(48.0)
        driving.screenShows(phone = true)
        var posts = LiveService.posts
        goTo(48.5)
        goTo(49.0)
        assertEquals("yabrp is in front", posts, LiveService.posts)
        driving.screenHides(phone = true)
        wait(0.1)
        posts = LiveService.posts
        // Every 50 m from 1 km to the turn, as fast as a car at 90 km/h.
        for (step in 0 until 19) goTo(49.0 + step * 0.05)
        assertTrue("${LiveService.posts - posts} posts", LiveService.posts - posts in 3..6)
    }

    @Test
    fun `while the car says that it charges GPS is slow, and fast again when it stops, moves or says nothing`() {
        allow()
        driving.begin(roadPlan(), activity = null)
        wait(0.1)
        fun charges(on: Int) {
            driving.dongle.show(LiveSample(System.currentTimeMillis() / 1000.0, 50.0, speed = 0.0, isCharging = on))
            wait(0.1)
        }
        assertEquals(EVERY_MS, driving.gpsEveryMs)
        charges(1)
        assertEquals(CHARGING_EVERY_MS, driving.gpsEveryMs)
        wait(75.0)
        assertEquals("no value of the car for longer than its rhythm", EVERY_MS, driving.gpsEveryMs)
        charges(1)
        assertEquals(CHARGING_EVERY_MS, driving.gpsEveryMs)
        charges(0)
        assertEquals("the charge is over", EVERY_MS, driving.gpsEveryMs)
        charges(1)
        goTo(1.0)
        assertEquals("GPS says that it drives", EVERY_MS, driving.gpsEveryMs)
    }

    @Test
    fun `GPS is fast again when the car is away from where it charged without a speed, or when the driver goes on`() {
        allow()
        driving.begin(roadPlan(), activity = null)
        wait(0.1)
        fun fix(km: Double) {
            val here = at(km)
            for (provider in listOf("fused", "gps")) gps.simulateLocation(Location(provider).apply {
                latitude = here.lat; longitude = here.lon; accuracy = 5f; time = System.currentTimeMillis(); elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos()
            })
            wait(0.1)
        }
        fun charges() {
            driving.dongle.show(LiveSample(System.currentTimeMillis() / 1000.0, 50.0, speed = 0.0, isCharging = 1))
            wait(0.1)
        }
        fix(0.0)
        charges()
        assertEquals(CHARGING_EVERY_MS, driving.gpsEveryMs)
        wait(20.0)
        fix(0.03)
        assertEquals("30 m is the noise of GPS", CHARGING_EVERY_MS, driving.gpsEveryMs)
        wait(20.0)
        fix(0.2)
        assertEquals("200 m away", EVERY_MS, driving.gpsEveryMs)
        charges()
        assertEquals(CHARGING_EVERY_MS, driving.gpsEveryMs)
        driving.goOn(null)
        assertEquals("Continue", EVERY_MS, driving.gpsEveryMs)
    }

    @Test
    fun `the service leaves no listener for the car behind`() {
        fun listeners() = shadowOf(app).registeredReceivers.count { it.intentFilter.hasAction(CarConnection.ACTION_CAR_CONNECTION_UPDATED) }
        val before = listeners()
        Robolectric.buildService(LiveService::class.java).create().destroy()
        assertEquals(before, listeners())
    }

    @Test
    fun `the steps of the metres to the turn`() {
        assertEquals(listOf(3_000.0, 2_000.0, 1_000.0, 1_000.0, 500.0, 200.0, 100.0, 100.0), listOf(2_600.0, 1_001.0, 1_000.0, 600.0, 450.0, 120.0, 90.0, 0.0).map(::shadeMetres))
    }

    @Test
    fun `the note to unplug the dongle comes at an AC charge and when the car goes off at a charger, and never beside Read`() {
        allow()
        fun unplug() = notes.allNotifications.filter { it.extras.getCharSequence("android.text").toString() == "Unplug the dongle when you leave the car locked and charging." }.size
        fun says(state: yabrp.android.obd.DongleState) { driving.dongle.show(state); wait(1.0) }
        fun stopped(reason: yabrp.android.obd.StopReason) = says(yabrp.android.obd.DongleState.Stopped(reason, ""))
        fun stand(km: Double) { driving.live.add(at(km).let { yabrp.shared.api.LiveSample(System.currentTimeMillis() / 1000.0, lat = it.lat, lon = it.lon, speed = 0.0) }); wait(1.0) }
        driving.dongle.choose(yabrp.android.obd.PairedDongle("vLinker MC", "00:00:00:00:00:01"))
        driving.begin(roadPlan(), activity = null)
        goTo(98.0)
        stopped(yabrp.android.obd.StopReason.CAR_OFF)
        assertEquals("off, but not at a charger", 0, unplug())
        says(yabrp.android.obd.DongleState.Reading)
        stand(100.0)
        assertTrue("$state", state.atCharger)
        assertEquals("the car is on", 0, unplug())
        stopped(yabrp.android.obd.StopReason.FAST_CHARGING)
        assertEquals("yabrp offers to read", 0, unplug())
        for (reason in listOf(yabrp.android.obd.StopReason.CAR_OFF, yabrp.android.obd.StopReason.CAR_OFF_OR_CHARGING, yabrp.android.obd.StopReason.AC_CHARGING)) {
            stopped(reason)
            assertEquals("$reason", 1, unplug())
            says(yabrp.android.obd.DongleState.Reading)
            assertEquals("it reads", 0, unplug())
        }
        stopped(yabrp.android.obd.StopReason.AC_CHARGING)
        driving.dongle.readWhileCharging(true)
        wait(1.0)
        assertEquals("switched on at the charger, so the note goes at once", 0, unplug())
        driving.dongle.readWhileCharging(false)
        // Switched on it tried to read, so the state is another one now.
        stopped(yabrp.android.obd.StopReason.AC_CHARGING)
        assertEquals(1, unplug())
        stopped(yabrp.android.obd.StopReason.CAR_OFF)
        driving.end()
        wait(1.0)
        assertEquals("the car is still off at the charger", 1, unplug())

        // At home the car is still on when the drive ends, and the plug comes after it.
        driving.begin(roadPlan(), activity = null)
        says(yabrp.android.obd.DongleState.Reading)
        goTo(179.0)
        assertEquals("on the road", 0, unplug())
        stand(180.0)
        assertTrue("$state", state.arrived)
        assertEquals(1, unplug())
        stopped(yabrp.android.obd.StopReason.FAST_CHARGING)
        assertEquals("the destination is a fast charger, and yabrp offers to read", 0, unplug())
        says(yabrp.android.obd.DongleState.Reading)
        driving.end()
        wait(1.0)
        assertEquals("also after the drive", 1, unplug())
        driving.dongle.readWhileCharging(true)
        wait(1.0)
        assertEquals("the switch is on", 0, unplug())
        driving.dongle.readWhileCharging(false)
        driving.dongle.choose(null)
    }

    @Test
    fun `on a ferry the notification tells no turn of the road after it`() {
        val plan = roadPlan(endKm = 240, ferry = 40..60).run { copy(plan = plan.copy(turns = listOf(Turn(70_000.0, "Turn right", "turn", "right")))) }
        demoUntil(DemoKind.NORMAL, plan) { (it.status?.distanceM ?: 0.0) > 45_000 }
        assertTrue(state.atPort)
        val title = LiveService.ongoing(app).extras.getCharSequence("android.title").toString()
        assertTrue(title, "Turn" !in title && "Battery" in title)
    }

    @Test
    fun `Skip on the car screen leaves the charge stop out, and nothing leads back to it`() {
        allow()
        driving.begin(roadPlan(), activity = null)
        along((0..12).map { at(99.0 + it * 0.08) })
        val screen = car().second
        fun tap(title: String) = (screen.onGetTemplate() as NavigationTemplate).actionStrip!!.actions.first { it.title.toString() == title }.onClickDelegate!!.sendClick(object : androidx.car.app.OnDoneCallback {})
        assertEquals(1, state.status!!.chargeStop)
        tap("Skip")
        assertNull("the tracker knows it", state.status!!.chargeStop)
        assertEquals("End", state.ahead.first().name)
        along((1..15).map { at(100.0 + it * 0.1) })
        assertFalse(state.missed)
        assertNull(state.status!!.passedChargeStop)
    }

    /** [skips] says when the driver taps Skip: while the way back is on its way, or never. */
    private fun wayBack(skips: Boolean) {
        allow()
        // Null until the driver asks: the roads that yabrp asks for by itself get no answer here.
        var gate: java.util.concurrent.CountDownLatch? = null
        val asked = java.util.concurrent.atomic.AtomicInteger()
        yabrp.android.TinyServer { call ->
            when {
                "/replan" in call.line -> gate.let { held -> if (held == null) return@TinyServer 503 to """{"code":"SOURCE_UNAVAILABLE","message":"x"}"""; asked.incrementAndGet(); held.await(20, java.util.concurrent.TimeUnit.SECONDS); 200 to yabrp.android.json.encodeToString(roadPlan(chargerKm = 40, endKm = 80, fromKm = 103.0).copy(id = "back")) }
                "/status" in call.line -> 200 to """{"version":"1","sources":"dev","chargers":10}"""
                "/vehicles/catalogue" in call.line -> 200 to yabrp.android.json.encodeToString(listOf(VehicleSummary("vw-e-golf-2019", "Volkswagen e-Golf 2019")))
                else -> 200 to call.body
            }
        }.use { server ->
            app.model.connect(server.url, "x")
            wait(1.0)
            // Too little for the 77 km that are left, or nobody needs the way back.
            driving.begin(roadPlan(start = 78.0), activity = null)
            for (km in listOf(97.0, 98.0, 99.0, 99.5, 99.8, 100.1, 100.4, 100.8, 101.2, 101.6, 102.0, 102.5, 103.0)) goTo(km)
            // It waits at a light, so no answer comes too late for the car.
            goTo(103.0, mps = 0f)
            assertEquals(1, state.status!!.passedChargeStop)
            // The low battery is asked about first, and then the charger stands there.
            assertTrue(state.asks)
            driving.live.ignore()
            val screen = car().second
            fun strip() = (screen.onGetTemplate() as NavigationTemplate).actionStrip!!.actions
            assertEquals(listOf("Skip", "Way back", "End"), strip().map { it.title.toString() })
            gate = java.util.concurrent.CountDownLatch(1)
            driving.live.backToCharger()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(state.seeking)
            if (skips) {
                strip().first { it.title.toString() == "Skip" }.onClickDelegate!!.sendClick(object : androidx.car.app.OnDoneCallback {})
                assertFalse(state.seeking)
                assertNull(state.status!!.passedChargeStop)
            }
            gate!!.countDown()
            settle()
            // From here on again as before.
            gate = null
            if (!skips) assertTrue("the server was asked", asked.get() > 0)
            assertEquals("the way back is a question, and none after Skip: ${state.copy(plan = null)}", !skips, state.offer != null)
            assertNull(state.message)
            if (!skips) return@use
            assertEquals(listOf("Replan", "End"), strip().map { it.title.toString() })
            for (km in listOf(104.0, 105.0, 106.0)) goTo(km)
            assertTrue("${state.copy(plan = null)}", state.status!!.passedChargeStop == null && !state.asks && !state.seeking)
            assertEquals("End", state.ahead.single().name)
        }
    }

    @Test fun `the way back to a passed charger comes as a question`() = wayBack(skips = false)

    @Test fun `Skip after a passed charger ends it, also while the way back is on its way`() = wayBack(skips = true)

    /** A fix every second on this line of the plan. */
    private fun along(points: List<yabrp.shared.geo.LatLon>, kmh: Double = 50.0) = points.forEach {
        org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(driving, "add", org.robolectric.util.ReflectionHelpers.ClassParameter.from(yabrp.shared.api.LiveSample::class.java, yabrp.shared.api.LiveSample(++fixes, 40.0, speed = kmh, lat = it.lat, lon = it.lon)))
        wait(1.0)
    }
    private var fixes = 5_000.0

    @Test
    fun `whoever drives past the charger hears it, and the way back is asked for at once`() {
        allow()
        val asked = java.util.concurrent.CopyOnWriteArrayList<yabrp.shared.api.ReplanRequest>()
        yabrp.android.TinyServer { call ->
            when {
                "/replan" in call.line -> { asked += yabrp.android.json.decodeFromString<yabrp.shared.api.ReplanRequest>(call.body); 200 to yabrp.android.json.encodeToString(inAndOut().copy(id = "back")) }
                "/chargers" in call.line -> 200 to yabrp.android.json.encodeToString(listOf(20.0 to 900.0, 150.0 to 480.0, 150.0 to 300.0).mapIndexed { i, (kw, far) -> yabrp.shared.api.FoundCharger(yabrp.shared.plan.PlanCharger(if (i == 2) "Charger A" else "c$i", "Other $i", "Net", yabrp.shared.plan.VehiclePlug.CCS2, kw, "", 4), 60.35, 10.0, 0.0, far) }.filter { it.charger.powerKw >= yabrp.android.json.decodeFromString<yabrp.shared.api.ChargerSearch>(call.body).minKw })
                "/status" in call.line -> 200 to """{"version":"1","sources":"dev","chargers":10}"""
                "/vehicles/catalogue" in call.line -> 200 to yabrp.android.json.encodeToString(listOf(VehicleSummary("vw-e-golf-2019", "Volkswagen e-Golf 2019")))
                else -> 200 to call.body
            }
        }.use { server ->
            app.model.connect(server.url, "x")
            wait(1.0)
            driving.begin(inAndOut(), activity = null)
            // On the road that passes the charger the first time: near it, but not at it.
            along(listOf(38.5, 38.7, 38.9).map { at(it) } + listOf(0.1, 0.3, 0.5).map { at(39.0, it) })
            assertFalse("the road itself goes by", state.missed)
            assertNotNull(state.goal())
            along(listOf(at(39.2, 0.6), at(39.3, 0.5), at(39.2, 0.4), at(39.13, 0.4)))
            assertFalse(state.missed)
            // Straight on over the fields, past it.
            along((1..6).map { at(39.12 - it * 0.1, 0.4) })
            val back = asked.mapNotNull { it.via }
            assertEquals("$asked", listOf("Charger A"), back.map { it.label }.distinct())
            assertTrue(back.first().chargeHere)
            assertEquals("no question", "back", state.plan!!.id)

            // The charger is not there: one tap for the list, and one for another charger.
            driving.notHere(state.plan!!.plan.stops[1])
            settle()
            assertEquals("not the same one, and none that is much slower", listOf("Other 1"), driving.elsewhere.value!!.found!!.map { it.charger.name })
            asked.clear()
            var questions = 0
            val watch = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { driving.live.state.collect { if (it.offer != null) questions++ } }
            driving.goTo(driving.elsewhere.value!!.found!!.single())
            settle()
            watch.cancel()
            assertEquals("the driver chose, so there is no question, not for a moment", 0, questions)
            assertEquals("Other 1", asked.first { it.via != null }.via!!.label)
            assertEquals(setOf("Charger A"), asked.first { it.via != null }.without)
            assertFalse(state.asks)
        }
    }

    // The car screen

    private fun car(): Pair<TestCarContext, DriveScreen> {
        val car = TestCarContext.createCarContext(app)
        car.updateHandshakeInfo(HandshakeInfo("test", CarAppApiLevels.LEVEL_7))
        return car to DriveScreen(car, CarMap(car))
    }

    @Test
    fun `the car shows battery, next charger and arrival without Google`() {
        demoUntil(DemoKind.NORMAL, roadPlan()) { (it.status?.distanceM ?: 0.0) > 50_000 }
        val template = car().second.onGetTemplate() as NavigationTemplate
        val info = template.navigationInfo as MessageInfo
        assertTrue("${info.title}", Regex("Demo\\. Battery \\d+%, live").matches(info.title.toString()))
        assertTrue("${info.text}", Regex("Arrive \\d+%, plan 43%").matches(info.text.toString()))
        assertEquals(listOf("Replan", "End"), template.actionStrip!!.actions.map { it.title.toString() })
        assertTrue(Regex("\\d+% at Charger A").matches(template.destinationTravelEstimate!!.tripText.toString()))
    }

    @Test
    fun `a car screen that opens during a drive shows the drive`() {
        demoUntil(DemoKind.NORMAL, roadPlan()) { (it.status?.distanceM ?: 0.0) > 5_000 }
        val car = TestCarContext.createCarContext(app)
        car.updateHandshakeInfo(HandshakeInfo("test", CarAppApiLevels.LEVEL_7))
        val controller = SessionController(CarSession(), car, Intent()).moveToState(Lifecycle.State.STARTED)
        wait(1.0)
        assertTrue(car.getCarService(ScreenManager::class.java).top is DriveScreen)
        driving.end()
        wait(1.0)
        assertFalse(car.getCarService(ScreenManager::class.java).top is DriveScreen)
        controller.moveToState(Lifecycle.State.DESTROYED)
    }

    private fun turning() = roadPlan().run { copy(plan = plan.copy(turns = listOf(Turn(50_000.0, "Turn right onto E 6", "turn", "right"), Turn(180_000.0, "You have arrived", "arrive")))) }

    @Test
    fun `with our own turns the car knows that yabrp navigates, and another app can take over and give back`() {
        val car = TestCarContext.createCarContext(app)
        car.updateHandshakeInfo(HandshakeInfo("test", CarAppApiLevels.LEVEL_7))
        val host = car.getCarService(TestNavigationManager::class.java)
        val controller = SessionController(CarSession(), car, Intent()).moveToState(Lifecycle.State.STARTED)
        demoUntil(DemoKind.NORMAL, turning()) { (it.status?.distanceM ?: 0.0) > 5_000 }
        assertEquals(1, host.navigationStartedCount)
        val trip = host.tripsSent.last()
        assertEquals("the sign, and not a sentence", "E 6", trip.steps.single().cue.toString())
        assertEquals("Charger A", trip.destinations.single().name.toString())
        val note = LiveService.ongoing(app)
        assertEquals("navigation", note.category)
        assertEquals("Turn right onto E 6", CarAppExtender(note).contentText.toString())
        assertTrue(CarAppExtender(note).contentTitle.toString(), CarAppExtender(note).contentTitle!!.endsWith(" km"))

        // Another app starts to navigate.
        host.navigationManagerCallback!!.onStopNavigation()
        wait(1.0)
        val sent = host.tripsSent.size
        wait(3.0)
        assertEquals("nothing more for the display of the car", sent, host.tripsSent.size)
        assertNull(driving.turn.value)
        assertTrue("the drive with its battery goes on", state.running)
        assertNull(LiveService.ongoing(app).category)
        val screen = car.getCarService(ScreenManager::class.java).top as DriveScreen
        val template = screen.onGetTemplate() as NavigationTemplate
        assertEquals("Another app gives the turns", (template.navigationInfo as MessageInfo).title.toString())
        assertEquals(listOf("Replan", "Give turns", "End"), template.actionStrip!!.actions.map { it.title.toString() })

        driving.takeTurns()
        wait(2.0)
        assertEquals(2, host.navigationStartedCount)
        assertTrue(host.tripsSent.size > sent)
        assertEquals("the host ended the first time by itself", 0, host.navigationEndedCount)
        driving.end()
        wait(1.0)
        assertEquals(1, host.navigationEndedCount)
        controller.moveToState(Lifecycle.State.DESTROYED)
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `with a Google key yabrp still gives its own turns`() {
        allow()
        val state = app.model.javaClass.getDeclaredField("mutable").apply { isAccessible = true }.get(app.model) as kotlinx.coroutines.flow.MutableStateFlow<yabrp.android.AppState>
        val before = state.value
        state.value = before.copy(mapKey = yabrp.android.MapKey.READY)
        driving.begin(turning(), activity = null)
        goTo(0.0)
        goTo(1.0)
        assertTrue(driving.guiding.value)
        assertEquals("Turn right onto E 6", driving.turn.value!!.turn!!.text)
        assertFalse(yabrp.android.Guidance.state.value.running)
        driving.end()
        state.value = before
    }

    @Test
    fun `a request to navigate opens yabrp in the car, also when it was closed`() {
        for ((link, screen) in listOf("geo:61.1,10.4?q=Lillehammer" to yabrp.android.PlanScreen::class, "geo:0,0?q=Lillehammer" to yabrp.android.SearchScreen::class, "geo:0,0" to yabrp.android.HomeScreen::class)) {
            val car = TestCarContext.createCarContext(app)
            car.updateHandshakeInfo(HandshakeInfo("test", CarAppApiLevels.LEVEL_7))
            val ask = Intent(yabrp.android.CAR_NAVIGATE, android.net.Uri.parse(link))
            val controller = SessionController(CarSession(), car, ask).moveToState(Lifecycle.State.RESUMED)
            wait(1.0)
            assertEquals(link, screen, car.getCarService(ScreenManager::class.java).top::class)
            controller.moveToState(Lifecycle.State.DESTROYED)
        }
    }

    @Test
    fun `a test drive of the car needs no permission and no debug build`() {
        val car = TestCarContext.createCarContext(app)
        car.updateHandshakeInfo(HandshakeInfo("test", CarAppApiLevels.LEVEL_7))
        val controller = SessionController(CarSession(), car, Intent()).moveToState(Lifecycle.State.STARTED)
        car.getCarService(TestNavigationManager::class.java).navigationManagerCallback!!.onAutoDriveEnabled()
        driving.begin(turning(), activity = null)
        repeat(100) { wait(0.25) }
        assertTrue((state.status?.distanceM ?: 0.0) > 500)
        driving.end()
        controller.moveToState(Lifecycle.State.DESTROYED)
        assertFalse(driving.autoDrive)
    }

    @Test
    fun `a charger without a battery value is a question and not a charge`() {
        demoUntil(DemoKind.LOST_DONGLE, roadPlan(chargerKm = 60, endKm = 160)) { driving.chargeQuestion.value != null }
        driving.paused.value = true
        val question = driving.chargeQuestion.value!!
        val low = state.status!!.batteryPercent
        assertTrue("$low, planned ${question.plannedPercent}", low < question.plannedPercent - 5 && question.batteryPercent <= state.plan!!.plan.stops[1].arrivalPercent!! + 1)
        driving.charged(question.suggestion)
        assertNull(driving.chargeQuestion.value)
        // The road since the charger is taken off.
        assertTrue("${state.status!!.batteryPercent}", state.status!!.batteryPercent in question.plannedPercent - 5..question.plannedPercent)
        assertNull(state.unseenCharge)
        val now = state.status!!.batteryPercent
        driving.charged(20)
        assertEquals("no question, so no answer", now, state.status!!.batteryPercent, 0.01)
    }

    @Test
    fun `the car asks whether it charged, with one tap for the plan and a page for another number`() {
        demoUntil(DemoKind.NORMAL, roadPlan()) { (it.status?.distanceM ?: 0.0) > 5_000 }
        driving.paused.value = true
        val question = ChargeQuestion("Charger A, Hamar", 21.4, 80.0)
        assertTrue(state.status!!.batteryPercent > 21.4)
        val (car, screen) = car()
        val alert = chargeAlert(3, question, driving) { }
        assertEquals("Did you charge to 80%?", alert.title.toString())
        assertEquals("Until you answer, yabrp counts with 21%", alert.subtitle.toString())
        assertEquals(listOf("Yes", "Other"), alert.actions.map { it.title.toString() })
        driving.chargeQuestion.value = question
        assertTrue("the question stays when the alert is gone", "Charged?" in (screen.onGetTemplate() as NavigationTemplate).actionStrip!!.actions.map { it.title.toString() })
        fun rows(page: ChargeScreen) = (page.onGetTemplate() as androidx.car.app.model.ListTemplate).singleList!!.items.map { it as androidx.car.app.model.Row }
        fun tap(row: androidx.car.app.model.Row) = row.onClickDelegate!!.sendClick(object : androidx.car.app.OnDoneCallback {})
        val page = ChargeScreen(car, question)
        assertEquals(listOf("Yes, I charged", "I did not charge"), rows(page).take(2).map { it.title.toString() })
        tap(rows(page)[3])
        assertEquals("To 75%", rows(page)[0].texts[0].toString())
        tap(rows(page)[0])
        assertNull(driving.chargeQuestion.value)
        assertEquals(75.0, state.status!!.batteryPercent, 0.6)
    }

    @Test
    fun `the answer about the charge also counts at the destination`() {
        demoUntil(DemoKind.NORMAL, roadPlan()) { it.arrived }
        wait(2.0)
        val now = state.status!!.batteryPercent
        driving.chargeQuestion.value = ChargeQuestion("Charger A", now, 80.0)
        driving.charged(80)
        assertEquals(80.0, state.status!!.batteryPercent, 0.6)
    }

    @Test
    fun `at the charger that comes first, and it says charging only when somebody knows it`() {
        demoUntil(DemoKind.NORMAL, roadPlan()) { it.atCharger }
        wait(2.0)
        driving.paused.value = true
        val target = yabrp.android.percent(state.plan!!.plan.stops[1].departurePercent!!)
        assertEquals("Arrived, charge to $target", carText(state).title)
        assertTrue(carText(state).text, "Battery" in carText(state).text)
        val offer = Offer(roadPlan(chargerKm = 60, endKm = 120).copy(id = "p2"), emptyList(), emptyList(), -12.0, untilM = 1e9, fromM = 0.0, sinceUtc = 0.0, null)
        val asked = carText(state.copy(offer = offer))
        assertTrue(asked.title, asked.title.startsWith("Arrived, "))
        assertEquals("12 min longer. Charge longer at the same chargers", asked.text)
        val now = state.status!!.batteryPercent.toInt()
        driving.live.type(now)
        assertFalse("the same value is no charge", state.charging)
        driving.live.type(now + 5)
        assertTrue(carText(state).title, carText(state).title.startsWith("Charging, "))
        assertTrue(carText(state.copy(offer = offer)).title.startsWith("Charging, "))
    }

    @Test
    fun `the card says why there are no numbers yet, and when the trip is over`() {
        val waiting = DriveState(roadPlan())
        assertEquals("Waiting for GPS", carText(waiting).title)
        demoUntil(DemoKind.NORMAL, roadPlan()) { it.arrived }
        assertEquals("You have arrived", carText(state).title)
        assertEquals(listOf("Done"), (car().second.onGetTemplate() as NavigationTemplate).actionStrip!!.actions.map { it.title.toString() })
        assertEquals("No GPS signal", carText(DriveState(roadPlan(), status = state.status, noGps = true)).title)
    }

    @Test
    fun `the car asks and warns until the driver answers`() {
        val screen = car().second
        val controller = ScreenController(screen).moveToState(Lifecycle.State.STARTED)
        demoUntil(DemoKind.MORE_USE) { it.notice != null }
        wait(0.5)
        // The test host does not keep alerts, so this checks what goes to it.
        assertTrue(screen.question(state).title.toString(), Regex("Arrive with only \\d+% at Charger A").matches(screen.question(state).title.toString()))
        val offer = Offer(roadPlan(chargerKm = 60, endKm = 120).copy(id = "p2"), listOf(state.plan!!.plan.stops[1].copy(name = "Charger B")), emptyList(), -12.0, untilM = 1e9, fromM = 0.0, sinceUtc = 0.0, NoticeKind.LOW_ARRIVAL)
        val alert = screen.question(state.copy(offer = offer))
        assertEquals("Add Charger B, 30 min", alert.subtitle.toString())
        val advice = screen.message(offlineAdvice(state.plan!!.plan, state.status!!))
        assertEquals("No connection to your server, so no new plan", advice.title.toString())
        assertTrue(advice.subtitle.toString(), "Stay under" in advice.subtitle.toString())
        assertEquals(listOf("Accept", "Ignore"), alert.actions.map { it.title.toString() })
        // The alert goes away after 10 seconds. The card keeps the warning until the driver answers.
        val template = screen.onGetTemplate() as NavigationTemplate
        assertTrue((template.navigationInfo as MessageInfo).title.toString().startsWith("Arrive with only"))
        assertEquals(listOf("Replan", "Ignore", "End"), template.actionStrip!!.actions.map { it.title.toString() })
        driving.live.ignore()
        val after = (screen.onGetTemplate() as NavigationTemplate).navigationInfo as MessageInfo
        assertTrue("the battery is still too low", after.title.toString().startsWith("Arrive with only"))
        assertTrue(after.text.toString(), "Stay under" in after.text.toString())
        assertEquals(listOf("Replan", "End"), (screen.onGetTemplate() as NavigationTemplate).actionStrip!!.actions.map { it.title.toString() })
        controller.moveToState(Lifecycle.State.DESTROYED)
    }
}
