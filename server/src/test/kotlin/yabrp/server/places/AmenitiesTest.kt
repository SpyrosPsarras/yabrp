package yabrp.server.places

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import yabrp.server.files.FileStore
import yabrp.shared.api.FoundCharger
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.Amenity
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanAlternative
import yabrp.shared.plan.PlanCharger
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.PlanTotals
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.VehiclePlug
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.cos
import kotlin.test.Test
import kotlin.test.assertEquals

class AmenitiesTest {
    @TempDir
    lateinit var dir: Path

    // Close to the corner of four cells, so that a search in one cell only misses places.
    private val charger = LatLon(69.99999, 19.99999)
    private val perLat = 6_371_000 * PI / 180
    private fun north(m: Double) = charger.lat + m / perLat
    private fun east(m: Double) = charger.lon + m / perLat / cos(charger.lat / 180 * PI)

    private var stores = 0
    private fun amenities(vararg places: OsmPlace) = Amenities(FileStore(dir.resolve("${stores++}"), listOf(PLACE_FILES)).apply { if (places.isNotEmpty()) publish(PLACE_FILES, "NO", writePlaces("NO", places.toList())) })

    private val some = arrayOf(
        OsmPlace(PlaceKind.RESTAURANT, north(120.0), charger.lon), OsmPlace(PlaceKind.CAFE, charger.lat, east(50.0), "Kafé"),
        OsmPlace(PlaceKind.TOILETS, north(-380.0), charger.lon), OsmPlace(PlaceKind.SHOP, charger.lat, east(-450.0)),
        OsmPlace(PlaceKind.HOTEL, north(10.0), charger.lon), OsmPlace(PlaceKind.PLAYGROUND, north(200.0), east(200.0)),
    )

    @Test
    fun `the nearest of each kind within a walk, in all cells around`() {
        val near = amenities(*some).near(charger)
        assertEquals(listOf(Amenity("food", 50), Amenity("playground", 280), Amenity("toilets", 380)), near.map { Amenity(it.kind, it.metres) })
        assertEquals(emptyList(), amenities().near(charger))
        // A stop of its own needs the name and the place.
        assertEquals("Kafé", near.first().name)
        assertEquals(50.0, distanceM(charger, LatLon(near.first().lat!!, near.first().lon!!)), 1.0)
    }

    private fun stop(kind: StopKind, at: LatLon = charger) =
        PlanStop(kind, "x", at.lat, at.lon, 0.0, 0.0, charger = if (kind == StopKind.CHARGER) PlanCharger("c", "C", null, VehiclePlug.CCS2, 50.0, "test") else null)

    @Test
    fun `a plan and its alternatives get them, with the credit`() = runBlocking {
        val stops = listOf(stop(StopKind.ORIGIN), stop(StopKind.CHARGER), stop(StopKind.DESTINATION))
        val plan = Plan(PlanStatus.OK, stops = stops, alternatives = listOf(PlanAlternative(stops, PlanTotals(0.0, 0.0, 0.0, 0.0))), sources = listOf("roads"))
        val added = amenities(*some).addTo(plan)
        assertEquals(3, added.stops[1].charger!!.near.size)
        assertEquals(3, added.alternatives[0].stops[1].charger!!.near.size)
        assertEquals(null, added.stops[0].charger)
        assertEquals(listOf("roads", Amenities.CREDIT), added.sources)
        assertEquals(plan, amenities().addTo(plan), "no places, no credit")
        val found = FoundCharger(stops[1].charger!!, charger.lat, charger.lon, 0.0, 0.0)
        assertEquals(listOf("food", "playground", "toilets"), amenities(*some).addTo(listOf(found)).single().charger.near.map { it.kind })
    }
}
