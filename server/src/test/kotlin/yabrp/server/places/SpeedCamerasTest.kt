package yabrp.server.places

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import yabrp.server.files.FileStore
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStatus
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.cos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SpeedCamerasTest {
    @TempDir
    lateinit var dir: Path

    private val perLat = 6_371_000 * PI / 180

    /** 2 km to the north, from a place in [country]. */
    private fun road(from: LatLon) = listOf(from, LatLon(from.lat + 1_000 / perLat, from.lon), LatLon(from.lat + 2_000 / perLat, from.lon))
    private fun east(at: LatLon, m: Double) = LatLon(at.lat, at.lon + m / perLat / cos(at.lat / 180 * PI))
    private fun north(at: LatLon, m: Double) = LatLon(at.lat + m / perLat, at.lon)

    private var stores = 0
    private fun cameras(country: String, vararg places: OsmPlace) =
        SpeedCameras(FileStore(dir.resolve("${stores++}"), listOf(PLACE_FILES)).apply { publish(PLACE_FILES, country, writePlaces(country, places.toList())) })

    private fun camera(at: LatLon, heading: Int? = null, direction: String? = null) = OsmPlace(PlaceKind.SPEED_CAMERA, at.lat, at.lon, direction = direction, heading = heading)

    private val norway = LatLon(60.4, 11.0)

    @Test
    fun `a camera beside the road counts when it measures the cars of this way`() {
        val beside = east(north(norway, 700.0), 15.0)
        val found = cameras("NO", camera(beside, heading = 10)).on(road(norway)).single()
        assertEquals(700.0, found.lineM, 1.0)
        assertEquals(beside.lat, found.lat, 1e-5)
        assertEquals(emptyList(), cameras("NO", camera(beside, heading = 180)).on(road(norway)), "the other way")
        assertEquals(emptyList(), cameras("NO", camera(east(north(norway, 700.0), 40.0), heading = 0)).on(road(norway)), "another road")
        assertEquals(emptyList(), cameras("NO", camera(beside)).on(road(norway)), "nobody knows its way")
    }

    @Test
    fun `without a relation the camera looks at the cars that come`() {
        val at = north(norway, 1_000.0)
        assertEquals(1, cameras("NO", camera(at, direction = "180")).on(road(norway)).size)
        assertEquals(0, cameras("NO", camera(at, direction = "0")).on(road(norway)).size)
        assertEquals(0, cameras("NO", camera(at, direction = "forward")).on(road(norway)).size)
        assertEquals(1, cameras("NO", camera(at, heading = 0, direction = "0")).on(road(norway)).size, "the relation knows better")
    }

    @Test
    fun `a road that comes back passes the camera twice`() {
        val at = north(norway, 1_000.0)
        val there = road(norway)
        val loop = there + listOf(east(there.last(), 300.0), east(norway, 300.0), norway) + there
        assertEquals(2, cameras("NO", camera(at, heading = 0)).on(loop).size)
    }

    @Test
    fun `only where the law allows a warning, and not near a border of another country`() {
        val frankfurt = LatLon(50.1, 8.6)
        assertEquals(emptyList(), cameras("DE", camera(north(frankfurt, 500.0), heading = 0)).on(road(frankfurt)))
        val sweden = LatLon(59.3, 18.0)
        assertEquals(1, cameras("SE", camera(north(sweden, 500.0), heading = 0)).on(road(sweden)).size)
        // Haparanda, 1 km from Finland.
        val haparanda = LatLon(65.835, 24.12)
        assertEquals(emptyList(), cameras("SE", camera(north(haparanda, 500.0), heading = 0)).on(road(haparanda)))
    }

    @Test
    fun `a plan gets them with the credit, and only with the setting of the self-hoster`() = runBlocking {
        val plan = Plan(PlanStatus.OK, polyline = encodePolyline(road(norway)), sources = listOf("roads"))
        val added = cameras("NO", camera(north(norway, 500.0), heading = 0)).addTo(plan)
        assertEquals(1, added.cameras.size)
        assertEquals(listOf("roads", SpeedCameras.CREDIT), added.sources)
        assertEquals(plan, cameras("NO", camera(north(norway, 500.0), heading = 180)).addTo(plan), "none, no credit")
        val files = FileStore(dir.resolve("env"), listOf(PLACE_FILES))
        assertNull(speedCameras(emptyMap(), files))
        assertNull(speedCameras(mapOf("YABRP_SPEED_CAMERAS" to "0"), files))
        assertNotNull(speedCameras(mapOf("YABRP_SPEED_CAMERAS" to "1"), files))
    }

    /** Here the drawn border of Russia is 5.5 km from the real one, the most of all borders on land of Norway and Sweden. */
    @Test
    fun `where the drawn border is most wrong, a camera at the real one is left out`() {
        val real = LatLon(69.4231549, 29.8526938)
        assertEquals("NO", yabrp.server.chargers.Borders.at(real))
        assertEquals(emptyList(), cameras("NO", camera(north(real, 500.0), heading = 0)).on(road(real)))
    }
}
