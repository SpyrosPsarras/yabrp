package yabrp.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.floor

class MapThriftTest {
    @Test
    fun `less data comes above 85 km h and goes below 75, and a speed around 80 does not switch it`() {
        var on = false
        val seen = listOf(60.0, 84.0, 86.0, 80.0, 76.0, 75.0, 74.0, 80.0, 84.9, 85.1).map { kmh -> lessData(kmh, on).also { on = it } }
        assertEquals(listOf(false, false, true, true, true, true, false, false, false, true), seen)
    }

    @Test
    fun `the road zooms of speed take tiles of z13, the zooms of a turn keep theirs`() {
        // MapLibre takes the tiles of floor(zoom + shift).
        for (zoom in listOf(14.0, 14.1, 14.5, 14.8, 14.99)) assertEquals("zoom $zoom", 13.0, floor(zoom + tileShift(true, zoom)), 0.0)
        for (zoom in listOf(15.0, 15.5, 16.2, 16.6, 13.5)) assertEquals("zoom $zoom", 0.0, tileShift(true, zoom), 0.0)
        assertEquals(0.0, tileShift(false, 14.1), 0.0)
        // Only a little below 14, so that the view loses no more than one level.
        assertTrue(14.1 + tileShift(true, 14.1) > 13.89)
    }

    @Test
    fun `20 frames a second only on a straight road without a turn within 500 m`() {
        assertTrue(calm(null, 0.1))
        assertTrue(calm(800.0, 0.0))
        assertFalse(calm(400.0, 0.0))
        assertFalse(calm(null, 2.0))
        assertTrue(drawsFrame(50, 3.0, false, CALM_FRAME_MS))
        assertFalse(drawsFrame(40, 3.0, false, CALM_FRAME_MS))
        assertTrue(drawsFrame(40, 3.0, false))
    }

    @Test
    fun `both are off unless a comparison or a release turns them on`() {
        assertFalse(MapThrift.lessData)
        assertFalse(MapThrift.calmFrames)
    }
}
