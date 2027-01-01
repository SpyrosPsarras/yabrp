package yabrp.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.shared.api.FoundCharger
import yabrp.shared.plan.PlanCharger
import yabrp.shared.plan.VehiclePlug
import kotlin.random.Random

/** The chargers of a list on the map: a pin each, dots where they stand close, and a bounded number of images. */
class ListPinsTest {
    private fun found(id: Int, kw: Double, lat: Double, lon: Double = 10.0, known: Boolean = true) =
        FoundCharger(PlanCharger("c$id", "Exampletown $id", "Testnett", VehiclePlug.CCS2, kw, "Made up", powerKnown = known), lat, lon, 0.0, 100.0 * id)

    private val list = listOf(found(1, 50.0, 60.0), found(2, 150.0, 60.0005), found(3, 22.0, 60.001), found(4, 300.0, 60.5, known = false))
    private fun state(chosen: String? = null, excluded: Set<String> = emptySet()) =
        AppState(finder = Finder("Chargers nearby", listOf(60.0 to 10.0), 10_000.0, found = list, minKw = 0, chosen = chosen), excluded = excluded.associateWith { it })

    @Test
    fun `every charger of a list is a pin with its kW, its place in the list, red when excluded and chosen with its card`() {
        val pins = finderPins(state(chosen = "c2", excluded = setOf("c3")), driving = false)
        assertEquals(listOf("Here", "Exampletown 1", "Exampletown 2", "Exampletown 3", "Exampletown 4"), pins.map { it.name })
        assertEquals(listOf(null, 0, 1, 2, 3), pins.map { it.list })
        assertEquals(listOf("", "50", "150", "22", "?"), pins.map { it.text })
        assertEquals(listOf(false, false, false, true, false), pins.map { it.failed })
        assertEquals(listOf(false, false, true, false, false), pins.map { it.chosen })
        // From a drive the map stays as it was, without pins to tap.
        assertTrue(finderPins(state(), driving = true).all { it.list == null })
    }

    @Test
    fun `of chargers close together the strongest is a pin and the others are dots, and the chosen one is always a pin`() {
        val flat = Scene(finderPins(state(), driving = false)).flat()
        assertEquals(listOf(false, true, false, true, false), flat.map { it.dot })
        val chosen = Scene(finderPins(state(chosen = "c3"), driving = false)).flat()
        assertEquals(listOf(false, true, true, false, false), chosen.map { it.dot })
        assertEquals("the same pins, in the same places", finderPins(state(), driving = false).map { it.look.copy(dot = false) }, flat.map { it.look.copy(dot = false) })
    }

    @Test
    fun `a list of 80 chargers makes an image for each power that it shows, and none for the name of a charger`() {
        val random = Random(1)
        val powers = listOf(11.0, 22.0, 50.0, 50.0, 50.0, 62.0, 75.0, 100.0, 120.0, 150.0, 150.0, 160.0, 175.0, 180.0, 200.0, 300.0, 350.0, 400.0)
        val many = List(80) { found(it, powers.random(random), 60 + random.nextDouble(0.0, 0.5), 10 + random.nextDouble(0.0, 0.5)) }
        val state = AppState(finder = Finder("Chargers along the road", listOf(60.0 to 10.0, 60.5 to 10.5), 3_000.0, found = many, minKw = 0, chosen = "c7"), excluded = mapOf("c3" to "x", "c9" to "x"))
        val pins = finderPins(state, driving = false)
        val names = mutableSetOf<String>()
        PinImages().show(pins, true, { name, _ -> assertTrue(name !in names); names += name }, { names -= it })
        val kinds = pins.map { Triple(it.text, it.failed, it.chosen) }.toSet().size
        println("IMAGES 80 chargers, ${many.map { it.charger.powerKw }.toSet().size} powers: ${names.size} images")
        assertEquals(kinds, names.size)
        assertTrue(names.size < 25)
        assertTrue(names.none { "Exampletown" in it })
    }
}
