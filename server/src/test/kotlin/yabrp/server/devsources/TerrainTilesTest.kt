package yabrp.server.devsources

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import yabrp.server.planner.LatLon
import yabrp.server.planner.SourceException
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO
import kotlin.io.path.fileSize
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.tan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Tiles are made up: every pixel holds a height that follows from its place on the map. */
class TerrainTilesTest {
    @TempDir
    lateinit var dir: Path

    private val asked = CopyOnWriteArrayList<String>()
    private var failures = 0
    private val oslo = LatLon(59.9111, 10.7528)

    /** Pixels of the whole map at zoom 11, counted from the middle of the first one. */
    private fun x(place: LatLon) = (place.lon + 180) / 360 * 2048 * 256 - 0.5

    private fun y(place: LatLon) = (1 - asinh(tan(place.lat * PI / 180)) / PI) / 2 * 2048 * 256 - 0.5

    private fun tile(path: String, height: (Int, Int) -> Double): ByteArray {
        val (tileX, tileY) = path.removeSuffix(".png").split("/").takeLast(2).map { it.toInt() }
        val image = BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 256) for (y in 0 until 256) image.setRGB(x, y, ((height(tileX * 256 + x, tileY * 256 + y) + 32768) * 256).toInt())
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private fun source(limit: Long = 1_000_000_000, height: (Int, Int) -> Double = { x, y -> x % 1000 + (y % 1000) * 2.0 }) = TerrainTiles(
        HttpClient(MockEngine { request ->
            asked += request.url.toString()
            if (failures-- > 0) respond("busy", HttpStatusCode.ServiceUnavailable) else respond(tile(request.url.encodedPath, height))
        }),
        dir, limit,
    )

    private fun heights(source: TerrainTiles, vararg places: LatLon) = runBlocking { source.elevations(places.toList()) }

    @Test
    fun `a height is read between the four pixels around the place`() {
        val expected = x(oslo) % 1000 + (y(oslo) % 1000) * 2
        assertEquals(expected, heights(source(), oslo).single(), 0.02)
        assertEquals("https://s3.amazonaws.com/elevation-tiles-prod/terrarium/11/1085/595.png", asked.single())
    }

    @Test
    fun `it works across the edge of a tile`() {
        val edge = LatLon(oslo.lat, 1085.0 / 2048 * 360 - 180)
        val expected = x(edge) % 1000 + (y(edge) % 1000) * 2
        assertEquals(expected, heights(source(), edge).single(), 0.02)
        assertEquals(2, asked.size)
    }

    @Test
    fun `a road asks for each tile once, in order, and never again`() {
        val road = List(300) { LatLon(59.9 + it * 0.002, 10.75) }
        val first = heights(source(), *road.toTypedArray())
        val tiles = asked.size
        assertEquals(tiles, asked.distinct().size)
        assertTrue(tiles in 6..12, "$tiles")
        road.zip(first).forEach { (place, height) -> assertEquals(x(place) % 1000 + (y(place) % 1000) * 2, height, 0.02) }
        assertEquals(first, heights(source(), *road.toTypedArray()))
        assertEquals(tiles, asked.size)
    }

    @Test
    fun `the sea floor is not a road, and land below the sea stays`() {
        assertEquals(0.0, heights(source { _, _ -> -300.0 }, oslo).single())
        dir.listDirectoryEntries().forEach(Files::delete)
        assertEquals(-6.0, heights(source { _, _ -> -6.0 }, oslo).single(), 0.01)
    }

    @Test
    fun `one failure is tried again, more are an error that names the source`() {
        failures = 1
        heights(source(), oslo)
        dir.listDirectoryEntries().forEach(Files::delete)
        failures = 9
        assertEquals("SOURCE_UNAVAILABLE", assertFailsWith<SourceException> { heights(source(), oslo) }.code)
        assertTrue(dir.listDirectoryEntries().isEmpty())
    }

    @Test
    fun `the credit names every provider that the tiles ask for`() {
        val credit = source().credit
        val providers = listOf(
            "Mapzen", "ArcticDEM", "1043681, 1559691, and 1542736", "© Commonwealth of Australia (Geoscience Australia) 2017", "© offene Daten Österreichs",
            "Open Government Licence - Canada", "EU-DEM", "ETOPO1", "INEGI, Continental relief, 2016", "Land Information New Zealand", "© Kartverket",
            "© Environment Agency", "3DEP", "GMTED2010", "SRTM",
        )
        assertEquals(emptyList(), providers.filter { it !in credit })
    }

    @Test
    fun `a damaged file is loaded again`() {
        val good = heights(source(), oslo)
        dir.listDirectoryEntries().single().writeText("half a file")
        assertEquals(good, heights(source(), oslo))
    }

    @Test
    fun `the folder stays below its limit and loses what was not used for longest`() {
        val places = List(4) { LatLon(oslo.lat, oslo.lon + it) }
        places.take(3).forEach { heights(source { _, _ -> 5.0 }, it) }
        val names = asked.map { "11-" + it.substringAfter("/11/").replace("/", "-") }
        names.forEachIndexed { i, name -> Files.setLastModifiedTime(dir.resolve(name), FileTime.fromMillis(1_000_000L * (i + 1))) }
        // Using the oldest one keeps it.
        heights(source(), places[0])
        val size = dir.listDirectoryEntries().maxOf { it.fileSize() }
        heights(source(limit = size * 3 + size / 2) { _, _ -> 5.0 }, places[3])
        assertEquals(setOf(names[0], names[2], "11-" + asked.last().substringAfter("/11/").replace("/", "-")), dir.listDirectoryEntries().map { it.name }.toSet())
    }
}
