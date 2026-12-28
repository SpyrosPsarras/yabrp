package yabrp.server.structures

import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** All places are made up. At 60 degrees north, 0.001 degrees are 111 m to the north and 56 m to the east. */
class StructuresTest {
    /** A road straight to the north with a point every 111 m. */
    private val road = List(101) { LatLon(60 + it * 0.001, 10.0) }

    private fun north(from: Double, to: Double, lon: Double = 10.0) = listOf(LatLon(from, lon), LatLon(to, lon))

    private fun tunnel(line: List<LatLon>, layer: Int = -1) = Structure(StructureKind.TUNNEL, line, layer)

    @Test
    fun `a road through a tunnel says where it goes in and comes out`() {
        val stretch = road.through(listOf(tunnel(north(60.02, 60.05)))).single()
        assertEquals(StructureKind.TUNNEL, stretch.kind)
        assertEquals(-1, stretch.layer)
        assertEquals(20 * 111.2, stretch.fromM, 15.0)
        assertEquals(50 * 111.2, stretch.toM, 15.0)
    }

    @Test
    fun `it counts in the metres of the caller`() {
        val stretch = road.through(listOf(tunnel(north(60.02, 60.05))), along = road.indices.map { it * 1000.0 }).single()
        assertEquals(20_000.0, stretch.fromM, 120.0)
        assertEquals(50_000.0, stretch.toM, 120.0)
    }

    @Test
    fun `the other direction and a road with few points work too`() {
        val stretch = listOf(road.last(), road.first()).through(listOf(tunnel(north(60.02, 60.05)))).single()
        assertEquals(50 * 111.2, stretch.fromM, 15.0)
        assertEquals(80 * 111.2, stretch.toM, 15.0)
    }

    @Test
    fun `a road that crosses a tunnel or runs beside it is not in it`() {
        val across = listOf(LatLon(60.03, 9.9), LatLon(60.03, 10.1))
        assertEquals(emptyList(), road.through(listOf(tunnel(across), tunnel(north(60.02, 60.05, lon = 10.0005)))))
        // For a road of another source, which draws it some metres beside.
        assertEquals(1, road.through(listOf(tunnel(north(60.02, 60.05, lon = 10.0002))), withinM = 20.0).size)
    }

    @Test
    fun `only the part of a tunnel that the road uses counts`() {
        // The road leaves the tunnel at a junction inside the mountain.
        val out = road.take(31) + LatLon(60.03, 10.02)
        val stretch = out.through(listOf(tunnel(north(60.02, 60.05)))).single()
        assertEquals(20 * 111.2, stretch.fromM, 15.0)
        assertEquals(30 * 111.2, stretch.toM, 15.0)
    }

    @Test
    fun `pieces of one tunnel are one stretch, and a bridge between two tunnels is its own`() {
        val found = road.through(
            listOf(tunnel(north(60.01, 60.02)), tunnel(north(60.02, 60.03), layer = -2), Structure(StructureKind.BRIDGE, north(60.03, 60.04), 1), tunnel(north(60.04, 60.05))),
        )
        assertEquals(listOf(StructureKind.TUNNEL, StructureKind.BRIDGE, StructureKind.TUNNEL), found.map { it.kind })
        assertEquals(20 * 111.2, found[0].toM - found[0].fromM, 25.0)
        assertEquals(-2, found[0].layer)
    }

    @Test
    fun `a road that goes through a tunnel twice says so twice`() {
        val found = (road + road.dropLast(1).asReversed()).through(listOf(tunnel(north(60.02, 60.05))))
        assertEquals(2, found.size)
        assertEquals(150 * 111.2, found[1].fromM, 30.0)
    }

