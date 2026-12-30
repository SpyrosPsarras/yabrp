package yabrp.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import yabrp.shared.api.SavedChange
import yabrp.shared.api.SavedRules
import yabrp.shared.api.SavedSync
import yabrp.shared.api.SavedSyncReply

/** Home, Work, bookmarks and trips of the phone together with those of the page, through a server with the rules of SavedRules. */
class SavedJoinTest {
    private val kept = mutableMapOf<String, String>()
    private val store = object : Store {
        override fun get(name: String) = kept[name]
        override fun set(name: String, value: String?) { if (value == null) kept -= name else kept[name] = value }
    }
    private var clock = 1_000_000L
    private val main = MainThread()
    private val life = SupervisorJob()

    /** The server: its store, every entry with the deletions, and the page that changes them. */
    private var storeId = "first"
    private val book = mutableMapOf<Pair<String, String>, SavedChange>()
    private var down = false
    private var old = false
    private var syncs = 0
    private fun stamp() = book.values.maxOfOrNull { it.stamp } ?: 0

    private fun merge(sync: SavedSync) = SavedRules.merge(book, sync, clock) { null }.also { (changed, _) -> changed.forEach { book[it.kind to it.name] = it } }

    /** The page changes an entry, at the time of the server. Null deletes it. */
    private fun page(name: String, label: String?, kind: String = "places") {
        merge(SavedSync(changes = listOf(SavedChange(kind, name, label?.let { place(it) }, clock))))
    }

    private fun place(label: String) = Json.parseToJsonElement("""{"label":"$label","lat":60.0,"lon":10.0}""")
    private fun JsonElement.label() = jsonObject["label"].toString().trim('"')
    private fun onServer(kind: String = "places") = book.values.filter { it.kind == kind && it.value != null }.associate { it.name to it.value!!.let { v -> if (kind == "places") v.label() else "trip" } }

    private val server = TinyServer { asked ->
        when {
            down -> 503 to """{"code":"UNAVAILABLE","message":"The server is down"}"""
            "/status" in asked.line -> 200 to (if (old) """{"version":"9.1","sources":"dev","chargers":10}""" else """{"version":"10","sources":"dev","chargers":10,"api":10,"savedStore":"$storeId","savedStamp":${stamp()}}""")
            "/saved/sync" in asked.line -> if (old) 404 to """{"code":"NOT_FOUND","message":"This address does not exist"}""" else {
                syncs++
                val sync = Json.decodeFromString<SavedSync>(asked.body)
                val refused = merge(sync).second
                val since = if (sync.join) -1 else sync.since
                200 to Json.encodeToString(SavedSyncReply(storeId, stamp(), book.values.filter { it.stamp > since }.sortedBy { it.stamp }, refused))
            }
            else -> 404 to """{"code":"NOT_FOUND","message":"x"}"""
        }
    }

    /** A phone that was set up before, with these places and a trip. */
    private fun phone(vararg places: String, trip: Boolean = false): Model {
        kept["server"] = server.url
        kept["token"] = "code"
        kept["origins"] = "known"
        kept["places"] = Json.encodeToString(places.associateWith { Place(it, 59.0, 11.0) })
        if (trip) kept["trips"] = Json.encodeToString(listOf(SavedTrip("Oslo to Hamar", listOf(HERE, Place("Hamar", 60.8, 11.1)))))
        return model()
    }

    private fun model() = Model(store, CoroutineScope(life + main), { MapKey.NONE }, { 59.91 to 10.75 }, { listOf(it) }, { clock })

    private fun Model.again(): Model {
        refresh()
        main.idle()
        return this
    }

    private val Model.places get() = state.value.places.mapValues { it.value.label }

    @After
    fun stop() = server.close()

