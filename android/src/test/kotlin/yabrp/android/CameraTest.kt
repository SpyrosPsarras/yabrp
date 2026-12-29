package yabrp.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How the camera looks at the road while it follows the car. */
class CameraTest {
    @Test
    fun `faster, the map tilts more, but the top of the map stays well below the horizon`() {
        // A phone of 914 dp in portrait, with 625 dp free and the car low in it.
        val portrait = (0..3).map { followTilt(it, 625 * 0.82, 914.0) }
        assertEquals(listOf(50.0, 52.0, 54.0), portrait.take(3))
        assertTrue("${portrait[3]}", portrait[3] in 54.0..55.0)
        // In landscape the free part is as high as the map, so the tilt has its limit.
        val landscape = followTilt(3, 411 * 0.82, 411.0)
        assertTrue("$landscape", landscape in 40.0..50.0)
        assertEquals(90 - 15.0, landscape + Math.toDegrees(kotlin.math.atan(411 * 0.82 / (411.0 / 2 / kotlin.math.tan(Math.toRadians(36.87 / 2))))), 0.01)
    }
}
