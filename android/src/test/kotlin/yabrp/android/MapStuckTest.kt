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

    /** As maplibre-native#4968: an image that is added again goes to its place in the last layout, and a frame fails when it has another size there. */
    private class Atlas {
        private val sizes = mutableMapOf<String, Int>()
        private var layout = mapOf<String, Int>()
        private val again = mutableSetOf<String>()

        fun add(name: String, size: Int) { if (sizes.put(name, size) == size) again += name else again -= name }
        fun remove(name: String) { sizes -= name; again -= name }

        /** False when it fails. Then there is no new layout either. */
        fun frame(): Boolean {
            if (again.any { layout[it] != null && layout[it] != sizes[it] }) return false
            layout = sizes.toMap()
            again.clear()
            return true
        }
    }

    /** The drive is on the map. The map is hidden, the labels change, it is seen again, and the next scene comes before a frame. */
    private fun backFromSettings(show: (List<Pin>, Atlas) -> Unit): List<Boolean> {
        val atlas = Atlas()
        show(listOf(pin("9%"), pin("47%")), atlas)
        val before = atlas.frame()
        val changed = listOf(pin("100%"), pin("2 min"))
        show(changed, atlas)
        show(changed, atlas)
        return listOf(before, atlas.frame(), atlas.frame())
    }

    @Test
    fun `labels that changed while the map was hidden do not stop it`() {
        assertEquals("with the names of version 9 it stops for good", listOf(true, false, false), backFromSettings { pins, atlas -> pins.forEachIndexed { i, pin -> atlas.add("pin$i", pin.text.length) } })
        val images = PinImages()
        assertEquals(listOf(true, true, true), backFromSettings { pins, atlas -> images.show(pins, true, { name, pin -> atlas.add(name, pin.text.length) }, atlas::remove) })
    }

    private fun FrameWatch.reloads(times: LongProgression) = times.filter { stuck(it) }

    @Test
    fun `a map that draws nothing while the car moves loads its style again, and never in a loop`() {
        val watch = FrameWatch()
        assertEquals(listOf(5_000L, 65_000L, 125_000L), watch.reloads(0L..130_000L step 100))
        val broken = FrameWatch()
        // It draws one frame after the style loaded, and stops again.
        assertEquals(listOf(5_000L, 65_000L, 125_000L), (0L..130_000L step 100).filter { now -> broken.stuck(now).also { if (it) broken.rest() } })
    }

    @Test
    fun `a map that draws, a car that stands and a hidden map are not stuck`() {
        val watch = FrameWatch()
        for (now in 0L..60_000L step 100) {
            assertFalse(watch.stuck(now))
            if (now % 2_000 == 0L) watch.rest()
        }
        // A red light: no step for a minute, and then some.
        assertEquals(emptyList<Long>(), watch.reloads(120_000L..124_900L step 100))
        watch.rest()
        assertEquals("seen again after an hour", emptyList<Long>(), watch.reloads(3_720_000L..3_724_900L step 100))
        // Steps so rare that each one can be the first after a stop.
        assertEquals(emptyList<Long>(), FrameWatch().reloads(0L..60_000L step 1_500))
    }
}
