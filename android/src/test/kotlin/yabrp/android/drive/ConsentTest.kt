package yabrp.android.drive

import android.Manifest
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import yabrp.android.MainActivity
import yabrp.android.SketchMap
import yabrp.android.TinyServer
import yabrp.android.WideButton
import yabrp.android.YabrpTheme
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample

/** The user takes the location back during a drive. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = DriveApp::class)
class ConsentTest {
    @get:Rule(order = 0) val sketch = SketchMap()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()
    private val app = RuntimeEnvironment.getApplication() as DriveApp
    private val driving = app.driving
    private val json = Json { ignoreUnknownKeys = true }
    private var signal = true
    private val server = TinyServer { request ->
        when {
            "/status" in request.line -> 200 to """{"version":"test","sources":"fake","chargers":1}"""
            "/vehicles/catalogue" in request.line -> 200 to """[{"id":"vw-e-golf-2019","name":"e-Golf"}]"""
            !signal -> 503 to """{"code":"UNAVAILABLE","message":"x"}"""
            "/telemetry" in request.line -> 200 to """{"accepted":1,"dropped":0}"""
            else -> 404 to """{"code":"NOT_FOUND","message":"gone"}"""
        }
    }

    @After
    fun end() {
        driving.end()
        settle()
        server.close()
    }

    private fun position(km: Double) {
        val point = at(km)
        for (provider in listOf("fused", "gps")) shadowOf(app.getSystemService(LocationManager::class.java)).simulateLocation(Location(provider).apply {
            latitude = point.lat; longitude = point.lon; accuracy = 5f; speed = 25f; time = System.currentTimeMillis(); elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        wait(6.0)
    }

    private fun start() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
        app.model.connect(server.url, "")
        settle()
        app.model.setLocation(true)
        driving.begin(roadPlan(), activity = null)
        position(1.0)
        assertTrue(driving.live.state.value.running)
    }

    private fun flush() {
        CoroutineScope(Dispatchers.Main.immediate).launch { driving.live.flush() }
        settle()
    }

    @Test
    fun `No ends the drive, and no position leaves the phone after it`() {
        start()
        // These wait, because there is no signal.
        signal = false
        position(2.0)
        flush()
        driving.live.add(LiveSample(System.currentTimeMillis() / 1000.0, soc = 77.0, source = "obd"))
        signal = true
        server.asked.clear()
        app.model.setLocation(false)
        settle()
        assertFalse(driving.live.state.value.running)
        position(3.0)
        flush()
        val sent = server.asked.map { it.body }
        assertTrue("$sent", sent.none { "\"lat\"" in it && "null" !in it.substringAfter("\"lat\":").take(4) })
        assertTrue("a battery value may stay: $sent", sent.any { "77.0" in it })
    }

    @Test
    fun `with a position each second the server still gets one in 5 seconds`() {
        start()
        flush()
        server.asked.clear()
        val places = mutableSetOf<Fix?>()
        for (second in 1..60) {
            val point = at(1 + second * 0.025)
            for (provider in listOf("fused", "gps")) shadowOf(app.getSystemService(LocationManager::class.java)).simulateLocation(Location(provider).apply {
                latitude = point.lat; longitude = point.lon; accuracy = 5f; speed = 25f; time = System.currentTimeMillis(); elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            })
            wait(1.0)
            places += driving.place.value
        }
        flush()
        val sent = server.asked.flatMap { asked ->
            when {
                "/live" in asked.line -> json.decodeFromString<LiveRequest>(asked.body).samples
                "/telemetry" in asked.line -> json.decodeFromString<List<LiveSample>>(asked.body)
                else -> emptyList()
            }
        }.filter { it.lat != null }.distinct()
        assertTrue("the arrow gets them all: ${places.size}", places.size >= 59)
        assertTrue("${sent.size} in a minute", sent.size in 11..13)
        // 25 m in each second.
        val steps = sent.zipWithNext { a, b -> (kmOf(b.lat!!) - kmOf(a.lat!!)) * 1000 }
        assertTrue("$steps", steps.all { it in 99.0..151.0 })
    }

    @Test
    fun `a request that fails after No does not bring its positions back`() {
        val outbox = Outbox()
        outbox.add("p1", LiveSample(1.0, lat = 60.0, lon = 10.0))
        outbox.add("p1", LiveSample(2.0, soc = 50.0, lat = 60.0, lon = 10.0))
        var calls = 0
        val bodies = mutableListOf<String>()
        TinyServer { asked ->
            bodies += asked.body
            // The answer comes after the user said No.
            if (calls++ == 0) { outbox.forgetPositions(); 503 to """{"code":"UNAVAILABLE","message":"x"}""" } else 200 to """{"accepted":1,"dropped":0}"""
        }.use { other ->
            val client = yabrp.android.YabrpClient(other.url, "")
            kotlinx.coroutines.runBlocking { outbox.send(client, 0, 0.0, force = true) }
            runCatching { kotlinx.coroutines.runBlocking { outbox.send(client, 0, 0.0, force = true) } }
        }
        val again = json.decodeFromString<LiveRequest>(bodies.last()).samples
        assertEquals(listOf(50.0), again.map { it.soc })
        assertTrue(again.all { it.lat == null && it.lon == null })
    }

    @Test
    fun `during a drive No asks once`() {
        start()
        compose.runOnUiThread { compose.activity.setContent { YabrpTheme(true) { val choose = askLocation(app.model); WideButton("No") { choose(false) } } } }
        compose.onNodeWithText("No").performClick()
        compose.onNodeWithText("Go on").performClick()
        assertTrue(driving.live.state.value.running)
        assertEquals(true, app.model.state.value.location)
        compose.onNodeWithText("No").performClick()
        compose.onNodeWithText("End the drive").performClick()
        settle()
        assertFalse(driving.live.state.value.running)
        assertEquals(false, app.model.state.value.location)
        // Without a drive there is nothing to ask.
        app.model.setLocation(true)
        compose.onNodeWithText("No").performClick()
        assertEquals(false, app.model.state.value.location)
    }
}
