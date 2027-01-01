package yabrp.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A car that stands with the screen on draws no frames (docs/development.md). The walk "maps" found a car that stood near a charger with
 * GPS 18 m beside the road: with each position the arrow moved by a fraction of a pixel, each such step was the "last frame" of a movement,
 * and MapLibre drew some frames more after each (docs/measuring.md, F12).
 */
class StandingFramesTest {
    @Test
    fun `while the car stands the last frame comes only for a shift that the eye can see`() {
        assertTrue(drawsFrame(0, LAST_SHIFT_PX, true, stands = true))
        assertFalse(drawsFrame(0, LAST_SHIFT_PX / 10, true, stands = true))
        assertFalse(drawsFrame(0, 0.0, true, stands = true))
    }

    @Test
    fun `while the car moves the arrow still comes to rest exactly where its glide ends`() {
        assertTrue(drawsFrame(0, LAST_SHIFT_PX / 10, true))
        assertFalse(drawsFrame(0, 0.0, true))
    }
}
