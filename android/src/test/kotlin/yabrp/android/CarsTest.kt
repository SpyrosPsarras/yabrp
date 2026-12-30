package yabrp.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import yabrp.shared.api.CarKind
import yabrp.shared.api.CarNumbers
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarFacts
import yabrp.shared.plan.VehiclePlug
import java.io.File

val E_GOLF = VehicleSummary(
    "vw-e-golf-2019", "Volkswagen e-Golf 2019", CarFacts(190.0, 32.0, 35.8), CarNumbers("Volkswagen e-Golf 2019", 32.0, 35.8, 190.0, 1615.0, 7.2, 40.0, setOf(VehiclePlug.CCS2)),
    kind = CarKind("Volkswagen", "e-Golf", "", 2019, 2019),
)

/** The cars of a real server: the file that it reads, and the e-Golf before them. */
val REAL_CARS: List<VehicleSummary> by lazy {
    listOf(E_GOLF) + json.parseToJsonElement(File("../server/src/main/resources/vehicles/open-ev-data.json").readText()).jsonObject["cars"]!!.jsonArray.map { it.jsonObject }.map { car ->
        fun text(name: String) = car[name]!!.jsonPrimitive.content
        fun number(name: String) = car[name]!!.jsonPrimitive.doubleOrNull!!
        VehicleSummary(
            text("id"), text("name"), CarFacts(number("referenceWhPerKm"), number("usableKwh"), number("grossKwh")),
            CarNumbers(text("name"), number("usableKwh"), number("grossKwh"), number("referenceWhPerKm"), number("massKg"), number("acKw"), number("dcKw"), setOf(VehiclePlug.CCS2)),
            kind = CarKind(text("make"), text("model"), text("version"), car["firstYear"]!!.jsonPrimitive.int, car["lastYear"]!!.jsonPrimitive.int),
        )
    }
}

class CarsTest {
    private val index = CarIndex(REAL_CARS)
    private fun found(text: String) = index.find(text).map { it.name }

    @Test
    fun `a search forgives the order, the dots and the spaces`() {
        assertTrue(found("id4").let { it.size >= 2 && it.all { name -> "ID.4" in name } })
        for (same in listOf("ID.4", "id 4 vw", "vw id4", "4 id volkswagen", "volkswagen id.4")) assertEquals(same, found("id4").toSet(), found(same).filter { "ID.4" in it }.toSet())
        assertTrue(found("model3").let { it.isNotEmpty() && it.all { name -> "Model 3" in name } })
        assertEquals(found("model3"), found("tesla model 3").filter { "Model 3" in it })
        assertTrue(found("citroen").isNotEmpty() && found("citroen").all { "Citroën" in it })
        assertTrue(found("mercedes eqa 300").first().startsWith("Mercedes-Benz EQA 300"))
        assertTrue("Volkswagen e-Golf 2019" in found("golf") && found("golf").all { "Golf" in it })
        assertTrue("the year too", "Volkswagen e-Golf 2019" in found("volkswagen 2019") && found("volkswagen 2019").size < found("volkswagen").size)
        assertTrue(found("zeekr 95 kwh").let { it.isNotEmpty() && it.all { name -> "Zeekr" in name } })
        assertEquals(emptyList<String>(), found("  "))
        assertEquals(emptyList<String>(), found("xyzzy"))
    }

    @Test
    fun `the car that begins with the word comes first`() {
        assertTrue(found("ix").first().startsWith("BMW iX"))
        assertTrue(found("3").first().let { "Model 3" in it || "ID.3" in it || "Polestar 3" in it || "#3" in it })
        // While somebody types, the first letters are enough.
        for (text in listOf("p", "po", "pol", "pole")) assertTrue(text, found(text).isNotEmpty())
        assertTrue(found("pole").all { it.startsWith("Polestar") })
    }

    @Test
    fun `a small mistake still finds the car, and only when nothing fits`() {
        for ((typed, make) in listOf("volkswagon" to "Volkswagen", "hyundia" to "Hyundai", "teslla" to "Tesla", "porshe" to "Porsche", "mercdes" to "Mercedes", "polstar" to "Polestar", "peugot" to "Peugeot", "renalt" to "Renault"))
            assertTrue("$typed: ${found(typed).take(3)}", found(typed).isNotEmpty() && found(typed).all { it.startsWith(make) })
        assertTrue(found("ionic 5").all { "IONIQ 5" in it } && found("ionic 5").isNotEmpty())
        assertEquals("a wrong number is another car", emptyList<String>(), found("id99"))
        assertEquals(listOf(0, 1, 1, 1, 1), listOf("tesla" to "tesla", "tesal" to "tesla", "tsla" to "tesla", "teslaa" to "tesla", "tezla" to "tesla").map { (a, b) -> mistakes(a, b) })
    }

