package yabrp.server.structures

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import yabrp.server.chargers.OSM_CREDIT
import yabrp.server.chargers.fileJson
import yabrp.server.files.About
import yabrp.server.files.FileKind
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.encodePolyline
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Raise it when an old yabrp server can no longer read the file, and serve the new one under /v2 next to /v1. */
const val STRUCTURES_FORMAT = 2
const val MAX_STRUCTURES_BYTES = 8_000_000
private const val MAX_UNPACKED_BYTES = 16_000_000

/** Far more than any country has: Norway has 3,273 lines. */
private const val MAX_LINES = 200_000
private const val MAX_POINTS = 1_000_000
private const val MAX_LINE_POINTS = 10_000
private const val LICENCE = "ODbL 1.0"
private const val LICENCE_URL = "https://opendatacommons.org/licenses/odbl/1-0/"
private const val CHANGES = "yabrp kept only tunnels and bridges of 100 m or more on motorway to tertiary roads, and the ferries that take cars, and drew them with fewer points. It worked out the crossing times that are marked as estimated."

@Serializable
private class FerryEntry(val name: String, val seconds: Int, /** Encoded polyline with 5 decimals. */ val line: String, val estimated: Boolean = false)

/** All tunnels, long bridges and car ferries of one country, as `/v1/structures/NO.json.gz`. The licence travels with the data. */
@Serializable
private class StructureFile(
    val format: Int, val country: String, val licence: String, val licenceUrl: String, val credit: String, val changes: String,
    /** Encoded polylines with 5 decimals. The layer is in front of each: `-1 _p~iF~ps|U`. */
    val tunnels: List<String>, val bridges: List<String>, val ferries: List<FerryEntry>,
)

private fun text(structure: Structure) = "${structure.layer} ${encodePolyline(structure.line)}"

/** The same structures always give the same bytes. */
fun writeStructures(country: String, structures: List<Structure>, ferries: List<Ferry> = emptyList()): ByteArray {
    fun texts(kind: StructureKind) = structures.filter { it.kind == kind }.map(::text).distinct().sorted()
    val lines = ferries.map { FerryEntry(it.name, it.seconds, encodePolyline(it.line), it.estimated) }.sortedWith(compareBy({ it.name }, { it.line }))
    val file = StructureFile(STRUCTURES_FORMAT, country, LICENCE, LICENCE_URL, OSM_CREDIT, CHANGES, texts(StructureKind.TUNNEL), texts(StructureKind.BRIDGE), lines)
    val bytes = ByteArrayOutputStream()
    GZIPOutputStream(bytes).use { it.write(fileJson.encodeToString(file).toByteArray()) }
    return bytes.toByteArray()
}

/** Reads a file from the internet. Throws when anything in it cannot be right. */
fun readStructures(gzip: ByteArray, country: String): List<Structure> = readCountry(gzip, country).structures.map { it.structure() }

/** What is in the file of a country. */
internal class CountryRoads(val structures: List<Packed>, val ferries: List<Ferry>)

private fun lineOf(polyline: String): List<LatLon> = try {
    decodePolyline(polyline)
} catch (_: IndexOutOfBoundsException) {
    emptyList()
}

/** Without making the list. The last character of each number is below 0x20, and a point has two numbers. */
private fun points(polyline: String) = polyline.count { it.code - 63 < 0x20 } / 2

private fun possible(line: List<LatLon>) = line.size > 1 && line.all { it.lat in -90.0..90.0 && it.lon in -180.0..180.0 }

internal fun readCountry(gzip: ByteArray, country: String): CountryRoads {
    check(gzip.size <= MAX_STRUCTURES_BYTES) { "The tunnels of $country are too large" }
    val file = try {
        val text = GZIPInputStream(gzip.inputStream()).use { it.readNBytes(MAX_UNPACKED_BYTES + 1) }
        check(text.size <= MAX_UNPACKED_BYTES) { "The tunnels of $country are too large" }
        fileJson.decodeFromString<StructureFile>(text.decodeToString())
    } catch (e: IOException) {
        throw IllegalStateException("The tunnels of $country have an unexpected format", e)
    } catch (e: SerializationException) {
        throw IllegalStateException("The tunnels of $country have an unexpected format", e)
    }
    check(file.format == STRUCTURES_FORMAT && file.country == country) { "The file with the tunnels of $country is of another country or version" }
    // A small file can unpack into more points than fit in the memory.
    val points = (file.tunnels + file.bridges).map { points(it.substringAfter(' ')) } + file.ferries.map { points(it.line) }
    check(points.size <= MAX_LINES && points.all { it <= MAX_LINE_POINTS } && points.sumOf { it.toLong() } <= MAX_POINTS) { "The file with the tunnels of $country has too many points" }
    fun read(texts: List<String>, kind: StructureKind) = texts.map { text ->
        val layer = text.substringBefore(' ').toIntOrNull()
        fun line() = lineOf(text.substringAfter(' '))
        val line = line()
        check(layer != null && possible(line)) { "The file with the tunnels of $country has an impossible one" }
        pack(line) { Structure(kind, line(), layer) }
    }
    val ferries = file.ferries.map { Ferry(it.name, lineOf(it.line), it.seconds, it.estimated) }
    check(ferries.all { possible(it.line) && it.seconds > 0 }) { "The file with the tunnels of $country has an impossible ferry" }
    val structures = read(file.tunnels, StructureKind.TUNNEL) + read(file.bridges, StructureKind.BRIDGE)
    check(structures.isNotEmpty() || ferries.isNotEmpty()) { "The file with the tunnels of $country is empty" }
    return CountryRoads(structures, ferries)
}

/** The tunnels, bridges and ferries as a kind of country file. */
val STRUCTURE_FILES = FileKind("structures", MAX_STRUCTURES_BYTES) { bytes, country ->
    About("osm", LICENCE, LICENCE_URL, OSM_CREDIT, CHANGES, readCountry(bytes, country).run { structures.size + ferries.size })
}
