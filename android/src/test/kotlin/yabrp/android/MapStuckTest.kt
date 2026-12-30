package yabrp.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** What keeps the map from standing still, as far as it goes without MapLibre. */
class MapStuckTest {
    /** The images of a style, by name. As in MapLibre, another image under a name that is there breaks the map. */
    private val style = mutableMapOf<String, Pin>()
    private var added = 0

    private fun look(pin: Pin) = pin.copy(lat = 0.0, lon = 0.0)
    private fun pin(text: String, lat: Double = 60.0, charge: Boolean = false) = Pin(lat, 10.0, 1, text, "Exampletown", charge = charge)

    private fun PinImages.scene(pins: List<Pin>, dark: Boolean = true): List<String> {
        val names = show(pins, dark, { name, pin ->
            assertFalse("$name is there already", name in style)
            style[name] = pin
            added++
        }, { name -> assertTrue("$name is not there", style.remove(name) != null) })
        assertEquals("each label shows its own image", pins.map(::look), names.map { look(style.getValue(it)) })
        return names
    }

    @Test
    fun `a label with another text has another name, and one that only moves keeps its image`() {
        val images = PinImages()
        val before = images.scene(listOf(pin("80%"), pin("47%")))
        assertEquals(before.reversed(), images.scene(listOf(pin("47%", lat = 61.0), pin("80%", lat = 62.0))))
        assertEquals(2, added)
        images.scene(listOf(pin("100% and more")))
        assertEquals(3, added)
        assertTrue("the light look has its own", images.scene(listOf(pin("80%")), dark = false).single() !in before)
    }

    @Test
    fun `two equal labels share one image`() {
        PinImages().scene(listOf(pin("2 min", 60.0), pin("2 min", 61.0)))
        assertEquals(1, added)
    }

    @Test
    fun `a long drive keeps a bounded number of images, and all that a large scene needs`() {
        val images = PinImages(most = 20)
        val random = Random(1)
        repeat(5_000) { images.scene(List(random.nextInt(0, 8)) { pin("${random.nextInt(0, 100)}%", charge = random.nextBoolean()) }); assertTrue(style.size <= 20) }
        images.scene(List(50) { pin("$it kW") })
        assertEquals(50, style.size)
        images.scene(listOf(pin("1%")))
        assertEquals(20, style.size)
    }

    @Test
    fun `a new style gets its images again`() {
        val images = PinImages()
        images.scene(listOf(pin("80%")))
        style.clear()
        images.clear()
        images.scene(listOf(pin("80%")))
        assertEquals(2, added)
    }

    @Test
    fun `a map that draws nothing while the car moves is stuck, once`() {
        val watch = FrameWatch()
        assertEquals(listOf(5_000L), (0L..60_000L step 100).filter { watch.stuck(it) })
        watch.drew()
        assertEquals("and again after it drew", listOf(75_000L), (70_000L..90_000L step 100).filter { watch.stuck(it) })
    }

    @Test
    fun `a map that draws, a car that stands and a hidden map are not stuck`() {
        val watch = FrameWatch()
        for (now in 0L..60_000L step 100) {
            assertFalse(watch.stuck(now))
            if (now % 2_000 == 0L) watch.drew()
        }
        watch.drew()
        // A red light: no step for a minute, and then one.
        assertFalse(watch.stuck(120_000))
        watch.rest()
        assertFalse("seen again after an hour", watch.stuck(3_720_000))
    }
}
