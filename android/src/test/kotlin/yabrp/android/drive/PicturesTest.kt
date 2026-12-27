package yabrp.android.drive

import android.Manifest
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import androidx.compose.runtime.snapshots.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import yabrp.android.CarBattery
import yabrp.android.MainActivity
import yabrp.shared.api.PlanResponse
import java.io.File

/** Draws the whole app at each step of a drive into build/pictures, to look at without a phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = DriveApp::class, qualifiers = "w411dp-h914dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PicturesTest {
    private val app = RuntimeEnvironment.getApplication() as DriveApp
    private val driving = app.driving
    private val state get() = driving.live.state.value
    private val plan: PlanResponse = roadPlan(chargerKm = 150, endKm = 200, others = listOf(110))
    private lateinit var activity: MainActivity

    private fun open() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        app.model.setMap(yabrp.android.MapKind.GOOGLE)
        app.model.replace(plan)
        activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        app.model.openPlan()
    }

    private fun until(what: (DriveState) -> Boolean) {
        repeat(3_000) { if (!what(state)) wait(0.25) }
        assertTrue("$state", what(state))
    }

    private fun picture(name: String) {
        // Compose starts its own sender once, on the looper of the first test.
        repeat(3) {
            Snapshot.sendApplyNotifications()
            wait(0.5)
        }
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        // Drawing the view by hand shows an old frame when a Compose screen has a normal view in it.
        var copied = -1
        PixelCopy.request(activity.window, bitmap, { copied = it }, Handler(Looper.getMainLooper()))
        wait(0.5)
        assertEquals("$name was copied", PixelCopy.SUCCESS, copied)
        File("build/pictures").mkdirs()
        File("build/pictures/$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val colours = (0 until bitmap.height step 20).flatMap { y -> (0 until bitmap.width step 20).map { x -> bitmap.getPixel(x, y) } }.toSet()
        assertTrue("$name is not empty", colours.size > 5)
    }

    /** One test on purpose: Compose ties its clock to the first test of the process, and shows old frames in the next one. */
    @Test
    fun `every step of a drive`() {
        open()
        picture("01-plan-start-drive")

        driving.demo(plan, DemoKind.MORE_USE, 100)
        until { (it.status?.distanceM ?: 0.0) > 5_000 }
        picture("02-driving")
        until { it.notice != null }
        picture("03-warning")
        driving.live.replan()
        until { it.message != null }
        picture("04-no-server-advice")
        driving.end()
        wait(1.0)

        driving.demo(plan, DemoKind.LOST_DONGLE, 100)
        until { it.status?.batteryLive == false && it.status!!.batteryAgeS!! > 700 }
        picture("05-dongle-lost")
        until { it.atCharger }
        picture("06-at-the-charger")
        driving.end()
        wait(1.0)

        while (app.model.back()) wait(0.1)
        app.model.carBattery(CarBattery(64.3, live = true, atMs = System.currentTimeMillis()))
        picture("07-form-live-battery")
        app.model.setBattery(80)
        picture("08-form-typed-battery")
        app.model.openSetup()
        picture("09-settings-dongle")

        RuntimeEnvironment.setQualifiers("w914dp-h411dp-land-xhdpi")
        activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        driving.demo(plan, DemoKind.MORE_USE, 100)
        until { it.notice != null }
        picture("10-warning-landscape")
        driving.end()
    }

    private companion object {
        @BeforeClass
        @JvmStatic
        fun draw() {
            System.setProperty("robolectric.pixelCopyRenderMode", "hardware")
        }
    }
}
