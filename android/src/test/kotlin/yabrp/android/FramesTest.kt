package yabrp.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.max

/**
 * The camera that follows the car, frame by frame at 60 Hz, as the map drew it before (a frame each 30 ms while the car glides) and as it
 * draws it now (only when the picture moves by a pixel). Both against the true place of the glide at each frame of the screen.
 */
class FramesTest {
    private class Result(val frames: Int, val worstPx: Double)

    /** A phone of 1080 × 2400 pixels at 420 dpi. */
    private val density = 2.625f
    private val corner = 1_315.0
    private val vsyncMs = 1000 / 60.0

    /** [kmh] for [seconds], a position every [everyS] s, turning by [turnDeg] at each one. The zoom starts at [zoomFrom] and goes to the one of the speed. */
    private fun drive(kmh: Double, everyS: Int, turnDeg: Double, zoomFrom: Double?, new: Boolean, seconds: Int = 60, jitterM: Double = 0.0): Result {
        val goal = followZoom(kmh to null)
        var zoom = zoomFrom ?: goal
        var drawn = 60.0 to 11.0
        var heading = 0.0
        var frames = 0
        var worst = 0.0
        var lastFrame = -1_000.0
        for (fix in 0 until seconds / everyS) {
            val metres = kmh / 3.6 * everyS + if (fix % 2 == 0) jitterM else -jitterM
            val next = drawn.first + metres * kotlin.math.cos(Math.toRadians(heading)) / 111_195.0 to drawn.second + metres * kotlin.math.sin(Math.toRadians(heading)) / 55_597.0
            val step = Step(drawn, next, heading, turnDeg)
            val startMs = fix * everyS * 1000.0
            val glideMs = minOf(1_000.0, everyS * 1000.0)
            if (new && shiftPx(drawn, next, zoom, turnDeg, ease(zoom, goal, glideMs) - zoom, density, corner) < MIN_SHIFT_PX) {
                drawn = next
                heading = step.heading(1.0)
                continue
            }
            var zoomAt = startMs - FRAME_STEP_MS / 2
            var t = startMs
            var shownPlace = drawn
            var shownHeading = heading
            var shownZoom = zoom
            while (t < startMs + everyS * 1000.0) {
                t += vsyncMs
                val part = minOf(1.0, (t - startMs) / glideMs)
                val place = step.place(part)
                val gliding = t - vsyncMs < startMs + glideMs
                if (gliding) {
                    val turned = (step.heading(part) - shownHeading + 540).mod(360.0) - 180
                    val draws = if (new) drawsFrame((t - lastFrame).toLong(), shiftPx(shownPlace, place, shownZoom, turned, ease(shownZoom, goal, t - zoomAt) - shownZoom, density, corner), part >= 1)
                    else part >= 1 || t - lastFrame >= FRAME_MS
                    if (draws) {
                        frames++
                        lastFrame = t
                        shownPlace = place
                        shownHeading = step.heading(part)
                        shownZoom = if (new) ease(shownZoom, goal, t - zoomAt) else shownZoom + (goal - shownZoom) * 0.04
                        zoomAt = t
                    }
                }
                // What the eye sees against where the camera would be with a frame at every refresh of the screen.
                val turned = (step.heading(part) - shownHeading + 540).mod(360.0) - 180
                worst = max(worst, shiftPx(shownPlace, place, shownZoom, turned, (if (gliding) ease(zoom, goal, t - startMs) else shownZoom) - shownZoom, density, corner))
            }
            drawn = next
            heading = shownHeading
            zoom = shownZoom
        }
        return Result(frames, worst)
    }

    @Test
    fun `fewer frames where the eye cannot tell, and never further from the true place than a pixel more`() {
        val table = StringBuilder("| Drive | Frames before | Frames now | Worst before, px | Worst now, px |\n|---|---|---|---|---|\n")
        val cases = listOf(
            "standing, a position each 5 s" to { new: Boolean -> drive(0.0, 5, 0.0, null, new) },
            "standing, GPS wanders 2 m" to { new: Boolean -> drive(0.0, 5, 0.0, null, new, jitterM = 2.0) },
            "3 km/h, jam" to { new: Boolean -> drive(3.0, 5, 0.0, null, new) },
            "10 km/h" to { new: Boolean -> drive(10.0, 5, 0.0, null, new) },
            "30 km/h" to { new: Boolean -> drive(30.0, 5, 0.0, null, new) },
            "50 km/h, a position each second" to { new: Boolean -> drive(50.0, 1, 0.0, null, new) },
            "80 km/h" to { new: Boolean -> drive(80.0, 5, 0.0, null, new) },
            "110 km/h" to { new: Boolean -> drive(110.0, 5, 0.0, null, new) },
            "130 km/h, a position each second" to { new: Boolean -> drive(130.0, 1, 0.0, null, new) },
            "30 km/h, turning 20° at each position" to { new: Boolean -> drive(30.0, 5, 20.0, null, new) },
            "110 km/h after 50 km/h, the zoom goes out" to { new: Boolean -> drive(110.0, 5, 0.0, followZoom(50.0 to null), new) },
        )
        for ((name, run) in cases) {
            val (before, now) = run(false) to run(true)
            table.append("| $name | ${before.frames} | ${now.frames} | ${"%.2f".format(before.worstPx)} | ${"%.2f".format(now.worstPx)} |\n")
            assertTrue("$name: ${now.frames} frames, before ${before.frames}", now.frames <= before.frames)
            assertTrue("$name: ${now.worstPx} px from the true place, before ${before.worstPx}", now.worstPx <= max(before.worstPx, MIN_SHIFT_PX) + 1e-9)
        }
        File("build").mkdirs()
        File("build/frames.md").writeText(table.toString())
        println(table)
        assertEquals(0, drive(0.0, 5, 0.0, null, true).frames)
    }
}
