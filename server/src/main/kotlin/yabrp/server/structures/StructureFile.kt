package yabrp.server.structures

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import yabrp.server.chargers.OSM_CREDIT
import yabrp.server.chargers.fileJson
import yabrp.server.osm.OSM_FORMAT
import yabrp.server.osm.OSM_LICENCE
import yabrp.server.osm.OSM_LICENCE_URL
import yabrp.server.osm.gunzip
import yabrp.server.osm.gzip
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.encodePolyline

private const val CHANGES = "yabrp kept only tunnels and bridges of 100 m or more on motorway to tertiary roads, and drew them with fewer points."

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
    val file = StructureFile(OSM_FORMAT, country, OSM_LICENCE, OSM_LICENCE_URL, OSM_CREDIT, CHANGES, texts(StructureKind.TUNNEL), texts(StructureKind.BRIDGE))
    return gzip(fileJson.encodeToString(file))
}

/** Reads a file from the internet. Throws when anything in it cannot be right. */
fun readStructures(gzip: ByteArray, country: String): List<Structure> = packedStructures(gzip, country).map { it.structure() }

internal fun packedStructures(gzip: ByteArray, country: String): List<Packed> {
    val file = try {
        fileJson.decodeFromString<StructureFile>(gunzip(gzip, "tunnels of $country"))
    } catch (e: SerializationException) {
        throw IllegalStateException("The tunnels of $country have an unexpected format", e)
    }
    check(file.format == OSM_FORMAT && file.country == country) { "The file with the tunnels of $country is of another country or version" }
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
