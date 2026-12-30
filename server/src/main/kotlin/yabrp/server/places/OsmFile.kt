package yabrp.server.places

import java.io.DataInputStream
import java.io.EOFException
import java.nio.file.Path
import java.util.zip.Inflater
import kotlin.io.path.inputStream

/** A node or a way with its tags. A way has the ID of its first node, and no position. */
internal class OsmThing(val id: Long, val way: Boolean, val lat: Double, val lon: Double, val firstNode: Long, val tags: Map<String, String>)

/** A relation with its tags, and the IDs of its member nodes by role. Members that are ways or relations are left out. */
internal class OsmRelation(val tags: Map<String, String>, val nodes: List<Pair<String, Long>>)

private const val MAX_HEADER = 64 * 1024
private const val MAX_BLOB = 32 * 1024 * 1024

/**
 * Reads the .osm.pbf format, https://wiki.openstreetmap.org/wiki/PBF_Format, one block after the other, so a country of any size needs
 * little memory. [node] gets every node as ID, latitude and longitude, [tagged] only nodes and ways with tags, [relation] the relations.
 */
internal fun readOsm(file: Path, tagged: ((OsmThing) -> Unit)? = null, node: ((Long, Double, Double) -> Unit)? = null, relation: ((OsmRelation) -> Unit)? = null) {
    DataInputStream(file.inputStream().buffered(1 shl 20)).use { input ->
        while (true) {
            val size = try { input.readInt() } catch (_: EOFException) { return }
            check(size in 1..MAX_HEADER) { "The map file is broken" }
            var type = ""
            var length = 0
            Fields(input.exactly(size)).each { field -> when (field) { 1 -> type = text(); 3 -> length = varint().toInt(); else -> skip() } }
            check(length in 1..MAX_BLOB) { "The map file is broken" }
            val blob = input.exactly(length)
            if (type == "OSMData") block(unpack(blob), tagged, node, relation)
        }
    }
}

private fun DataInputStream.exactly(size: Int) = readNBytes(size).also { check(it.size == size) { "The map file ends too early" } }

private fun unpack(blob: ByteArray): Fields {
    var size = 0
    var raw: Fields? = null
    var packed: Fields? = null
    Fields(blob).each { field -> when (field) { 1 -> raw = bytes(); 2 -> size = varint().toInt(); 3 -> packed = bytes(); else -> skip() } }
    raw?.let { return it }
    val zlib = checkNotNull(packed) { "The map file is packed in a way that yabrp cannot read" }
    check(size in 1..MAX_BLOB) { "The map file is broken" }
    val out = ByteArray(size)
    val inflater = Inflater()
    try {
        inflater.setInput(zlib.data, zlib.at, zlib.end - zlib.at)
        var done = 0
        while (done < size) done += inflater.inflate(out, done, size - done).also { check(it > 0) { "The map file is broken" } }
    } finally {
        inflater.end()
    }
    return Fields(out)
}