    @Test
    fun `the first join keeps everything of the phone and of the page`() {
        page("Home", "Page home")
        merge(SavedSync(changes = listOf(SavedChange("trips", "Page trip", Json.parseToJsonElement("""[{"label":"A","lat":60.0,"lon":10.0,"charger":{"id":"c1"},"chosen":true,"wish":{"leaveAt":"2026-12-30T14:00","stay":30}},{"label":"B","lat":61.0,"lon":10.0}]"""), clock))))
        val phone = phone("Home", "Work", trip = true).again()
        assertEquals(mapOf("Home" to "Page home", "Home (phone)" to "Home", "Work" to "Work"), phone.places.toSortedMap())
        assertEquals(phone.places.toSortedMap(), onServer().toSortedMap())
        assertEquals(setOf("Oslo to Hamar", "Page trip"), phone.state.value.trips.map { it.name }.toSet())
        assertEquals(setOf("Oslo to Hamar", "Page trip"), onServer("trips").keys)
        // The page knows only the ID of a charger, and the time to leave of one day stays behind.
        val stop = phone.state.value.trips.single { it.name == "Page trip" }.stops.first()!!
        assertEquals("c1", stop.charger!!.id)
        assertEquals(30, stop.wish.stay)
        assertNull(stop.wish.leaveAt)
        // The phone's own position stays its own.
        assertEquals(HERE, phone.state.value.trips.single { it.name == "Oslo to Hamar" }.stops.first())

        // Nothing changed: the status says so, and nothing more goes over the network.
        val before = syncs
        phone.again().again()
        assertEquals(before, syncs)
        // After a restart too.
        model().again()
        assertEquals(before, syncs)
    }

    @Test
    fun `changes on both sides while the phone is offline, the newest of each wins, and a deletion stays`() {
        page("Lake", "Lake")
        val phone = phone("Home", "Work").again()
        down = true
        clock += 60_000
        phone.savePlace("Home", Place("New home", 59.5, 10.5))
        main.idle()
        clock += 60_000
        down = false
        page("Work", "Page work")
        page("Lake", null)
        clock += 60_000
        down = true
        phone.savePlace("Lake", Place("Older lake of the phone", 59.0, 10.0).also { clock -= 120_000 })
        clock += 120_000
        main.idle()
        down = false
        phone.again()
        assertEquals(mapOf("Home" to "New home", "Work" to "Page work"), phone.places.toSortedMap())
        assertEquals(phone.places.toSortedMap(), onServer().toSortedMap())
    }

    @Test
    fun `a deletion on one side does not come back from the other`() {
        page("Lake", "Lake")
        val phone = phone("Home", "Work").again()
        clock += 60_000
        phone.forgetPlace("Work")
        main.idle()
        assertEquals(mapOf("Home" to "Home", "Lake" to "Lake"), onServer().toSortedMap())
        clock += 60_000
        page("Lake", null)
        phone.again()
        assertEquals(mapOf("Home" to "Home"), phone.places)
        // A restart changes nothing.
        assertEquals(mapOf("Home" to "Home"), model().again().places)
    }

    @Test
    fun `a new or reset server never empties the phone, and gets everything`() {
        page("Lake", "Lake")
        val phone = phone("Home", "Work").again()
        book.clear()
        storeId = "second"
        phone.again()
        assertEquals(mapOf("Home" to "Home", "Lake" to "Lake", "Work" to "Work"), phone.places.toSortedMap())
        assertEquals(phone.places.toSortedMap(), onServer().toSortedMap())
        // The same store from a backup, a step back.
        book.remove(book.values.maxBy { it.stamp }.let { it.kind to it.name })
        phone.again()
        assertEquals(mapOf("Home" to "Home", "Lake" to "Lake", "Work" to "Work"), onServer().toSortedMap())
    }

    @Test
    fun `an older server has no saved places, and the phone keeps its own without an error`() {
        old = true
        val phone = phone("Home", "Work").again()
        phone.savePlace("Lake", Place("Lake", 60.0, 10.0))
        main.idle()
        assertEquals(mapOf("Home" to "Home", "Lake" to "Lake", "Work" to "Work"), phone.places.toSortedMap())
        assertEquals(0, server.asked.count { "/saved" in it.line })
        assertNull(phone.state.value.error)
    }
}
