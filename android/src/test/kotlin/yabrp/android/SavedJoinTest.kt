package yabrp.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.shared.api.SavedChange
import yabrp.shared.api.SavedEntry
import yabrp.shared.api.SavedRules
import yabrp.shared.api.SavedSync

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

    /** The server: every entry with the deletions, and the page that changes them. */
    private val book = mutableMapOf<Pair<String, String>, SavedEntry>()
    private var head = ""
    private var versions = 0
    private var down = false
    private var old = false
    private var syncs = 0

    /** Phones by their access code: without a network, and one whose next join gets through but its answer does not. */
    private val offline = mutableSetOf<String>()
    private val cut = mutableSetOf<String>()

    private fun merge(sync: SavedSync) = SavedRules.merge(book, sync, { "v${versions++}" }, head) { null }.also { merged ->
        merged.changed.forEach { book[it.kind to it.name] = it }
        head = merged.reply.head
    }

    /** The page changes an entry, which is always kept. Null deletes it. Returns the value that the page had on its screen. */
    private fun page(name: String, label: String?, kind: String = "places"): String? {
        val row = book[kind to name]
        if (label == null && row?.value == null) return null
        merge(SavedSync(changes = listOf(SavedChange(kind, name, label?.let { place(it) }, row?.version ?: "page"))))
        return row?.value?.label()
    }

    private fun place(label: String) = Json.parseToJsonElement("""{"label":"$label","lat":60.0,"lon":10.0}""")
    private fun JsonElement.label() = jsonObject["label"].toString().trim('"')
    private fun onServer(kind: String = "places") = book.values.filter { it.kind == kind && it.value != null }.associate { it.name to it.value!!.let { v -> if (kind == "places") v.label() else "trip" } }

    private val server = TinyServer { asked -> synchronized(book) { answer(asked) } }

    private fun answer(asked: Asked): Pair<Int, String> {
        val phone = asked.headers["authorization"].orEmpty().removePrefix("Bearer ")
        return when {
            down || phone in offline -> 503 to """{"code":"UNAVAILABLE","message":"The server is down"}"""
            "/status" in asked.line -> 200 to (if (old) """{"version":"9.1","sources":"dev","chargers":10}""" else """{"version":"10","sources":"dev","chargers":10,"api":10,"savedHead":"$head"}""")
            "/saved/sync" in asked.line -> if (old) 404 to """{"code":"NOT_FOUND","message":"This address does not exist"}""" else {
                syncs++
                val reply = merge(Json.decodeFromString<SavedSync>(asked.body)).reply
                if (cut.remove(phone)) 503 to """{"code":"UNAVAILABLE","message":"The answer got lost"}""" else 200 to Json.encodeToString(reply)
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
        merge(SavedSync(changes = listOf(SavedChange("trips", "Page trip", Json.parseToJsonElement("""[{"label":"A","lat":60.0,"lon":10.0,"charger":{"id":"c1"},"chosen":true,"wish":{"leaveAt":"2026-12-30T14:00","stay":30}},{"label":"B","lat":61.0,"lon":10.0}]"""), "page"))))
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
    fun `changes on both sides while the phone is offline keep both values, and a deletion loses against a change`() {
        page("Lake", "Lake")
        val phone = phone("Home", "Work", "Gym").again()
        down = true
        phone.savePlace("Home", Place("New home", 59.5, 10.5))
        phone.savePlace("Work", Place("Phone work", 59.5, 10.5))
        phone.forgetPlace("Gym")
        main.idle()
        down = false
        page("Work", "Page work")
        page("Lake", null)
        page("Gym", "Page gym")
        down = true
        phone.savePlace("Lake", Place("Phone lake", 59.0, 10.0))
        main.idle()
        down = false
        phone.again()
        assertEquals(mapOf("Home" to "New home", "Work" to "Page work", "Work (phone)" to "Phone work", "Lake" to "Phone lake", "Gym" to "Page gym"), phone.places.toSortedMap())
        assertEquals(phone.places.toSortedMap(), onServer().toSortedMap())
    }

    @Test
    fun `a phone with a wrong clock and a server whose clock goes back lose nothing`() {
        val phone = phone("Home").again()
        clock -= 86_400_000L * 365
        phone.savePlace("Home", Place("Home of a slow phone", 59.5, 10.5))
        main.idle()
        assertEquals("Home of a slow phone", onServer()["Home"])
        assertEquals("Home of a slow phone", page("Home", "Page home"))
        assertEquals("Page home", phone.again().places["Home"])
    }

    @Test
    fun `a deletion on one side does not come back from the other`() {
        page("Lake", "Lake")
        val phone = phone("Home", "Work").again()
        phone.forgetPlace("Work")
        main.idle()
        assertEquals(mapOf("Home" to "Home", "Lake" to "Lake"), onServer().toSortedMap())
        page("Lake", null)
        phone.again()
        assertEquals(mapOf("Home" to "Home"), phone.places)
        // A restart changes nothing.
        assertEquals(mapOf("Home" to "Home"), model().again().places)
    }

    @Test
    fun `a new server or one from a backup never empties the phone, and gets everything again`() {
        page("Lake", "Lake")
        val phone = phone("Home", "Work").again()
        val backup = book.toMap()
        val backupHead = head
        phone.savePlace("Gym", Place("Gym", 59.0, 10.0))
        main.idle()
        // The page changes so much after the backup that a counter would be past the phone's.
        repeat(5) { page("Bike $it", "Bike $it") }
        phone.again()
        book.clear()
        book.putAll(backup)
        head = backupHead
        phone.again()
        assertEquals(mapOf("Gym" to "Gym", "Home" to "Home", "Lake" to "Lake", "Work" to "Work") + (0 until 5).associate { "Bike $it" to "Bike $it" }, phone.places.toSortedMap())
        assertEquals(phone.places.toSortedMap(), onServer().toSortedMap())
        // An empty new server.
        book.clear()
        head = ""
        phone.again()
        assertEquals(phone.places.toSortedMap(), onServer().toSortedMap())
        assertEquals(9, phone.places.size)
    }

    @Test
    fun `entries of the page come back from a phone as they were, and not twice`() {
        merge(SavedSync(changes = listOf(SavedChange("places", "Home", Json.parseToJsonElement("""{"label":"Page home","lat":60.0,"lon":10.0,"chosen":true,"pageOnly":1}"""), "page"))))
        val phone = phone().again()
        val backup = book.toMap()
        page("Home", "Changed")
        phone.again()
        book.clear()
        book.putAll(backup)
        head = "back"
        phone.again()
        // The phone had "Changed", which the backup does not know, so both stay. "Page home" with all its fields is there once.
        assertEquals(mapOf("Home" to "Page home", "Home (phone)" to "Changed"), onServer())
        assertTrue("pageOnly" in book.getValue("places" to "Home").value.toString())
        // An empty server gets the entry of the page with all its fields, so the backup knows it as the same.
        book.clear()
        head = ""
        phone.again()
        assertTrue("pageOnly" in book.getValue("places" to "Home").value.toString())
        book.clear()
        book.putAll(backup)
        head = "back again"
        phone.again()
        assertEquals(mapOf("Home" to "Page home", "Home (phone)" to "Changed"), onServer())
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

    @Test
    fun `a full server takes no rename, and the phone keeps its own Home, says so, and does not send it at each start`() {
        repeat(SavedRules.MOST_LIVE - 1) { page("Place $it", "Page $it") }
        page("Home", "Page home")
        val phone = phone("Home").again()
        assertEquals("Home", phone.places["Home"])
        assertEquals("Page home", onServer()["Home"])
        assertEquals(setOf("places/Home"), phone.state.value.onlyHere.keys)
        val before = syncs
        model().again()
        assertEquals(before, syncs)
        assertEquals(setOf("places/Home"), model().state.value.onlyHere.keys)
    }

    /** One random run: three phones with wrong clocks and the page change, delete, join, lose their network or an answer, restart, and the server comes back from a backup. */
    private fun random(seed: Int) {
        val random = kotlin.random.Random(seed)
        book.clear()
        head = ""
        offline.clear()
        cut.clear()
        val names = listOf("Home", "Work", "home", "Home ", "Gym", "A".repeat(52) + " one 1", "A".repeat(52) + " two 2")
        val log = mutableListOf<String>()
        // A value may go only when somebody who had it on the screen changed or deleted its entry.
        val written = mutableListOf<Pair<String, String>>()
        val replaced = mutableSetOf<String>()
        val exempt = mutableSetOf<String>()
        var count = 0
        fun label() = "v$seed-${count++}"
        val stores = List(3) { i ->
            val map = mutableMapOf("server" to server.url, "token" to "p$i", "origins" to "known")
            // Two phones had places before this version.
            if (i < 2) {
                val own = names.shuffled(random).take(2).associateWith { Place(label(), 59.0, 11.0) }
                own.forEach { (name, place) -> written += name to place.label }
                map["places"] = Json.encodeToString(own)
            }
            object : Store {
                override fun get(name: String) = map[name]
                override fun set(name: String, value: String?) { if (value == null) map -= name else map[name] = value }
            }
        }
        // Clocks that are wrong by up to a year, and that jump.
        val skew = LongArray(3) { random.nextLong(-31_536_000_000L, 31_536_000_000L) }
        fun model(i: Int) = Model(stores[i], CoroutineScope(life + main), { MapKey.NONE }, { 59.91 to 10.75 }, { listOf(it) }, { clock + skew[i] })
        val phones = MutableList(3) { model(it) }
        names.shuffled(random).take(2).forEach { name -> label().also { page(name, it); written += name to it } }
        var backup: Pair<Map<Pair<String, String>, SavedEntry>, String>? = null
        repeat(80) {
            clock += random.nextLong(1, 600_000)
            val i = random.nextInt(3)
            val name = names.random(random)
            val mine = phones[i].state.value.places[name]?.label
            when (random.nextInt(13)) {
                0, 1 -> label().let { phones[i].savePlace(name, Place(it, 59.0, 11.0)); written += name to it; mine?.let(replaced::add); log += "phone $i saves $name $it over $mine" }
                2 -> { phones[i].forgetPlace(name); mine?.let(replaced::add); log += "phone $i deletes $name $mine" }
                3 -> label().let { new -> page(name, new)?.let(replaced::add); written += name to new; log += "page saves $name $new" }
                4 -> page(name, null)?.let { replaced += it; log += "page deletes $name $it" }
                5 -> { if (!offline.remove("p$i")) offline += "p$i"; log += "phone $i network ${"p$i" !in offline}" }
                6 -> { cut += "p$i"; log += "phone $i loses its next answer" }
                7 -> { phones[i] = model(i); log += "phone $i restarts" }
                8 -> { backup = book.toMap() to head; log += "backup" }
                9 -> backup?.let { (rows, then) ->
                    // What only the page had after the backup is gone with it. That is the backup, not the join.
                    val phoneLabels = phones.flatMap { it.places.values }.toSet()
                    book.values.filter { it.value != null && rows[it.kind to it.name] != it }.map { it.value!!.label() }.filter { it !in phoneLabels }.forEach { exempt += it }
                    book.clear()
                    book.putAll(rows)
                    head = then
                    log += "server from the backup"
                }
                10 -> { skew[i] = random.nextLong(-31_536_000_000L, 31_536_000_000L); log += "phone $i clock jumps" }
                else -> { phones[i].refresh(); log += "phone $i joins" }
            }
            main.idle()
        }
        offline.clear()
        cut.clear()
        repeat(4) { phones.forEach { it.refresh(); main.idle() } }
        val there = onServer()
        val why = "seed $seed:\n${log.joinToString("\n")}\nserver $there"
        for ((name, value) in written) {
            if (value in exempt || value in replaced) continue
            assertTrue("$value of $name is lost. $why", value in there.values)
        }
        assertEquals(why, there.size, there.values.toSet().size)
        phones.forEachIndexed { n, phone -> assertEquals("phone $n. $why", there, phone.places) }
    }

    @Test
    fun `random phones and the page lose nothing that nobody deleted or changed`() {
        (System.getProperty("savedRuns") ?: "1..40").split("..").let { it.first().toInt()..it.last().toInt() }.forEach(::random)
    }
}