    @Test
    fun `the steps lead to every car, once`() {
        val skoda = VehicleSummary("s", "Škoda Enyaq 2024", kind = CarKind("Škoda", "Enyaq", "", 2024, 2024))
        CarIndex(REAL_CARS + skoda).run {
            assertEquals(listOf("Rolls-Royce", "Škoda", "Smart"), makes.map { it.text }.filter { it in setOf("Smart", "Škoda", "Rolls-Royce") })
            assertTrue(skoda in find("skoda") && skoda in find("škoda enyaq") && skoda in find("skdoa"))
        }
        val all = index.makes.flatMap { make -> index.models(make.text).flatMap { model -> index.versions(make.text, model.text) } }
        assertEquals(REAL_CARS.size, all.size)
        assertEquals(REAL_CARS.toSet(), all.toSet())
        assertTrue("no step is long: ${index.makes.size}", index.makes.size < 60 && index.makes.all { index.models(it.text).size < 30 })
        assertEquals("Mercedes-Benz", index.makes.single { it.text.startsWith("Merc") }.text)
        // Two rows of one step never look the same.
        for (make in index.makes) for (model in index.models(make.text)) {
            val looks = index.versions(make.text, model.text).map { listOf(it.kind!!.version, years(it.kind), it.numbers!!.usableKwh, it.numbers!!.dcKw) }
            assertEquals("${make.text} ${model.text}", looks.size, looks.distinct().size)
        }
    }

    @Test
    fun `an older server without the make still has steps`() {
        val old = CarIndex(REAL_CARS.map { it.copy(kind = null) } + listOf("Alfa Romeo Junior 2024", "Land Rover Defender 2025 to 2026", "Own car of an old server").mapIndexed { i, name -> VehicleSummary("x$i", name, own = i == 2) })
        assertEquals("Junior", old.models("Alfa Romeo").single().text)
        assertEquals("2025 to 2026", years(old.versions("Land Rover", "Defender").single().place()))
        assertTrue(old.makes.map { it.text }.containsAll(listOf("Volkswagen", "Mercedes-Benz", "Rolls-Royce", "MG Motor", "GAC Aion")))
        assertEquals(REAL_CARS.size + 2, old.makes.sumOf { make -> old.models(make.text).sumOf { old.versions(make.text, it.text).size } })
        assertEquals("Own car of an old server", old.own.single().name)
        assertEquals("Own car of an old server", old.find("own car").first().name)
        assertNull(old.own.single().place())
        assertEquals(found("id4").toSet(), old.find("id4").map { it.name }.toSet())
    }

    @Test
    fun `400 cars and a model with eight versions are found at once`() {
        val many = REAL_CARS + (1..8).map { version(it) } + (1..150).map { VehicleSummary("m$it", "Make${it % 40} Model $it 2020", kind = CarKind("Make${it % 40}", "Model $it", "", 2020, 2020)) }
        assertTrue(many.size >= 400)
        val big = CarIndex(many)
        assertEquals((1..8).map { "l$it" }.toSet(), big.versions("Exampletown", "Leaflet").map { it.id }.toSet())
        assertEquals("the smaller battery first, then the newer one", listOf("l2", "l1"), big.versions("Exampletown", "Leaflet").filter { it.numbers!!.usableKwh == 21.0 }.map { it.id })
        val started = System.nanoTime()
        repeat(20) { CarIndex(many).run { makes; find("volkswagon id"); find("a") } }
        println("CARS ${many.size}: ${(System.nanoTime() - started) / 20_000_000.0} ms for the index and two searches")
    }

    private fun version(i: Int) = VehicleSummary("l$i", "Exampletown Leaflet $i", numbers = CarNumbers("", 20.0 + (i + 1) / 2, 40.0, 160.0, 1500.0, 7.0, 50.0, emptySet()), kind = CarKind("Exampletown", "Leaflet", "", 2010 + i, 2011 + i))
}
