package yabrp.android.drive

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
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
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import yabrp.android.MainActivity
import yabrp.android.RouteSketch
import yabrp.android.percent
import yabrp.shared.api.LiveSample
import yabrp.shared.api.NoticeKind
import yabrp.shared.geo.LatLon
import yabrp.shared.plan.Turn
import yabrp.shared.plan.TurnLane
import java.io.File

/**
 * The drive in each state that the driver sees, in landscape and portrait, into build/layout. The dashed box is the part of the map that the
 * camera has, and the cross is where the car sits in it while the map turns with the car. Each picture writes its numbers to layout.txt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = DriveApp::class, qualifiers = "w914dp-h411dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LayoutPicturesTest {
    private val app = RuntimeEnvironment.getApplication() as DriveApp
    private val driving = app.driving
    private val state get() = driving.live.state.value
    private val plan = roadPlan(chargerKm = CHARGER_KM.toInt(), endKm = 60)
    private lateinit var activity: MainActivity
    private var prefix = ""

    /** The status bar and the gesture bar of a phone, which take from the height. */
    private var bars = false

    @org.junit.After
    fun end() {
        driving.end()
        wait(1.0)
    }

    private fun freshCompose() {
        AndroidUiDispatcher.Main
        val type = AndroidUiDispatcher::class.java
        val new = ReflectionHelpers.callConstructor(type, ClassParameter.from(Choreographer::class.java, Choreographer.getInstance()), ClassParameter.from(Handler::class.java, Handler(Looper.getMainLooper())))
        ReflectionHelpers.setField(ReflectionHelpers.getStaticField(type, "Main\$delegate"), "_value", new + new.frameClock)
    }

    /** A camera hole at the [left] or the [right], in dp. */
    private fun open(left: Int = 0, right: Int = 0) {
        freshCompose()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        app.model.setLocation(true)
        app.model.setMap(yabrp.android.MapKind.GOOGLE)
        app.model.replace(plan)
        activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        if (left > 0 || right > 0 || bars) {
            val px = activity.resources.displayMetrics.density
            val insets = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of((left * px).toInt(), 0, (right * px).toInt(), 0))
                .apply { if (bars) setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, (24 * px).toInt(), 0, 0)).setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, (20 * px).toInt())) }.build()
            ViewCompat.dispatchApplyWindowInsets(activity.window.decorView, insets)
        }
        app.model.openPlan()
    }

    private fun until(what: (DriveState) -> Boolean) {
        repeat(3_000) { if (!what(state)) wait(0.25) }
        assertTrue("${state.copy(plan = null)}", what(state))
    }

    private fun roots(view: View): List<androidx.compose.ui.node.RootForTest> = listOfNotNull(view as? androidx.compose.ui.node.RootForTest) + (view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { roots(group.getChildAt(it)) } }.orEmpty()

    /** How far the sheet is open. */
    private fun stand() = roots(activity.window.decorView).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }
        .firstOrNull { "Height of the panel" in it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription).orEmpty() }
        ?.config?.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.StateDescription) ?: "none"

    private fun sketches(view: View): List<RouteSketch> = if (view is RouteSketch) listOf(view) else (view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { sketches(group.getChildAt(it)) } }.orEmpty()

    private fun page(): Bitmap {
        repeat(3) {
            Snapshot.sendApplyNotifications()
            wait(0.5)
        }
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        var copied = -1
        PixelCopy.request(activity.window, bitmap, { copied = it }, Handler(Looper.getMainLooper()))
        wait(0.5)
        assertEquals("the page was copied", PixelCopy.SUCCESS, copied)
        return bitmap
    }

    /** The whole button is on the screen and inside the sheet, without a pull. */
    private fun inSight(vararg labels: String) {
        val nodes = roots(activity.window.decorView).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }
        for (label in labels) {
            val node = nodes.firstOrNull { one -> one.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
                ?: throw AssertionError("$prefix no $label, but ${nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }} on ${state.copy(plan = null)}")
            assertEquals("$prefix$label is cut", node.size.height.toFloat(), node.boundsInRoot.height, 1f)
            assertEquals("low", stand())
        }
    }

    /** No distance without its unit, no half road number, no broken word on a button, and no round button on the card, the battery or the speed. */
    private fun clear(name: String) {
        val all = roots(activity.window.decorView).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }
        fun text(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString("") { it.text }
        for (node in all.filter { Regex("[0-9.]+ k?m|E [0-9]+|Others|Skip").matches(text(it)) }) {
            val drawn = mutableListOf<TextLayoutResult>()
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(drawn)
            val line = drawn.single()
            assertEquals("$prefix$name: ${text(node)} is cut", text(node).length, line.getLineEnd(0, visibleEnd = true))
            assertTrue("$prefix$name: ${text(node)} ends at ${line.getLineRight(0)} of ${line.size.width}", line.getLineRight(0) <= line.size.width + 1)
        }
        buttonsClear(name)
        // The battery on arrival, in the sheet that is low.
        val arrival = state.ahead.firstOrNull()?.takeIf { stand() == "low" && state.goal() == null && !state.asks }?.let { percent(it.arrivalPercent) } ?: return
        val shown = all.filter { text(it) == arrival }
        assertTrue("$prefix$name: $arrival on arrival is cut", shown.isEmpty() || shown.any { it.boundsInRoot.height >= it.size.height - 1 })
    }

    /** How many round buttons are on the map, all of them below the speed. One without room is not placed. */
    private fun buttonsClear(name: String): Int {
        val all = roots(activity.window.decorView).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }
        val pill = all.firstOrNull { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "km/h" } }?.boundsInRoot ?: return 0
        val buttons = all.filter { it.layoutInfo.isPlaced }.filter { node -> node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == "Share" || it.startsWith("Sound: ") || it == "Keep north at the top" } }.map { it.boundsInRoot }
        for (button in buttons) assertTrue("$prefix$name: a button at $button lies on the speed at $pill", button.top >= pill.bottom)
        return buttons.size
    }

    /** Where the car sits in the free part, from the top. */
    private val carAt = Class.forName("yabrp.android.LibreMap").getDeclaredField("CAR_AT").apply { isAccessible = true }.getDouble(null)

    private fun picture(name: String) {
        val bitmap = page()
        clear(name)
        val sketch = sketches(activity.window.decorView).single()
        val free = sketch.covered.let { android.graphics.RectF(it.left.toFloat(), it.top.toFloat(), (bitmap.width - it.right).toFloat(), (bitmap.height - it.bottom).toFloat()) }
        val canvas = Canvas(bitmap)
        val density = activity.resources.displayMetrics.density
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF3EA5.toInt(); style = Paint.Style.STROKE; strokeWidth = 2 * density; pathEffect = DashPathEffect(floatArrayOf(8 * density, 6 * density), 0f) }
        canvas.drawRect(free, line)
        val (x, y) = free.centerX() to (free.top + free.height() * carAt).toFloat()
        line.pathEffect = null
        canvas.drawLine(x - 14 * density, y, x + 14 * density, y, line)
        canvas.drawLine(x, y - 14 * density, x, y + 14 * density, line)
        File("build/layout").mkdirs()
        File("build/layout/$prefix$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val dp = { px: Float -> Math.round(px / density) }
        File("build/layout/layout.txt").appendText(
            "$prefix$name screen ${dp(bitmap.width.toFloat())}x${dp(bitmap.height.toFloat())} free ${dp(free.left)},${dp(free.top)},${dp(free.right)},${dp(free.bottom)} " +
                "share ${"%.2f".format(free.width() * free.height() / (bitmap.width * bitmap.height))} car $carAt sheet ${stand()}\n",
        )
    }

    private fun turn(turn: Turn?, metres: Double, then: Turn? = null, follow: String? = null) {
        driving.turn.value = turn?.let { NextTurn(it, metres, then, follow = follow) }
    }

    private val far = Turn(0.0, "Take the exit toward Oslo", "off ramp", "slight right", road = "E 6", toward = "Oslo")
    private val lanes = Turn(0.0, "Take exit 12 toward Oslo", "off ramp", "slight right", lanes = listOf(TurnLane(listOf("straight"), false), TurnLane(listOf("straight"), false), TurnLane(listOf("slight right"), true)), road = "E 18", toward = "Oslo", exitNumber = "12")
    private val left = Turn(0.0, "Turn left onto Storgata", "turn", "left", street = "Storgata")
    private val right = Turn(0.0, "Turn right onto Kirkeveien", "turn", "right", street = "Kirkeveien")

    private val gps get() = shadowOf(app.getSystemService(android.location.LocationManager::class.java))

    /** A position of the phone at [km] along the plan, then some seconds of the clock. */
    private fun goTo(km: Double, kmh: Float = 90f, seconds: Double = 6.0) {
        val here = at(km)
        for (provider in listOf("fused", "gps")) gps.simulateLocation(android.location.Location(provider).apply { latitude = here.lat; longitude = here.lon; accuracy = 5f; speed = kmh / 3.6f; bearing = 0f; time = System.currentTimeMillis(); elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos() })
        wait(seconds)
    }

    /** Each state of a real drive, without a demo, or only those in [only]. */
    private fun walk(only: Set<String>? = null, holeLeft: Int = 0, holeRight: Int = 0) {
        fun wanted(name: String) = only == null || name in only
        open(holeLeft, holeRight)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        driving.begin(plan, activity = null)
        // The drive opens while the car still stands, as after a tap on Start drive.
        goTo(2.9, 0f, 2.0)
        for (km in listOf(3.0, 4.0, 5.0)) goTo(km)
        if (wanted("far")) { turn(far, 9_000.0, follow = "E 6"); picture("1-far") }
        if (wanted("lanes")) { turn(lanes, 450.0); repeat(3) { page() }; picture("2-lanes") }
        if (wanted("then")) { turn(left, 180.0, then = right); repeat(3) { page() }; picture("3-then") }
        if (wanted("maps")) {
            turn(null, 0.0)
            driving.handOver(state.ahead.map { ahead -> plan.plan.stops[ahead.index].let { LatLon(it.lat, it.lon) } })
            repeat(2) { page() }
            picture("9-maps-leads")
            driving.handed.value = emptyList()
            repeat(2) { page() }
            picture("9b-maps-new-stops")
            driving.takeTurns()
        }
        if (wanted("offline")) {
            turn(far, 9_000.0, follow = "E 6")
            driving.offline.value = true
            picture("4-offline")
            driving.offline.value = false
        }
        if (only == null || setOf("charger", "arrived", "charging").any { it in only }) {
            turn(null, 0.0)
            for (km in listOf(15.0, 18.0, 19.0, 19.4)) goTo(km)
            assertTrue("${state.copy(plan = null)}", state.goal() != null)
            if (wanted("charger")) {
                // The sheet needs some frames for its new height.
                repeat(3) { page() }
                picture("5-charger")
                inSight("Others", "Skip")
            }
            if (wanted("charger")) {
                // As before the exit to a charger: the highest card, with lanes, the next turn and the charger below it.
                driving.turn.value = NextTurn(lanes, 50.0, right, toStopM = 300.0)
                repeat(3) { page() }
                picture("5b-charger-lanes")
                inSight("Others", "Skip")
                turn(null, 0.0)
            }
            repeat(60) { if (!state.atCharger) goTo(CHARGER_KM, 0f, 5.0) }
            assertTrue("${state.copy(plan = null)}", state.atCharger)
            if (wanted("arrived")) picture("6-arrived")
            if (wanted("charging")) {
                driving.dongle.show(LiveSample(System.currentTimeMillis() / 1000.0, 62.0, power = -48.0, isCharging = 1, isDcfc = 1, source = "obd"))
                wait(2.0)
                repeat(3) { page() }
                picture("7-charging")
                assertTrue("$prefix the charge page is there", stand() != "none")
            }
        }
        driving.end()
        wait(1.0)
        if (wanted("warning")) {
            driving.begin(plan, activity = null)
            goTo(2.9, 0f, 2.0)
            for (km in listOf(3.0, 4.0, 5.0)) goTo(km)
            // Much less battery than the plan has: the charger is out of reach.
            driving.live.type(8)
            repeat(20) { if (state.notice == null || state.seeking) goTo(5.5) }
            assertTrue("${state.copy(plan = null)}", state.notice != null)
            // The sheet of the question needs some frames in this test.
            repeat(3) { page() }
            picture("8-warning")
            // After Ignore an answer that comes waits behind a button.
            driving.live.ignore()
            val offer = Offer(plan, plan.plan.stops.filter { it.charger != null }, emptyList(), 0.0, Double.MAX_VALUE, 5_000.0, 0.0, NoticeKind.LOW_ARRIVAL)
            (driving.live.state as MutableStateFlow<DriveState>).update { it.copy(later = offer) }
            repeat(3) { page() }
            picture("8b-new-plan")
            inSight("New plan")
            driving.end()
            wait(1.0)
        }
    }

    @Test
    fun `landscape, every state`() { prefix = "land-914x411-"; walk() }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `a small phone in landscape`() { prefix = "land-640x360-"; walk(setOf("far", "lanes", "then", "charger", "charging", "warning")) }

    /** As the emulated phone, 1600 x 720 pixels with 320 dpi. */
    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun `a phone with a camera hole and bars in landscape`() { prefix = "land-800x360-bars-"; bars = true; walk(setOf("charger", "maps"), holeLeft = 65) }

    @Test @Config(qualifiers = "w930dp-h430dp-land-xhdpi")
    fun `a large phone in landscape`() { prefix = "land-930x430-"; walk(setOf("far", "charger")) }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi", fontScale = 2.0f)
    fun `the largest letters in landscape`() { prefix = "land-640x360-largest-"; walk(setOf("far", "lanes", "charger", "charging", "maps")) }

    @Test
    fun `a camera hole at the left`() { prefix = "land-914x411-hole-left-"; walk(setOf("far", "lanes"), holeLeft = 32) }

    @Test
    fun `a camera hole at the right`() { prefix = "land-914x411-hole-right-"; walk(setOf("far", "lanes"), holeRight = 32) }

    @Test @Config(qualifiers = "w411dp-h914dp-xhdpi")
    fun `portrait, every state`() { prefix = "port-411x914-"; walk() }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2.0f)
    fun `a small phone in portrait with the largest letters`() { prefix = "port-360x640-largest-"; walk(setOf("far", "lanes", "charger", "charging", "maps")) }

    /** The turn card grows while the car drives. Each frame that the driver sees has the buttons in their right places. */
    @Test @Config(qualifiers = "w360dp-h500dp-xhdpi", fontScale = 2.0f)
    fun `the buttons make room for a higher card in the same frame`() {
        prefix = "port-360x500-largest-"
        bars = true
        open()
        driving.begin(plan, activity = null)
        for (km in listOf(3.0, 4.0)) goTo(km)
        turn(far, 9_000.0, follow = "E 6")
        repeat(3) { page() }
        val far = buttonsClear("far")
        val higher = NextTurn(lanes, 450.0, right, toStopM = 700.0)
        val counts = listOf(higher, NextTurn(this.far, 9_000.0, null, follow = "E 6"), higher).mapIndexed { change, next ->
            driving.turn.value = next
            // The first page that is drawn, and then the one that stays.
            page()
            val first = buttonsClear("change $change")
            repeat(3) { page() }
            assertEquals("$prefix change $change, the first page and the last", buttonsClear("change $change, later"), first)
            first
        }
        assertTrue("a higher card leaves room for fewer buttons: $far, then $counts", counts[0] < far && counts[1] == far)
    }

    /** In landscape the sheet is below the turn card, and leaves it free on the first page that is drawn with a higher one. */
    @Test @Config(qualifiers = "w609dp-h274dp-land-420dpi", fontScale = 2.0f)
    fun `the sheet makes room for a higher card in the same frame`() {
        prefix = "land-609x274-largest-"
        bars = true
        open()
        driving.begin(plan, activity = null)
        for (km in listOf(3.0, 4.0)) goTo(km)
        fun named(name: String) = roots(activity.window.decorView).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }.first { name in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }.boundsInRoot
        for ((change, next) in listOf(NextTurn(far, 9_000.0, follow = "E 6"), NextTurn(lanes, 450.0), NextTurn(far, 9_000.0, follow = "E 6"), NextTurn(left, 180.0, right)).withIndex()) {
            driving.turn.value = next
            page()
            repeat(4) { later ->
                val card = named(next.turn!!.text)
                val sheet = named("Height of the panel")
                assertTrue("change $change, page $later: the sheet from ${sheet.top} lies on the card to ${card.bottom}", sheet.top >= card.bottom)
                page()
            }
        }
    }

    /** The sign after the end of the app stands on the map for some seconds, has no button, and goes by itself. */
    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun `a drive that went on says so for a moment`() {
        prefix = "port-360x640-"
        bars = true
        open()
        driving.begin(plan, activity = null)
        for (km in listOf(3.0, 4.0)) goTo(km)
        fun texts() = roots(activity.window.decorView).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
        turn(far, 9_000.0, follow = "E 6")
        repeat(3) { page() }
        driving.wentOn.value = true
        picture("10-went-on")
        assertTrue("${texts()}", "Drive goes on" in texts() && "OK" !in texts())
        wait(7.0)
        page()
        assertTrue("${texts()}", "Drive goes on" !in texts())
    }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun `a small phone in portrait`() { prefix = "port-360x640-"; bars = true; walk(setOf("far", "lanes", "then", "charger")) }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun `a narrow phone`() { prefix = "port-320x640-"; bars = true; walk(setOf("far", "lanes", "then", "charger")) }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi", fontScale = 2.0f)
    fun `a narrow phone with the largest letters`() { prefix = "port-320x640-largest-"; bars = true; walk(setOf("far", "lanes", "then", "charger")) }

    /** As the phone of the automatic walks, 720 x 1600 pixels with 420 dpi. */
    @Test @Config(qualifiers = "w274dp-h609dp-420dpi")
    fun `narrower than any phone`() { prefix = "port-274x609-"; bars = true; walk(setOf("far", "lanes", "then", "charger")) }

    /** As the automatic walk with the largest letters. The rows that have no room give way, and none is cut. */
    @Test @Config(qualifiers = "w609dp-h274dp-land-420dpi", fontScale = 2.0f)
    fun `lower than any phone, with the largest letters`() { prefix = "land-609x274-largest-"; bars = true; walk(setOf("far", "lanes", "then")) }

    /** The car has driven past its charger. The way back and the way on are equally large, in sight without a pull, and Skip ends it. */
    private fun passed() {
        open()
        // Too little for the 37 km that are left, or nobody needs the way back.
        driving.begin(roadPlan(chargerKm = CHARGER_KM.toInt(), endKm = 60, start = 23.0), activity = null)
        for (km in listOf(17.0, 18.0, 19.0, 19.5, 19.8, 20.1, 20.4, 20.8, 21.2, 21.6, 22.0, 22.5, 23.0)) goTo(km)
        assertTrue("${state.copy(plan = null)}", state.status?.passedChargeStop == 1 && state.asks)
        // The low battery is asked about first, and then the charger stands there.
        driving.live.ignore()
        turn(far, 9_000.0, follow = "E 6")
        repeat(3) { page() }
        picture("12-passed")
        inSight("Way back", "Skip")
        fun nodes(label: String) = roots(activity.window.decorView).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }.filter { one -> one.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        val (back, skip) = listOf("Way back", "Skip").map { nodes(it).single().size }
        assertTrue("equally large: $back and $skip", back.height == skip.height && kotlin.math.abs(back.width - skip.width) <= 1)
        nodes("Skip").single().config.getOrNull(SemanticsActions.OnClick)!!.action!!()
        repeat(3) { page() }
        assertTrue("no way back, and no question", nodes("Way back").isEmpty() && !state.asks && state.offer == null && state.status!!.passedChargeStop == null)
        for (km in listOf(24.0, 25.0, 26.0)) goTo(km)
        assertTrue("${state.copy(plan = null)}", state.status!!.passedChargeStop == null && !state.asks && state.ahead.single().index == 2)
        repeat(3) { page() }
        picture("13-skipped")
    }

    @Test @Config(qualifiers = "w411dp-h914dp-xhdpi")
    fun `a passed charger`() { prefix = "port-411x914-"; bars = true; passed() }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2.0f)
    fun `a passed charger with the largest letters`() { prefix = "port-360x640-largest-"; bars = true; passed() }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `a passed charger in landscape`() { prefix = "land-640x360-"; passed() }

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi", fontScale = 2.0f)
    fun `a passed charger in landscape with the largest letters`() { prefix = "land-800x360-largest-"; passed() }

    private fun nodes() = roots(activity.window.decorView).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }
    private fun SemanticsNode.words() = config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
    private fun SemanticsNode.whole() = kotlin.math.abs(boundsInRoot.height - size.height) <= 1 && size.height > 0

    /** The button of Google Maps with the text [says] is in sight, or after one tap on the handle of the sheet. True when nobody has to pull. */
    private fun mapsInReach(name: String, says: String = "Google Maps"): Boolean {
        repeat(3) { page() }
        picture("20-$name")
        fun button() = nodes().firstOrNull { it.words() == says }
        if (button()?.whole() == true) return true
        nodes().first { "Height of the panel" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }.config.getOrNull(SemanticsActions.OnClick)!!.action!!()
        repeat(4) { page() }
        picture("20-$name-up")
        assertTrue("$prefix$name: no whole \"$says\" in ${nodes().map { it.words() }.filter { it != "" }}", button()?.whole() == true)
        while (stand() != "low") { nodes().first { "Height of the panel" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }.config.getOrNull(SemanticsActions.OnClick)!!.action!!(); repeat(3) { page() } }
        return false
    }

    /** Every moment of a drive has the way to Google Maps, with at most one other tap. */
    private fun maps(inSight: Boolean, look: yabrp.android.Look = yabrp.android.Look.DARK) {
        open()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.model.setLook(look)
        driving.begin(plan, activity = null)
        app.model.openNavigation()
        mapsInReach("start-no-position")
        for (km in listOf(3.0, 4.0, 5.0)) goTo(km)
        turn(far, 9_000.0, follow = "E 6")
        assertEquals("$prefix in sight on the way", inSight, mapsInReach("on-the-way"))
        nodes().first { it.words() == "Google Maps" }.config.getOrNull(SemanticsActions.OnClick)!!.action!!()
        assertEquals("one tap hands over the stops that are left", 2, driving.handed.value!!.size)
        val sent = shadowOf(app).nextStartedActivity.data.toString()
        assertTrue(sent, "dir_action=navigate" in sent && "waypoints=" in sent)
        // One tap opens it from the card, and one more tap away the stops go there again.
        fun card(vararg says: String) = says.forEach { word -> assertTrue("$prefix $word", nodes().any { it.words() == word && it.whole() }) }
        repeat(3) { page() }
        card("Google Maps leads", "Open", "Use yabrp")
        mapsInReach("maps-leads", "Google Maps · again")
        driving.handed.value = emptyList()
        repeat(3) { page() }
        card("New stops", "Send", "Use yabrp")
        mapsInReach("new-stops", "Google Maps · new stops")
        driving.takeTurns()
        turn(null, 0.0)
        for (km in listOf(15.0, 18.0, 19.0, 19.4)) goTo(km)
        assertTrue(state.goal() != null)
        mapsInReach("near-charger")
        inSight("Others", "Skip")
        repeat(60) { if (!state.atCharger) goTo(CHARGER_KM, 0f, 5.0) }
        mapsInReach("at-charger")
        driving.end()
        wait(1.0)
        driving.begin(plan, activity = null)
        for (km in listOf(2.9, 3.0, 4.0, 5.0)) goTo(km)
        driving.live.type(8)
        repeat(20) { if (state.notice == null || state.seeking) goTo(5.5) }
        assertTrue(state.asks)
        // In landscape Accept and Ignore take the page, and after Ignore the button is in sight.
        if (activity.resources.displayMetrics.run { heightPixels > widthPixels }) mapsInReach("warning")
        driving.live.ignore()
        mapsInReach("after-ignore")
        // While the car moves there is only the drive.
        repeat(2) { goTo(5.5, 0f) }
        app.model.openPlan()
        repeat(3) { page() }
        assertEquals(yabrp.android.Screen.PLAN, app.model.state.value.screen)
        assertTrue("Share stays on the page of the plan", nodes().any { "Share" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() })
        picture("20-plan-page")
    }

    @Test @Config(qualifiers = "w411dp-h914dp-xhdpi")
    fun `Google Maps in every moment`() { prefix = "port-411x914-"; bars = true; maps(inSight = true) }

    @Test @Config(qualifiers = "w411dp-h914dp-xhdpi")
    fun `Google Maps in every moment by day`() { prefix = "port-411x914-light-"; bars = true; maps(inSight = true, yabrp.android.Look.LIGHT) }

    @Test @Config(qualifiers = "w411dp-h914dp-xhdpi", fontScale = 2.0f)
    fun `Google Maps in every moment with the largest letters`() { prefix = "port-411x914-largest-"; bars = true; maps(inSight = true) }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2.0f)
    fun `Google Maps in every moment on a small phone with the largest letters`() { prefix = "port-360x640-largest-"; bars = true; maps(inSight = false) }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `Google Maps in every moment in landscape`() { prefix = "land-640x360-"; maps(inSight = true) }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi", fontScale = 2.0f)
    fun `Google Maps in every moment in landscape with the largest letters`() { prefix = "land-640x360-largest-"; maps(inSight = true) }

    /** A speed camera 400 m ahead, on a road without a turn and with one far away. */
    private fun camera(look: yabrp.android.Look = yabrp.android.Look.DARK) {
        val place = at(7.0)
        val watched = plan.copy(plan = plan.plan.copy(cameras = listOf(yabrp.shared.plan.SpeedCamera(7_000.0, place.lat, place.lon))))
        open()
        app.model.setLook(look)
        app.model.setSpeedCameras(true)
        driving.begin(watched, activity = null)
        for (km in listOf(3.0, 4.0, 5.0, 6.0, 6.6)) goTo(km)
        turn(far, 9_000.0, follow = "E 6")
        repeat(3) { page() }
        assertTrue("${driving.camera.value}", driving.camera.value != null)
        picture("11-camera")
    }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun `a speed camera`() { prefix = "port-360x640-"; bars = true; camera() }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun `a speed camera by day`() { prefix = "port-360x640-light-"; bars = true; camera(yabrp.android.Look.LIGHT) }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 2.0f)
    fun `a speed camera with the largest letters`() { prefix = "port-360x640-largest-"; bars = true; camera() }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `a speed camera in landscape`() { prefix = "land-640x360-"; camera() }

    private companion object {
        const val CHARGER_KM = 20.0

        @BeforeClass
        @JvmStatic
        fun draw() {
            System.setProperty("robolectric.pixelCopyRenderMode", "hardware")
            File("build/layout").deleteRecursively()
        }
    }
}
