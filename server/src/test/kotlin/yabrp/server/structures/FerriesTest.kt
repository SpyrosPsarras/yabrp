package yabrp.server.structures

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import yabrp.server.files.FileStore
import yabrp.shared.geo.LatLon
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** All lines are made up. */
class FerriesTest {
    @TempDir
    lateinit var dir: Path

    private val west = LatLon(61.0, 6.0)
    private val east = LatLon(61.0, 6.1)
    private val north = LatLon(61.05, 6.05)
    private val water = LatLon(61.0, 6.05)

    @Test
    fun `cars may go on board when the map says so, or when it is a part of a road`() {
        assertTrue(takesCars(mapOf("motor_vehicle" to "yes")))
        assertTrue(takesCars(mapOf("motor_vehicle" to "no", "motorcar" to "yes")))
        assertFalse(takesCars(mapOf("motor_vehicle" to "yes", "motorcar" to "no")))
        assertTrue(takesCars(mapOf("ferry" to "trunk")))
        assertFalse(takesCars(mapOf("ferry" to "trunk", "motor_vehicle" to "no")))
        assertFalse(takesCars(mapOf("ferry" to "express_boat")))
        assertFalse(takesCars(mapOf("foot" to "yes")))
    }

    @Test
    fun `the map writes a crossing time in three ways`() {
        assertEquals(1_200, crossingSeconds("20"))
        assertEquals(1_440, crossingSeconds("00:24"))
        assertEquals(6_300, crossingSeconds("01:45:00"))
        for (bad in listOf(null, "", "0", "about 20", "1:2:3:4", "99999999999")) assertEquals(null, crossingSeconds(bad), bad)
    }

    @Test
    fun `a line from port to port keeps its name and its time`() {
        val ferry = ferries(listOf(FerryWay("A - B", 1_200, listOf(west, east))), setOf(west, east)).single()
        assertEquals(Ferry("A - B", listOf(west, east), 1_200, estimated = false), ferry)
    }

    @Test
    fun `pieces that meet on the water become one line for each two ports`() {
        val ways = listOf(FerryWay("A - B", 1_200, listOf(west, water)), FerryWay(null, null, listOf(water, east)), FerryWay("A - C", null, listOf(water, north)))
        val found = ferries(ways, setOf(west, east, north))
        assertEquals(setOf(setOf(west, east), setOf(west, north), setOf(east, north)), found.map { setOf(it.line.first(), it.line.last()) }.toSet())
        assertEquals(3, found.size)
        assertTrue(found.all { it.estimated }, "the time was that of a piece")
        assertEquals("A - B", found.single { setOf(it.line.first(), it.line.last()) == setOf(west, east) }.name)
    }

    @Test
    fun `a ferry stops where its line touches a road, and a quay without a road is a port too`() {
        val found = ferries(listOf(FerryWay("A - B - C", 2_400, listOf(west, water, east))), setOf(west, water))
        assertEquals(setOf(setOf(west, water), setOf(water, east)), found.map { it.line.toSet() }.toSet())
        assertTrue(found.all { it.estimated }, "the time was that of the whole line")
    }

    @Test
    fun `without a time that can be right it is worked out from the length`() {
        for (given in listOf(null, 10, 100_000)) {
            val ferry = ferries(listOf(FerryWay("A - B", given, listOf(west, east))), setOf(west, east)).single()
            assertTrue(ferry.estimated)
            assertTrue(ferry.seconds in 1_100..1_400, "${ferry.seconds} s for 5.4 km")
        }
    }

    @Test
    fun `a place on the water finds its ferry in the files, the nearest one first`() = runBlocking {
        val (near, far) = Ferry("A - B", listOf(west, east), 1_200, false) to Ferry("", listOf(west.copy(lat = 61.01), east.copy(lat = 61.01)), 1_300, true)
        val store = FileStore(dir, listOf(STRUCTURE_FILES))
        val tunnel = Structure(StructureKind.TUNNEL, listOf(LatLon(60.0, 6.0), LatLon(60.01, 6.0)), -1)
        // A ferry between two countries is in both files.
        for (country in listOf("NO", "SE")) store.publish(STRUCTURE_FILES, country, writeStructures(country, listOf(tunnel), listOf(far, near)))
        val roads = RoadStructures(store)

        assertEquals(listOf(near, far), roads.ferriesNear(LatLon(61.003, 6.05)))
        assertEquals(listOf(near), roads.ferriesNear(LatLon(60.995, 6.05)))
        assertEquals(emptyList(), roads.ferriesNear(LatLon(61.2, 6.05)))
        assertEquals(3, store.find("structures", "NO")!!.entry.count)
    }
}
