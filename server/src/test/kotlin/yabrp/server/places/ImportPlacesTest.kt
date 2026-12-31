package yabrp.server.places

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import yabrp.server.dataserver.dataServer
import yabrp.server.files.FileStore
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import kotlin.io.path.name
import kotlin.io.path.walk
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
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

    /** [members] are role, type (0 node, 1 way) and ID. */
    private fun relation(id: Long, members: List<Triple<String, Long, Long>>, vararg tags: Pair<String, String>) = Out().field(4, Out().field(1, id)
        .field(2, packed(tags.map { word(it.first) })).field(3, packed(tags.map { word(it.second) }))
        .field(8, packed(members.map { word(it.first) })).field(9, packed(members.map { it.third }.steps(), true)).field(10, packed(members.map { it.second })).done()).done()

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
            Node(30, 60.7, 10.4, "shop" to "supermarket", "name" to "Test Mat"), Node(31, 60.7, 10.4, "shop" to "car"),
            Node(40, 60.999, 10.0), Node(41, 61.0001, 10.0),
        ),
        way(7, listOf(12, 10, 12), "tourism" to "hotel", "name" to "Test Hotel", "building" to "yes"), way(8, listOf(99, 10), "amenity" to "cafe"),
        way(9, listOf(12, 10, 12), "leisure" to "playground"),
        // The camera measures the cars that drive north.
        relation(50, listOf(Triple("device", 0L, 20L), Triple("from", 0L, 40L), Triple("", 1L, 9L), Triple("to", 0L, 41L)), "type" to "enforcement", "enforcement" to "maxspeed"),
        relation(51, listOf(Triple("device", 0L, 13L), Triple("from", 0L, 41L), Triple("to", 0L, 40L)), "type" to "enforcement", "enforcement" to "maxspeed"),
    )
    private val places = listOf(
        OsmPlace(PlaceKind.TOILETS, 60.5, 10.25), OsmPlace(PlaceKind.RESTAURANT, -33.5, -70.25, "Kafé Å"), OsmPlace(PlaceKind.TOILETS, -33.5, -70.25, "Kafé Å"),
        OsmPlace(PlaceKind.SPEED_CAMERA, 61.0, 10.0, null, "80", "forward", heading = 0), OsmPlace(PlaceKind.SHOP, 60.7, 10.4, "Test Mat"), OsmPlace(PlaceKind.HOTEL, 60.6, 10.3, "Test Hotel"),
        OsmPlace(PlaceKind.PLAYGROUND, 60.6, 10.3),
    )
    private val index = """{"features":[{"properties":{"id":"europe","urls":{"pbf":"https://maps.example/europe"}}},
        {"properties":{"id":"both","iso3166-1:alpha2":["NO","SE"],"urls":{"pbf":"https://maps.example/both"}}},
        {"properties":{"id":"norway","iso3166-1:alpha2":["NO"],"urls":{"pbf":"https://maps.example/norway"}}}]}"""

    private val said = mutableListOf<String>()
    private var answer: ByteArray = norway
    private var size: Long? = null
    private val geofabrik = HttpClient(MockEngine {
        if ("index" in it.url.encodedPath) respond(index) else respond(answer, headers = headersOf(HttpHeaders.ContentLength, "${size ?: answer.size}"))
    }) { install(HttpTimeout) }

    private fun store(name: String = "files") = FileStore(dir.resolve(name), listOf(PLACE_FILES))
    private suspend fun load() = geofabrikPlaces("NO", geofabrik, dir) { said += it }
    private fun files() = dir.walk().map { it.name }.toList().sorted()

    @Test
    fun `nodes and buildings become places, and a private toilet does not`() {
        val file = dir.resolve("map").apply { writeBytes(norway) }
        assertEquals(places, places(file))
    }

    @Test
    fun `an import keeps the places and deletes the map`() = runBlocking {
        val bytes = load()
        assertContains(said.last(), "2 toilets, 1 restaurant, 1 hotel, 1 speed camera, 1 shop, 1 playground.")
        assertEquals(places.toSet(), readPlaces(bytes, "NO").toSet())
        assertEquals(emptyList(), files())
        assertContentEquals(bytes, load(), "the same places are the same file")
    }

    @Test
    fun `half a map or a full disk gives nothing and leaves no map`() = runBlocking {
        answer = norway.copyOf(norway.size - 5)
        assertContains(assertFailsWith<IllegalStateException> { load() }.message!!, "ends too early")
        size = Long.MAX_VALUE / 2
        assertContains(assertFailsWith<IllegalStateException> { load() }.message!!, "free")
        assertEquals(emptyList(), files())
    }

    @Test
    fun `a data server makes the file once, and a yabrp server takes only that`() = testApplication {
        val served = store("shared")
        placeKeeper(geofabrik, served, dir).makeDue(setOf("NO"))
        application { dataServer(served) }
        val asked = mutableListOf<String>()
        val http = HttpClient(MockEngine { request -> asked += request.url.encodedPath; respond(client.get(request.url.encodedPath).bodyAsBytes()) })
        val mine = store()
        val keeper = sharedPlaceKeeper(mapOf("YABRP_DATA_URL" to "http://data"), http, mine)!!
        keeper.makeDue(setOf("NO"))
        keeper.makeDue(setOf("NO"), Instant.now() + Duration.ofDays(31))
        assertEquals(places.toSet(), readPlaces(mine.find("places", "NO")!!.bytes, "NO").toSet())
        assertEquals(listOf("/v1/files.json", "/v1/places/NO.json.gz", "/v1/files.json"), asked)
        assertNull(sharedPlaceKeeper(mapOf("YABRP_CHARGER_SOURCE" to "osm"), http, mine), "nobody loads a map of gigabytes without asking")
    }

    @Test
    fun `a yabrp server loads places only with the setting, and without a data server from the map itself`() = runBlocking {
        assertNull(amenityKeeper(mapOf("YABRP_DATA_URL" to "http://data"), geofabrik, store(), dir))
        val mine = store()
        amenityKeeper(mapOf("YABRP_AMENITIES" to "1", "YABRP_CHARGER_SOURCE" to "own"), geofabrik, mine, dir)!!.makeDue(setOf("NO"))
        assertEquals(places.toSet(), readPlaces(mine.find("places", "NO")!!.bytes, "NO").toSet())
    }

    @Test
    fun `a file from the internet with an impossible place is not taken, and an unknown kind does no harm`() {
        fun file(places: String) = ByteArrayOutputStream().apply { GZIPOutputStream(this).use { it.write("""{"format":1,"country":"NO","licence":"","licenceUrl":"","credit":"","changes":"","places":{$places}}""".toByteArray()) } }.toByteArray()
        assertEquals(listOf(OsmPlace(PlaceKind.CAFE, 60.0, 10.0, "A B")), readPlaces(file(""""CAFE":["60 10 A B"],"SPA":["1 1"]"""), "NO"))
        for (bad in listOf(""""CAFE":["91 10"]""", """"CAFE":["x"]""", """"CAFE":["NaN 10"]""", "")) assertFailsWith<IllegalStateException>(bad) { readPlaces(file(bad), "NO") }
        assertFailsWith<IllegalStateException> { readPlaces(file(""""CAFE":["60 10"]"""), "SE") }
        assertEquals(
            listOf(OsmPlace(PlaceKind.SPEED_CAMERA, 61.0, 10.0, null, "80", "310", 130), OsmPlace(PlaceKind.SPEED_CAMERA, 61.0, 11.0)),
            readPlaces(file(""""SPEED_CAMERA":["61 10 80 310 130","61 11 - -"]"""), "NO"),
        )
    }

    @Test
    fun `the smallest file of a country counts`() {
        assertEquals("https://maps.example/norway", mapFile(index, "NO"))
        assertEquals("https://maps.example/both", mapFile(index, "SE"))
        assertNull(mapFile(index, "DK"))
    }

    /** What 9.1 wrote. */
    private fun fromBefore(country: String) = ByteArrayOutputStream().apply {
        GZIPOutputStream(this).use { it.write("""{"format":1,"country":"$country","licence":"","licenceUrl":"","credit":"","changes":"","places":{"SPEED_CAMERA":["60.40000 11.00000 80 -"]}}""".toByteArray()) }
    }.toByteArray()

    private val withCameras = mapOf("YABRP_AMENITIES" to "1", "YABRP_SPEED_CAMERAS" to "1", "YABRP_CHARGER_SOURCE" to "own")

    @Test
    fun `with speed cameras on, a file from before they had a direction comes again at once, and only once`() = runBlocking {
        val mine = store()
        for (country in listOf("NO", "DE")) mine.publish(PLACE_FILES, country, fromBefore(country))
        assertEquals(emptyList(), amenityKeeper(withCameras - "YABRP_SPEED_CAMERAS", geofabrik, mine, dir)!!.due(setOf("NO", "DE")), "no new load without them")
        val keeper = amenityKeeper(withCameras, geofabrik, mine, dir)!!
        assertEquals(listOf("NO"), keeper.due(setOf("NO", "DE")), "yabrp never warns in Germany")
        keeper.makeDue(setOf("NO"))
        assertEquals(places.toSet(), readPlaces(mine.find("places", "NO")!!.bytes, "NO").toSet())
        assertEquals(emptyList(), keeper.due(setOf("NO")))
        assertEquals(emptyList(), amenityKeeper(withCameras, geofabrik, store(), dir)!!.due(setOf("NO")), "also after a restart")
    }

    @Test
    fun `a data server that still has the old file is asked once a day, not every minute`() = testApplication {
        val served = store("shared").apply { publish(PLACE_FILES, "NO", fromBefore("NO")) }
        application { dataServer(served) }
        val asked = mutableListOf<String>()
        val http = HttpClient(MockEngine { request -> asked += request.url.encodedPath; respond(client.get(request.url.encodedPath).bodyAsBytes()) })
        val mine = store().apply { publish(PLACE_FILES, "NO", fromBefore("NO"), Instant.now() - Duration.ofDays(2)) }
        val keeper = amenityKeeper(withCameras - "YABRP_CHARGER_SOURCE" + ("YABRP_DATA_URL" to "http://data"), http, mine, dir)!!
        repeat(3) { keeper.makeDue(setOf("NO")) }
        assertEquals(listOf("/v1/files.json"), asked)
    }
}
