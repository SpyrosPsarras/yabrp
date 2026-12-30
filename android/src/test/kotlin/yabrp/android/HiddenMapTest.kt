package yabrp.android

import android.content.ComponentName
import android.content.Context
import android.graphics.Rect
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The phone's map is told when nobody sees it: screen off, another app in front, a page over all of it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = TestApp::class)
class HiddenMapTest {
    @get:Rule(order = 0) val empty = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }
    @get:Rule(order = 1) val app = createAndroidComposeRule<ComponentActivity>()

    /** What the map was told, in order. */
    private val told = mutableListOf<Boolean>()
    private var closed = false
    private val map = object : KeylessMap {
        override val view: View by lazy { View(app.activity) }
        override var onNote: (String?) -> Unit = {}
        override var onTap: ((Int) -> Unit)? = null
        override var onLongPress: ((Double, Double) -> Unit)? = null
        override var onDrag: ((Pair<Double, Double>, Pair<Double, Double>) -> Unit)? = null
        override var northUp = false
        override var pace: Pair<Double, Double?>? = null
        override var onMove: () -> Unit = {}
        override fun show(scene: Scene, dark: Boolean) = Unit
        override fun cover(sides: Rect) = Unit
        override fun fit(points: List<Pair<Double, Double>>) = Unit
        override fun car(position: yabrp.android.drive.Fix?, follow: Boolean) = Unit
        override fun pan(dx: Float, dy: Float) = Unit
        override fun zoom(factor: Float, x: Float, y: Float) = Unit
        override fun tap(x: Float, y: Float) = Unit
        override fun seen(on: Boolean) { if (told.lastOrNull() != on) told += on }
        override fun close() { closed = true }
    }

    @Before fun fake() { keylessMaps = { _: MapKind, _: Context, _: Float, _: Boolean -> map } }
    @After fun real() { keylessMaps = ::keylessMap }

    private var hidden by mutableStateOf(false)
    private var there by mutableStateOf(true)

    private fun seen(): Boolean {
        app.waitForIdle()
        return told.last()
    }

    @Test
    fun `a map that nobody sees is told so, and is seen again at once`() {
        app.setContent { if (there) TripMap(Scene(), MapKey.NONE, Rect(), 0, Modifier.fillMaxSize(), 59.9 to 10.7, null, MapKind.OSM, follow = true, hidden = hidden) }
        assertTrue(seen())
        // The screen goes off, or another app comes in front.
        app.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertFalse(seen())
        app.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        assertTrue(seen())
        // A page over all of it.
        hidden = true
        assertFalse(seen())
        hidden = false
        assertTrue(seen())
        there = false
        app.waitForIdle()
        assertEquals(listOf(true, false, true, false, true, false), told)
        assertTrue(closed)
    }

    @Test
    fun `nothing moves while nobody sees the map, whoever starts it`() {
        val main = shadowOf(android.os.Looper.getMainLooper())
        var frames = 0
        var moves = true
        app.runOnUiThread {
            // A screen with 60 frames a second. The one of the test has no time between two of them.
            val screen = android.os.Handler(android.os.Looper.getMainLooper())
            var waiting: Runnable? = null
            val loop = FrameLoop({ call -> waiting = Runnable { call.doFrame(0) }.also { screen.postDelayed(it, 16) } }, { waiting?.let(screen::removeCallbacks) }) { frames++; moves }
            loop.start()
            loop.start()
            main.idleFor(java.time.Duration.ofMillis(200))
            assertTrue("$frames", frames in 5..20)
            loop.seen = false
            frames = 0
            // A new speed or a new distance to the turn wants another zoom.
            loop.start()
            main.idleFor(java.time.Duration.ofMillis(200))
            assertEquals(0, frames)
            loop.seen = true
            main.idleFor(java.time.Duration.ofMillis(200))
            assertEquals("seen again it waits for its first call", 0, frames)
            loop.start()
            main.idleFor(java.time.Duration.ofMillis(200))
            assertTrue("$frames", frames in 5..20)
            moves = false
            main.idleFor(java.time.Duration.ofMillis(50))
            frames = 0
            main.idleFor(java.time.Duration.ofMillis(200))
            assertEquals("nothing moves any more", 0, frames)
        }
    }

    @Test
    fun `only a page over the whole width hides the map`() {
        val pages = PageStack()
        assertFalse(pages.hidesAll(390))
        pages.open(Page.SETTINGS)
        assertTrue(pages.hidesAll(390))
        assertFalse(pages.hidesAll(800))
        pages.open(Page.OPTIONS)
        assertFalse(pages.hidesAll(390))
    }
}
