package yabrp.android.drive

import android.Manifest
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import yabrp.android.Calls
import yabrp.android.CarBattery
import yabrp.android.MainActivity
import yabrp.android.TinyServer
import yabrp.android.json
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.ShownReply
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarFacts
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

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

    /** The picture before, to see that the page goes on. */
    private var last: Any? = null

    /**
     * Compose has one dispatcher for the main thread of the process. Robolectric empties the queue of that thread after each test, and
     * Compose then waits for ever for a message that is gone. So this test starts with a new one, as an app does.
     */
    private fun freshCompose() {
        AndroidUiDispatcher.Main
        val type = AndroidUiDispatcher::class.java
        val new = ReflectionHelpers.callConstructor(type, ClassParameter.from(Choreographer::class.java, Choreographer.getInstance()), ClassParameter.from(Handler::class.java, Handler(Looper.getMainLooper())))
        ReflectionHelpers.setField(ReflectionHelpers.getStaticField(type, "Main\$delegate"), "_value", new + new.frameClock)
    }

    private fun open() {
        freshCompose()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        app.model.setLocation(true)
        app.model.setMap(yabrp.android.MapKind.GOOGLE)
        app.model.replace(plan)
        activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        app.model.openPlan()
    }

    private fun until(what: (DriveState) -> Boolean) {
        repeat(3_000) { if (!what(state)) wait(0.25) }
        assertTrue("$state", what(state))
    }

    private fun roots(view: View): List<RootForTest> = listOfNotNull(view as? RootForTest) + (view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { roots(group.getChildAt(it)) } }.orEmpty()
    private fun nodes() = roots(activity.window.decorView).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }
    private fun words(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    private fun click(label: String) {
        fun find() = nodes().firstOrNull { label in words(it) && SemanticsActions.OnClick in it.config }
        // A page needs some frames to come.
        repeat(20) { if (find() == null) page() }
        val node = find() ?: throw AssertionError("No $label in ${nodes().map(::words)} on ${app.model.state.value.copy(plan = null)}")
        node.config[SemanticsActions.OnClick].action!!()
    }

    private fun tap(label: String) {
        click(label)
        page()
    }

    /** Until the page shows what changed. Some of it comes only after a frame is drawn. */
    private fun page(): Bitmap {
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
        assertEquals("the page was copied", PixelCopy.SUCCESS, copied)
        return bitmap
    }

    private fun picture(name: String) {
        val bitmap = page()
        File("build/pictures").mkdirs()
        File("build/pictures/$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertNotEquals("$name is another picture", last, bitmap.let { it.width to IntArray(it.width * it.height).also { all -> it.getPixels(all, 0, it.width, 0, 0, it.width, it.height) }.contentHashCode() }.also { last = it })
        val colours = (0 until bitmap.height step 20).flatMap { y -> (0 until bitmap.width step 20).map { x -> bitmap.getPixel(x, y) } }.toSet()
        assertTrue("$name is not empty", colours.size > 5)
    }

    @Test
    fun `every step of a drive`() {
        open()
        picture("01-plan-start-drive")

        driving.demo(plan, DemoKind.MORE_USE, 100)
        until { (it.status?.distanceM ?: 0.0) > 5_000 }
        picture("02-driving")
        until { it.notice != null && !it.seeking }
        picture("03-question-no-server")
        driving.live.ignore()
        picture("04-ignored")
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

        // The only page that asks the server by itself, on the thread that Compose has in the app. The answer comes when the page waits already.
        val gate = CountDownLatch(1)
        TinyServer { asked ->
            when {
                "/status" in asked.line -> 200 to """{"version":"1","sources":"dev","chargers":10}"""
                "/vehicles/catalogue" in asked.line -> 200 to json.encodeToString(listOf(VehicleSummary("vw-e-golf-2019", "Volkswagen e-Golf 2019", CarFacts(190.0, 32.0, 35.8))))
                "/shown" in asked.line -> { gate.await(); 200 to json.encodeToString(ShownReply(250.0, 24.0, 160.0, true, 228.0, "Your car differs.")) }
                else -> 200 to asked.body
            }
        }.use { server ->
            app.model.connect(server.url, "x")
            wait(1.0)
            app.model.openForm()
            tap("Vehicle settings")
            tap("What your car shows")
            nodes().first { SemanticsActions.SetText in it.config }.config[SemanticsActions.SetText].action!!(AnnotatedString("19,0"))
            page()
            val writers = CopyOnWriteArrayList<Thread>()
            val observer = Snapshot.registerGlobalWriteObserver { writers += Thread.currentThread() }
            click("Work it out")
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("the page waits", server.asked.any { "/shown" in it.line } || !Calls.none)
            writers.clear()
            gate.countDown()
            page()
            observer.dispose()
            repeat(20) { if (nodes().none { "Use 22.8 kWh/100 km" in words(it) }) page() }
            assertTrue("the answer is there", nodes().any { "Use 22.8 kWh/100 km" in words(it) })
            assertEquals(setOf(Looper.getMainLooper().thread), writers.toSet())
        }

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
