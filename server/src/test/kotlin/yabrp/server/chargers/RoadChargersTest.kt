package yabrp.server.chargers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class RoadChargersTest {
    @TempDir
    lateinit var dir: Path

    private val store by lazy { ChargerStore(Database(dir.resolve("test.db")).apply { migrate() }) }
    private val oslo = LatLon(59.91, 10.75)
    private val gothenburg = LatLon(57.71, 11.97)
    private val copenhagen = LatLon(55.68, 12.57)
    private val hamburg = LatLon(53.55, 9.99)
    private val road = line(oslo, gothenburg, copenhagen, LatLon(55.4, 11.35), LatLon(55.35, 10.9), LatLon(55.5, 9.75), hamburg)
    private val asked = mutableListOf<String>()

    @Test
    fun `the borders name the countries in the order of the road`() {
        assertEquals(listOf("NO", "SE", "DK", "DE"), Borders.along(road).toList())
        assertEquals(listOf("DE"), Borders.along(listOf(hamburg)).toList())
        assertEquals(emptySet(), Borders.along(listOf(LatLon(56.5, 3.0))))
        assertEquals(listOf("US"), Borders.along(listOf(LatLon(39.7, -105.0))).toList())
    }

    @Test
    fun `a trip loads the countries on its road that are not here yet`() = runBlocking {
        store.replace("NO", listOf(charger("no", oslo)))
        val chargers = RoadChargers(store, this) { load(it) }

        assertEquals(setOf("test:no", "test:DE"), chargers.near(road, 1_000.0).map { it.id }.toSet())
        assertEquals(setOf("SE", "DK", "DE"), asked.toSet())
        assertNull(chargers.missing(road))

        chargers.near(road, 1_000.0)
        assertEquals(3, asked.size)
    }

    @Test
    fun `a plan does not wait forever and says what is missing`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val arrives = CompletableDeferred<Unit>()
        val chargers = RoadChargers(store, scope, patience = 50.milliseconds) { arrives.await(); load(it) }
        runBlocking {
            assertEquals(emptyList(), chargers.near(listOf(hamburg), 1_000.0))
            assertEquals(
                "yabrp has no charger data for Germany yet. It is loading Germany now, so try again in a few minutes",
                chargers.missing(listOf(hamburg)),
            )
            arrives.complete(Unit)
        }
        val patient = RoadChargers(store, scope, patience = 1.minutes) { load(it) }
        assertEquals(1, runBlocking { patient.near(listOf(hamburg), 1_000.0) }.size)
    }

    @Test
    fun `it says what is loading, for how long, and how long that takes`() = runBlocking {
        val arrives = CompletableDeferred<Unit>()
        val chargers = RoadChargers(store, CoroutineScope(Dispatchers.Default), patience = 10.milliseconds) { arrives.await(); load(it) }
        assertEquals(emptyList(), chargers.loading())

        chargers.prepare(listOf(hamburg))

        val now = chargers.loading().single()
        assertEquals(listOf("Germany", 0L), listOf(now.name, now.sinceS))
        assertEquals(150, now.aboutS)
        arrives.complete(Unit)
        chargers.wait(listOf(hamburg), 5.seconds)
        assertEquals(emptyList(), chargers.loading())
        // The next country takes about as long as the last one.
        val slow = CompletableDeferred<Unit>()
        val next = RoadChargers(store, CoroutineScope(Dispatchers.Default)) { if (it == "DK") slow.await() else load(it) }
        next.wait(listOf(gothenburg), 5.seconds)
        next.prepare(listOf(copenhagen))
        assertEquals(5, next.loading().single().aboutS)
        slow.complete(Unit)
    }

    @Test
    fun `a country that fails is named and not asked for by every plan`() = runBlocking {
        val chargers = RoadChargers(store, CoroutineScope(Dispatchers.Default)) { asked += it; error("no answer") }
        repeat(2) { chargers.near(listOf(hamburg), 1_000.0) }

        assertEquals(listOf("DE"), asked)
        assertEquals(
            "yabrp has no charger data for Germany yet. Loading Germany failed, and the log of the server says why",
            chargers.missing(listOf(hamburg)),
        )
    }

    private fun load(country: String) = synchronized(asked) {
        asked += country
        store.replace(country, listOf(charger(country, if (country == "DE") hamburg else LatLon(0.0, 0.0))))
    }

    /** With a point about every km. */
    private fun line(vararg corners: LatLon) = corners.toList().zipWithNext().flatMap { (a, b) ->
        List(300) { LatLon(a.lat + (b.lat - a.lat) * it / 300, a.lon + (b.lon - a.lon) * it / 300) }
    } + corners.last()

    private fun charger(id: String, place: LatLon) =
        Charger("test:$id", id, place, null, listOf(Connector(Plug.CCS2, 150.0, 2)), "test", "credit", null)
}
