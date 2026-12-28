package yabrp.server.places

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Path
import java.util.zip.Deflater
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The map is made up here, in the format of the OpenStreetMap wiki. */
class ImportPlacesTest {
    @TempDir
    lateinit var dir: Path

    // ---- A small writer of the format

    private class Out(val bytes: ByteArrayOutputStream = ByteArrayOutputStream()) {
        fun varint(value: Long) = apply { var v = value; while (v and 0x7fL.inv() != 0L) { bytes.write((v.toInt() and 0x7f) or 0x80); v = v ushr 7 }; bytes.write(v.toInt()) }
        fun signed(value: Long) = varint((value shl 1) xor (value shr 63))
        fun field(number: Int, value: Long) = varint(number * 8L).varint(value)
        fun field(number: Int, value: ByteArray) = apply { varint(number * 8L + 2).varint(value.size.toLong()); bytes.write(value) }
        fun done(): ByteArray = bytes.toByteArray()
    }

    private val words = mutableListOf("")
    private fun word(text: String) = (words.indexOf(text).takeIf { it >= 0 } ?: words.size.also { words += text }).toLong()
    private fun packed(values: List<Long>, signed: Boolean = false) = Out().apply { values.forEach { if (signed) signed(it) else varint(it) } }.done()
    private fun List<Long>.steps() = mapIndexed { i, it -> it - (getOrNull(i - 1) ?: 0) }

    private class Node(val id: Long, val lat: Double, val lon: Double, vararg val tags: Pair<String, String>)

    private fun dense(vararg nodes: Node) = Out().field(2, Out()
        .field(1, packed(nodes.map { it.id }.steps(), true)).field(8, packed(nodes.map { Math.round(it.lat * 1e7) }.steps(), true)).field(9, packed(nodes.map { Math.round(it.lon * 1e7) }.steps(), true))
        .field(10, packed(nodes.flatMap { node -> node.tags.flatMap { listOf(word(it.first), word(it.second)) } + 0L })).done()).done()

    private fun way(id: Long, corners: List<Long>, vararg tags: Pair<String, String>) = Out().field(3, Out().field(1, id)
        .field(2, packed(tags.map { word(it.first) })).field(3, packed(tags.map { word(it.second) })).field(8, packed(corners.steps(), true)).done()).done()

    private fun blob(type: String, content: ByteArray): ByteArray {
        val zlib = Deflater().run { setInput(content); finish(); ByteArray(content.size + 100).let { it.copyOf(deflate(it)) } }
        val blob = Out().field(2, content.size.toLong()).field(3, zlib).done()
        val head = Out().field(1, type.toByteArray()).field(3, blob.size.toLong()).done()
        return ByteBuffer.allocate(4).putInt(head.size).array() + head + blob
    }

    private fun map(vararg groups: ByteArray) = blob("OSMHeader", Out().field(4, "DenseNodes".toByteArray()).done()) + groups.map { group ->
        blob("OSMData", Out().field(1, Out().apply { words.forEach { field(1, it.toByteArray()) } }.done()).field(2, group).done())
    }.reduce(ByteArray::plus)

    private val norway = map(
        dense(
            Node(10, 60.5, 10.25, "amenity" to "toilets"), Node(12, 60.6, 10.3), Node(13, -33.5, -70.25, "amenity" to "restaurant", "name" to "Kafé Å", "toilets" to "yes"),
            Node(20, 61.0, 10.0, "highway" to "speed_camera", "maxspeed" to "80", "direction" to "forward"), Node(21, 61.0, 10.0, "amenity" to "toilets", "access" to "private"),
        ),
        way(7, listOf(12, 10, 12), "tourism" to "hotel", "name" to "Test Hotel", "building" to "yes"), way(8, listOf(99, 10), "amenity" to "cafe"),
    )
    private val places = listOf(
        OsmPlace("node/10", PlaceKind.TOILETS, null, 60.5, 10.25), OsmPlace("node/13", PlaceKind.RESTAURANT, "Kafé Å", -33.5, -70.25), OsmPlace("node/13", PlaceKind.TOILETS, "Kafé Å", -33.5, -70.25),
        OsmPlace("node/20", PlaceKind.SPEED_CAMERA, null, 61.0, 10.0, "80", "forward"), OsmPlace("way/7", PlaceKind.HOTEL, "Test Hotel", 60.6, 10.3),
    )
    private val index = """{"features":[{"properties":{"id":"europe","urls":{"pbf":"https://maps.example/europe"}}},
        {"properties":{"id":"both","iso3166-1:alpha2":["NO","SE"],"urls":{"pbf":"https://maps.example/both"}}},
        {"properties":{"id":"norway","iso3166-1:alpha2":["NO"],"urls":{"pbf":"https://maps.example/norway"}}}]}"""

    private fun import(map: ByteArray, size: Long = map.size.toLong(), store: PlaceStore = PlaceStore(dir.resolve("places.db"))) = runBlocking {
        val engine = MockEngine { if ("index" in it.url.encodedPath) respond(index) else respond(map, headers = headersOf(HttpHeaders.ContentLength, "$size")) }
        importPlaces("NO", HttpClient(engine) { install(HttpTimeout) }, dir, store) { }
    }

    private fun files() = dir.listDirectoryEntries().map { it.name }

    @Test
    fun `nodes and buildings become places, and a private toilet does not`() {
        val file = dir.resolve("map").apply { writeBytes(norway) }
        assertEquals(places, places(file))
    }

    @Test
    fun `an import keeps the places and deletes the map`() {
        assertContains(import(norway), "NO: 2 toilets, 1 restaurant, 1 hotel, 1 speed camera.")
        import(norway)
        assertEquals(listOf("places.db"), files())
        assertEquals(setOf("NO"), PlaceStore(dir.resolve("places.db")).countries().keys)
    }

    @Test
    fun `half a map or a full disk changes nothing and leaves no map`() {
        import(norway)
        val before = PlaceStore(dir.resolve("places.db")).countries()
        assertContains(assertFailsWith<IllegalStateException> { import(norway.copyOf(norway.size - 5)) }.message!!, "ends too early")
        assertContains(assertFailsWith<IllegalStateException> { import(norway, size = Long.MAX_VALUE / 2) }.message!!, "free")
        assertEquals(listOf("places.db"), files())
        assertEquals(before, PlaceStore(dir.resolve("places.db")).countries())
    }

    @Test
    fun `the smallest file of a country counts`() {
        assertEquals("https://maps.example/norway", mapFile(index, "NO"))
        assertEquals("https://maps.example/both", mapFile(index, "SE"))
        assertNull(mapFile(index, "DK"))
    }
}
