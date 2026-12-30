package yabrp.android.drive

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import yabrp.android.App
import yabrp.android.Store
import yabrp.android.TinyServer
import yabrp.android.json
import yabrp.shared.api.LiveSample
import yabrp.shared.api.VehicleSummary
import java.io.File

/** The app ended after the No to the location was saved, and before the samples that wait lost their positions. */
class SavedNoApp : App() {
    val server = TinyServer { asked ->
        when {
            "/status" in asked.line -> 200 to """{"version":"test","sources":"fake","chargers":1}"""
            "/vehicles/catalogue" in asked.line -> 200 to """[{"id":"vw-e-golf-2019","name":"e-Golf"}]"""
            "/telemetry" in asked.line -> 200 to """{"accepted":1,"dropped":0}"""
            else -> 404 to """{"code":"NOT_FOUND","message":"forgotten"}"""
        }
    }

    private val saved = mutableMapOf<String, String?>(
        "server" to server.url, "vehicle" to json.encodeToString(VehicleSummary("vw-e-golf-2019", "e-Golf")), "location" to "false",
    )

    override fun newStore() = object : Store {
        override fun get(name: String) = saved[name]
        override fun set(name: String, value: String?) { saved[name] = value }
    }

    override fun onCreate() {
        File(filesDir, "outbox").writeText("p1\t${json.encodeToString(LiveSample(1_000.0, 70.0, lat = 60.0, lon = 10.0))}\n")
        super.onCreate()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = SavedNoApp::class)
class SavedNoTest {
    private val app = RuntimeEnvironment.getApplication() as SavedNoApp

    @After
    fun end() {
        app.driving.end()
        settle()
        app.server.close()
    }

    @Test
    fun `after a restart the saved No comes before the first sample leaves the phone`() {
        settle()
        assertEquals(false, app.model.state.value.location)
        val asked = app.server.asked.map { "${it.line} ${it.body}" }
        assertTrue("$asked", asked.none { "\"lat\"" in it })
        assertTrue("the battery value goes: $asked", asked.any { "70.0" in it })
    }
}
