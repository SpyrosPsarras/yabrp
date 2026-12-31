package yabrp.server.vehicles

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import yabrp.server.google.externalSources
import yabrp.server.db.Database
import yabrp.server.planner.Charger
import yabrp.server.planner.ChargerSource
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Planner
import yabrp.server.planner.Plug
import yabrp.shared.api.CarValue
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Stop
import yabrp.shared.plan.ValueOrigin
import yabrp.shared.plan.VehiclePlug
import yabrp.shared.plan.VehicleProfile
import yabrp.shared.plan.facts
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CatalogueTest {
    @Test
    fun `the e-Golf is the first of many cars, and no two have the same ID or name`() {
        assertEquals("vw-e-golf-2019", catalogue.first().id)
        assertTrue(catalogue.size > 200, "${catalogue.size}")
        assertEquals(catalogue.size, catalogue.distinctBy { it.id }.size)
        assertEquals(catalogue.size, catalogue.distinctBy { it.name }.size)
        assertTrue(catalogue.all { Regex("[a-z0-9-]+").matches(it.id) })
    }

    @Test
    fun `every car has its make, model, version and years, and no two look the same in the list`() {
        assertEquals(catalogue.map { it.id }.toSet(), carKinds.keys)
        for (car in catalogue) carKinds.getValue(car.id).run {
            assertTrue(make.isNotBlank() && model.isNotBlank() && version == version.trim(), car.name)
            assertTrue(firstYear in 2010..lastYear && "$firstYear" in car.name && "$lastYear" in car.name, car.name)
        }
        assertEquals(catalogue.size, catalogue.distinctBy { carKinds.getValue(it.id) to listOf(it.usableKwh, it.dcKw) }.size)
        // More than one word, so the first word of the name is not the make.
        assertEquals("MG Motor", carKinds.getValue("mg-motor-mg4-2023").make)
        // The same make has one spelling.
        val makes = carKinds.values.map { it.make }.distinct()
        assertEquals(makes.size, makes.distinctBy { it.lowercase() }.size)
    }

    @Test
    fun `the numbers of every car can be right`() {
        for (car in catalogue) {
            assertTrue(car.usableKwh < car.grossKwh && car.usableKwh in 15.0..150.0, car.name)
            assertTrue(car.massKg in 900.0..3500.0, car.name)
            assertTrue(car.referenceWhPerKm in 130.0..330.0, car.name)
            assertTrue(car.dcKw in 20.0..500.0 && car.acKw in 3.0..22.0, "${car.name} ${car.acKw}")
            assertTrue(VehiclePlug.TYPE2 in car.plugs && car.plugs.size > 1, car.name)
            assertEquals(null, car.facts.problem(yabrp.shared.car.CarValues(car.referenceWhPerKm, car.usableKwh)))
        }
    }

    @Test
    fun `every value of every car says where it comes from, and a guess is called one`() {
        val named = setOf("id", "name", "origins", "source", "healthPercent", "chargeCurve")
        val fields = VehicleProfile.serializer().descriptor.elementNames.toSet() - named
        for (car in catalogue) assertEquals(fields, car.origins.keys, car.name)
        for (car in catalogue.drop(1)) {
            // open-ev-data has none of these.
            for (guess in listOf("referenceWhPerKm", "airShare", "driveEfficiency", "regenMaxKw", "auxTable", "chargeKneePercent")) assertEquals(ValueOrigin.ESTIMATE, car.origins[guess], "${car.name} $guess")
            assertEquals(if ("Weight" in car.source!!) ValueOrigin.RDW else ValueOrigin.OPEN_EV_DATA, car.origins["massKg"], car.name)
            // A car is from the dataset or from the documents of its maker, never from both.
            assertEquals("open-ev-data" in car.source!!, ValueOrigin.SPECIFICATION !in car.origins.values, car.name)
        }
        val leaf = assertNotNull(catalogue.find { it.id == "nissan-leaf-2023" })
        assertEquals(ValueOrigin.ESTIMATE, leaf.origins["usableKwh"])
    }

    @Test
    fun `a weight that open-ev-data lacks is from the Dutch vehicle register`() {
        val enyaq = assertNotNull(catalogue.find { it.id == "skoda-enyaq-iv-80-2023" })
        assertEquals(2111.0, enyaq.massKg)
        assertEquals(ValueOrigin.RDW, enyaq.origins["massKg"])
        assertEquals(ValueOrigin.OPEN_EV_DATA, enyaq.origins["usableKwh"])
        assertTrue("CC0" in enyaq.source!!)
        assertTrue(catalogue.any { it.id.startsWith("skoda-elroq") } && catalogue.any { it.id.startsWith("jaguar-i-pace") })
        assertTrue("opendata.rdw.nl" in java.io.File("../NOTICE").readText())
    }

    @Test
    fun `battery, range and consumption of an older car fit together, its plug is right, and every number has a link or is a guess`() {
        val older = Json.parseToJsonElement(java.io.File("../tools/cars/older.json").readText()).jsonArray.map { it.jsonObject }
        val shipped = catalogue.filter { "documents of the maker" in it.source.orEmpty() }
        assertTrue(older.size >= 30)
        assertTrue(listOf("volkswagen-e-up-2020", "bmw-i3-120-ah-2018", "bmw-i3s-120-ah-2018").all { id -> catalogue.single { it.id == id }.name.contains("with CCS") })
        assertEquals(older.size, shipped.size)
        for (one in older) {
            fun text(name: String) = one.getValue(name).jsonPrimitive.content
            fun number(name: String) = one.getValue(name).jsonPrimitive.double
            val kind = yabrp.shared.api.CarKind(text("make"), text("model"), text("version"), text("firstYear").toInt(), text("lastYear").toInt())
            val car = catalogue.single { carKinds[it.id] == kind }
            // The consumption is measured at the socket, so the usable battery is a part of it. The e-Golf has 0.90. This finds the battery of another version, but not always the whole battery in place of the usable one.
            val part = number("usableKwh") * 1000 / number("wltpKm") / number("wltpWhPerKm")
            // The upper limit guards against a battery that is too large. The Zoe is lowest with 0.76, and its maker names the usable battery.
            assertTrue(part in 0.75..0.93, "${car.name} $part")
            assertTrue(car.usableKwh / car.grossKwh in 0.85..0.96, car.name)
            assertEquals(if (kind.model in setOf("Leaf", "e-NV200", "i-MiEV", "iOn", "C-Zero") || kind.model == "Soul" && kind.firstYear < 2019) VehiclePlug.CHADEMO else VehiclePlug.CCS2, car.plugs.single { it != VehiclePlug.TYPE2 }, car.name)
            val links = one.getValue("links").jsonObject
            for (field in listOf("usableKwh", "grossKwh", "acKw", "dcKw", "plugs")) {
                val link = links[field]?.jsonPrimitive?.content
                assertEquals(if (link == null) ValueOrigin.ESTIMATE else ValueOrigin.SPECIFICATION, car.origins[field], "${car.name} $field")
                assertTrue(link == null || link.startsWith("https://") && listOf("ev-database", "abetterrouteplanner", "wikipedia").none { it in link }, "$link")
            }
        }
    }

    @Test
    fun `a car with the numbers of another version is not taken from open-ev-data`() {
        // The 48 kWh of the dataset are those of the Q4 35.
        for (id in listOf("audi-q4-e-tron-40-2023", "audi-q4-e-tron-sportback-48-kwh-2023")) {
            val car = catalogue.single { it.id == id }
            assertEquals(76.6, car.usableKwh)
            assertEquals(ValueOrigin.SPECIFICATION, car.origins["usableKwh"])
        }
        // 365 km with 60 kWh, and 850 km.
        assertTrue(catalogue.none { it.id == "mercedes-benz-eqv-2023" || it.id.startsWith("zeekr-001-140") })
        assertTrue(catalogue.any { it.id == "mercedes-benz-eqv-long-range-2023" })
    }

    /** The dataset often has the highest range of the maker, for the smallest wheels. A plan with it promises too much. */
    @Test
    fun `the range of a car is the usual one of the registered cars, or it is called an estimate`() {
        fun range(id: String) = details(catalogue.single { it.id == id }).values.single { it.name == "Range in the official test" }
        assertEquals(CarValue("Range in the official test", "522 km", ValueOrigin.RDW), range("audi-q8-e-tron-55-2023"))
        // The register has none of them, so nobody can compare it.
        assertEquals(CarValue("Range in the official test", "470 km", ValueOrigin.ESTIMATE), range("lexus-rz-450e-2023"))
        assertEquals(ValueOrigin.OPEN_EV_DATA, range("skoda-enyaq-iv-80-2023").origin)
        assertEquals(ValueOrigin.RDW, range("bmw-i3-120-ah-2018").origin)
        assertTrue(catalogue.single { it.id == "audi-q8-e-tron-55-2023" }.referenceWhPerKm > 240)
        // The e-Golf is made by hand and has a measured consumption.
        assertTrue(details(catalogue.first()).values.none { "Range" in it.name })
    }

    @Test
    fun `the details name each value in words`() {
        val rows = details(catalogue.first { it.id == "volkswagen-id-7-pro-2024" }).values.associateBy { it.name }
        assertEquals("86 kWh", rows.getValue("Usable battery").value)
        assertEquals(ValueOrigin.OPEN_EV_DATA, rows.getValue("Usable battery").origin)
        assertEquals(ValueOrigin.ESTIMATE, rows.getValue("Consumption at 110 km/h").origin)
        assertEquals("Type 2, CCS", rows.getValue("Plugs").value)
    }

    @Test
    fun `the licence of the data comes with the server`() {
        assertTrue("CDLA" in catalogue[1].source!!)
        assertTrue("Community Data License Agreement - Permissive - Version 2.0" in CatalogueTest::class.java.getResource("/vehicles/open-ev-data-LICENCE.md")!!.readText())
        // The image has NOTICE, and the text where NOTICE says.
        assertTrue("in /app/open-ev-data-LICENCE.md" in java.io.File("../NOTICE").readText())
        assertTrue("COPY server/src/main/resources/vehicles/open-ev-data-LICENCE.md /app/\n" in java.io.File("../Dockerfile").readText())
    }

    @Test
    fun `every car can plan a long trip with fast chargers`() {
        val world = externalSources(Database(Path.of("build/unused.db")), mapOf("YABRP_SOURCES" to "fake"))
        val stops = listOf(Stop(59.9111, 10.7528, "Oslo"), Stop(63.4305, 10.3951, "Trondheim"))
        val line = runBlocking { world.routes.route(stops.map { LatLon(it.lat, it.lon) }) }.points
        val chargers = object : ChargerSource {
            val all = line.filterIndexed { i, _ -> i % 80 == 40 }.mapIndexed { i, place -> Charger("test:$i", "C$i", place, null, listOf(Connector(Plug.CCS2, 150.0, 4), Connector(Plug.CHADEMO, 50.0, 1)), "test", "Test", null) }
            override suspend fun near(line: List<LatLon>, distanceM: Double) = all
        }
        for (car in catalogue.filterIndexed { i, _ -> i % 12 == 0 }) {
            val plan = runBlocking { Planner(world.routes, world.elevation, world.weather, chargers).plan(PlanRequest(stops, 90.0, car.id), car) }
            assertEquals(PlanStatus.OK, plan.status, "${car.name}: ${plan.reason}")
        }
    }
}
