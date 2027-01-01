package yabrp.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.drive.Fix
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import kotlin.math.cos

/**
 * A car that stops beside the road, at a charger for one, 18 m from the arrow on the road (the walks "maps" and "maps-land"). Once the
 * arrow has come to rest, a new position at the same place is no reason to move it: it would creep by a fraction of a pixel with each one,
 * and now and then that is a frame, with some frames of MapLibre after it.
 */
class GlideStandsTest {
    private val origin = LatLon(60.0, 11.0)
    private fun place(east: Double, north: Double) = LatLon(origin.lat + north / 111_195.0, origin.lon + east / (111_195.0 * cos(Math.toRadians(origin.lat))))

    @Test
    fun `beside the road the arrow stays where it came to rest, and asks for no frame`() {
        val glide = Glide().apply { road((-20..40).map { place(0.0, it * 50.0).let { p -> p.lat to p.lon } }) }
        var looping = false
        var rested: LatLon? = null
        var t = 0.0
        while (t < 70_000) {
            val now = t.toLong()
            if (now % 1000 < 17) {
                val s = now / 1000
                if (s < 10) place(0.0, s * 11.0).let { glide.fix(now, Fix(it.lat, it.lon, speedMps = 11.0, headingDeg = 0.0)) }
                else place(18.0 + if (s % 2 == 0L) 2.0 else -2.0, 104.0).let { glide.fix(now, Fix(it.lat, it.lon, speedMps = 0.0)) }
                if (s >= 20) assertTrue("a position at ${s}s starts frames again", glide.still)
                looping = looping || !glide.still
            }
            if (looping) {
                val at = glide.at(now)!!
                looping = !glide.still
                if (now > 20_000) rested?.let { assertEquals("the arrow moved at ${now}ms", 0.0, distanceM(it, at), 0.001) } ?: run { rested = at }
            }
            t += 1000 / 60.0
        }
    }

    @Test
    fun `a car that drives off again moves the arrow at once`() {
        val glide = Glide().apply { road((-20..40).map { place(0.0, it * 50.0).let { p -> p.lat to p.lon } }) }
        var now = 0L
        for (s in 0 until 30) {
            now = s * 1000L
            val fix = if (s < 10) place(0.0, s * 11.0).let { Fix(it.lat, it.lon, speedMps = 11.0, headingDeg = 0.0) } else place(18.0, 104.0).let { Fix(it.lat, it.lon, speedMps = 0.0) }
            glide.fix(now, fix)
            repeat(60) { glide.at(now + it * 17L) }
        }
        val rest = glide.at(now + 1_000)!!
        place(0.0, 130.0).let { glide.fix(now + 2_000, Fix(it.lat, it.lon, speedMps = 8.0, headingDeg = 0.0)) }
        var moved = 0.0
        repeat(60) { moved = distanceM(rest, glide.at(now + 2_000 + it * 17L)!!) }
        assertTrue("the arrow moved only $moved m in a second", moved > 3)
    }
}
