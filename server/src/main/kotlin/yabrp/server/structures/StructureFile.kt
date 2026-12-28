package yabrp.server.structures

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import yabrp.server.chargers.OSM_CREDIT
import yabrp.server.chargers.fileJson
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.encodePolyline
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Raise it when an old yabrp server can no longer read the file, and serve the new one under /v2 next to /v1. */
const val STRUCTURES_FORMAT = 1
const val MAX_STRUCTURES_BYTES = 8_000_000
private const val MAX_UNPACKED_BYTES = 32_000_000
private const val LICENCE = "ODbL 1.0"
private const val LICENCE_URL = "https://opendatacommons.org/licenses/odbl/1-0/"
private const val CHANGES = "yabrp kept only tunnels and bridges of 100 m or more on motorway to tertiary roads, and drew them with fewer points."

/** What a data server has: `/v1/structures.json`. */
@Serializable
data class StructureList(val format: Int, val licence: String, val licenceUrl: String, val credit: String, val countries: List<StructureEntry>) {
    constructor(countries: List<StructureEntry>) : this(STRUCTURES_FORMAT, LICENCE, LICENCE_URL, OSM_CREDIT, countries)
}

/** [imported] is when OpenStreetMap was last asked, ISO 8601. */
@Serializable
data class StructureEntry(val country: String, val imported: String, val structures: Int, val size: Int, val sha256: String)

/** All tunnels and long bridges of one country, as `/v1/structures/NO.json.gz`. The licence travels with the data. */
@Serializable
private class StructureFile(
    val format: Int, val country: String, val licence: String, val licenceUrl: String, val credit: String, val changes: String,
    /** Encoded polylines with 5 decimals. The layer is in front of each: `-1 _p~iF~ps|U`. */
    val tunnels: List<String>, val bridges: List<String>,
)

private fun text(structure: Structure) = "${structure.layer} ${encodePolyline(structure.line)}"

/** The same structures always give the same bytes. */
fun writeStructures(country: String, structures: List<Structure>): ByteArray {
    fun texts(kind: StructureKind) = structures.filter { it.kind == kind }.map(::text).distinct().sorted()
    val file = StructureFile(STRUCTURES_FORMAT, country, LICENCE, LICENCE_URL, OSM_CREDIT, CHANGES, texts(StructureKind.TUNNEL), texts(StructureKind.BRIDGE))
    val bytes = ByteArrayOutputStream()
    GZIPOutputStream(bytes).use { it.write(fileJson.encodeToString(file).toByteArray()) }
    return bytes.toByteArray()
}

/** Reads a file from the internet. Throws when anything in it cannot be right. */
fun readStructures(gzip: ByteArray, country: String): List<Structure> = packedStructures(gzip, country).map { it.structure() }

internal fun packedStructures(gzip: ByteArray, country: String): List<Packed> {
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
    fun read(texts: List<String>, kind: StructureKind) = texts.map { text ->
        val layer = text.substringBefore(' ').toIntOrNull()
        fun line(): List<LatLon> = decodePolyline(text.substringAfter(' '))
        val line = try {
            line()
        } catch (_: IndexOutOfBoundsException) {
            emptyList()
        }
        check(layer != null && line.size > 1 && line.all { it.lat in -90.0..90.0 && it.lon in -180.0..180.0 }) { "The file with the tunnels of $country has an impossible one" }
        pack(line) { Structure(kind, line(), layer) }
    }
    return (read(file.tunnels, StructureKind.TUNNEL) + read(file.bridges, StructureKind.BRIDGE)).also { check(it.isNotEmpty()) { "The file with the tunnels of $country is empty" } }
}