    @Test
    fun `a spiral tunnel with a full turn inside is one stretch`() {
        val turn = List(73) { LatLon(60.02 + 0.001 * sin(Math.toRadians(it * 5.0)), 10.0 + 0.001 / cos(Math.toRadians(60.0)) * (1 - cos(Math.toRadians(it * 5.0)))) }
        val spiral = road.take(21) + turn.drop(1).dropLast(1) + road.drop(21)
        val inside = listOf(road[19], road[20]) + turn.drop(1).dropLast(1) + listOf(road[21])
        val stretch = spiral.through(listOf(tunnel(inside))).single()
        assertEquals(inside.zipWithNext(::distanceM).sum(), stretch.toM - stretch.fromM, 40.0)
    }

    @Test
    fun `short ones are left out, also when the map has a long one in pieces`() {
        val short = way(tunnel = "yes", from = 60.0, to = 60.0005) // 56 m
        val pieces = List(4) { way(bridge = "yes", from = 60.1 + it * 0.0005, to = 60.1 + (it + 1) * 0.0005) }
        val other = way(tunnel = "building_passage", from = 60.2, to = 60.3)
        val made = structures(pieces + short + other)
        assertEquals(StructureKind.BRIDGE, made.single().kind)
        assertEquals(222.0, made.single().line.zipWithNext(::distanceM).sum(), 1.0)
    }

    @Test
    fun `lanes that part inside a tunnel keep every piece`() {
        // One way in, two ways out of a junction.
        val made = structures(listOf(way("yes", from = 60.0, to = 60.01), way("yes", from = 60.01, to = 60.02), way("yes", from = 60.01, to = 60.02, lon = 10.01, start = LatLon(60.01, 10.0))))
        assertEquals(3, made.size)
    }

    private fun way(tunnel: String? = null, bridge: String? = null, from: Double, to: Double, lon: Double = 10.0, start: LatLon = LatLon(from, lon)) =
        Way(tunnel, bridge, null, listOf(start, LatLon(to, lon)))

    @Test
    fun `a file gives back what went in, and the same bytes for the same data`() {
        val made = listOf(tunnel(north(60.02, 60.05)), Structure(StructureKind.BRIDGE, north(61.0, 61.01), 2))
        val bytes = writeStructures("NO", made)
        assertEquals(made.toSet(), readStructures(bytes, "NO").toSet())
        assertTrue(bytes.contentEquals(writeStructures("NO", made.asReversed())))
    }

    @Test
    fun `a file that cannot be right is refused`() {
        val good = writeStructures("NO", listOf(tunnel(north(60.02, 60.05))))
        assertFailsWith<IllegalStateException> { readStructures(good, "SE") }
        assertFailsWith<IllegalStateException> { readStructures(good.copyOf(40), "NO") }
        assertFailsWith<IllegalStateException> { readStructures(writeStructures("NO", emptyList()), "NO") }
        assertFailsWith<IllegalStateException> { readStructures(writeStructures("NO", listOf(tunnel(north(60.0, 95.0)))), "NO") }
    }

    @Test
    fun `a file with far too many points is refused before it fills the memory`() {
        fun file(tunnels: List<String>, ferry: String = "??_ibE?"): ByteArray {
            val text = """{"format":$STRUCTURES_FORMAT,"country":"NO","licence":"a","licenceUrl":"a","credit":"a","changes":"a","tunnels":[${tunnels.joinToString(",") { "\"$it\"" }}],"bridges":[],"ferries":[{"name":"","seconds":60,"line":"$ferry"}]}"""
            return java.io.ByteArrayOutputStream().also { out -> java.util.zip.GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()
        }
        fun refused(file: ByteArray) {
            assertTrue(file.size < 200_000, "${file.size}")
            assertTrue("too many" in assertFailsWith<IllegalStateException> { readStructures(file, "NO") }.message!!)
        }
        assertEquals(1, readStructures(file(listOf("-1 ??_ibE?")), "NO").size)
        // One point is two characters here.
        refused(file(listOf("-1 " + "??".repeat(5_000_000))))
        refused(file(listOf("-1 ??_ibE?"), ferry = "??".repeat(5_000_000)))
        refused(file(List(300) { "-1 " + "??".repeat(9_000) }))
        refused(file(List(500_000) { "-1 ????" }))
    }
}