private fun block(data: Fields, tagged: ((OsmThing) -> Unit)?, node: ((Long, Double, Double) -> Unit)?, relation: ((OsmRelation) -> Unit)?) {
    val texts = ArrayList<Fields>()
    val groups = ArrayList<Fields>()
    var step = 100L
    var lat0 = 0L
    var lon0 = 0L
    data.each { field ->
        when (field) {
            1 -> bytes().each { if (it == 1) texts += bytes() else skip() }
            2 -> groups += bytes()
            17 -> step = varint()
            19 -> lat0 = varint()
            20 -> lon0 = varint()
            else -> skip()
        }
    }
    fun text(index: Int) = texts[index].let { String(it.data, it.at, it.end - it.at, Charsets.UTF_8) }
    fun degrees(from: Long, value: Long) = (from + step * value) / 1e9
    fun tags(keys: Fields?, values: Fields?) = buildMap { while (keys?.more == true) put(text(keys.varint().toInt()), text(values!!.varint().toInt())) }

    for (group in groups) group.each { field ->
        when (field) {
            1 -> {
                val one = bytes()
                var id = 0L; var lat = 0L; var lon = 0L
                var keys: Fields? = null; var values: Fields? = null
                one.each { when (it) { 1 -> id = signed(); 2 -> keys = bytes(); 3 -> values = bytes(); 8 -> lat = signed(); 9 -> lon = signed(); else -> skip() } }
                node?.invoke(id, degrees(lat0, lat), degrees(lon0, lon))
                if (tagged != null && keys != null) tagged(OsmThing(id, false, degrees(lat0, lat), degrees(lon0, lon), 0, tags(keys, values)))
            }
            2 -> {
                var ids: Fields? = null; var lats: Fields? = null; var lons: Fields? = null; var words: Fields? = null
                bytes().each { when (it) { 1 -> ids = bytes(); 8 -> lats = bytes(); 9 -> lons = bytes(); 10 -> words = bytes(); else -> skip() } }
                var id = 0L; var lat = 0L; var lon = 0L
                while (ids?.more == true) {
                    id += ids!!.signed(); lat += lats!!.signed(); lon += lons!!.signed()
                    node?.invoke(id, degrees(lat0, lat), degrees(lon0, lon))
                    // Key, value, key, value, and a zero after each node.
                    if (tagged == null || words?.more != true) continue
                    var key = words!!.varint().toInt()
                    if (key == 0) continue
                    val tags = HashMap<String, String>()
                    while (key != 0) { tags[text(key)] = text(words!!.varint().toInt()); key = words!!.varint().toInt() }
                    tagged(OsmThing(id, false, degrees(lat0, lat), degrees(lon0, lon), 0, tags))
                }
            }
            3 -> if (tagged == null) skip() else {
                var id = 0L; var first = 0L
                var keys: Fields? = null; var values: Fields? = null
                bytes().each { when (it) { 1 -> id = varint(); 2 -> keys = bytes(); 3 -> values = bytes(); 8 -> first = bytes().run { if (more) signed() else 0 }; else -> skip() } }
                if (keys != null) tagged(OsmThing(id, true, 0.0, 0.0, first, tags(keys, values)))
            }
            4 -> if (relation == null) skip() else {
                var keys: Fields? = null; var values: Fields? = null; var roles: Fields? = null; var ids: Fields? = null; var types: Fields? = null
                bytes().each { when (it) { 2 -> keys = bytes(); 3 -> values = bytes(); 8 -> roles = bytes(); 9 -> ids = bytes(); 10 -> types = bytes(); else -> skip() } }
                val nodes = ArrayList<Pair<String, Long>>()
                var id = 0L
                while (ids?.more == true) {
                    id += ids!!.signed()
                    val role = text(roles!!.varint().toInt())
                    if (types!!.varint() == 0L) nodes += role to id
                }
                relation(OsmRelation(tags(keys, values), nodes))
            }
            else -> skip()
        }
    }
}

/** A message in the protocol buffer format, https://protobuf.dev/programming-guides/encoding/. Only what the map files need. */
internal class Fields(val data: ByteArray, var at: Int = 0, val end: Int = data.size) {
    private var wire = 0
    val more get() = at < end

    inline fun each(read: Fields.(Int) -> Unit) {
        while (more) read(next())
    }

    fun next(): Int = varint().toInt().let { wire = it and 7; it ushr 3 }

    fun varint(): Long {
        var value = 0L
        var shift = 0
        while (true) {
            check(at < end && shift < 64) { "The map file is broken" }
            val byte = data[at++].toInt()
            value = value or ((byte and 0x7f).toLong() shl shift)
            if (byte >= 0) return value
            shift += 7
        }
    }

    fun signed() = varint().let { (it ushr 1) xor -(it and 1) }

    fun bytes(): Fields {
        val size = varint()
        check(size in 0..(end - at)) { "The map file is broken" }
        return Fields(data, at, at + size.toInt()).also { at += size.toInt() }
    }

    fun text() = bytes().let { String(data, it.at, it.end - it.at, Charsets.UTF_8) }

    fun skip() {
        when (wire) { 0 -> varint(); 1 -> at += 8; 2 -> bytes(); 5 -> at += 4; else -> error("The map file is broken") }
    }
}
