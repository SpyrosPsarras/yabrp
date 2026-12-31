package yabrp.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class TripLinkTest {
    private val trip = TripLink(
        listOf(LinkStop("Ålesund", 62.47, 6.15), LinkStop("Mer, Otta", 61.77, 9.54, "osm:node/1", arrive = 15, chargeTo = 80, stay = 40), LinkStop("Oslo", 59.91, 10.74)), 90, 1_800_000_000_000,
    )

    private fun code(text: String) = "http://server/#trip=" + Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())

    @Test
    fun `a trip comes out of a link as it went in, also from a longer text`() {
        val link = trip.address("http://192.0.2.1:8080/")
        assertTrue(link, link.startsWith("http://192.0.2.1:8080/#trip="))
        assertEquals(trip, readTrip(link))
        assertEquals(trip, readTrip("8 h, 500 km\nOpen in yabrp: $link\nSee you"))
        assertEquals(trip, readTrip(link.replace("http://192.0.2.1:8080/", "yabrp://trip/")))
        val stop = trip.stops[1].place(inside = true)
        assertEquals("osm:node/1", stop.charger!!.id)
        assertEquals(StopWish(arrive = 15, chargeTo = 80, stay = 40), stop.wish)
        assertNull("the destination charges nowhere", trip.stops[1].place(inside = false).charger)
    }

    @Test
    fun `the choice of a charger near a stop goes with the link`() {
        val near = trip.copy(stops = trip.stops.mapIndexed { i, it -> if (i == 1) it.copy(charger = null, chargeNear = yabrp.shared.plan.ChargeNear("osm:node/2", yabrp.shared.plan.VehiclePlug.TYPE2)) else it })
        val read = readTrip(near.address("http://server"))!!
        assertEquals(near, read)
        assertEquals(yabrp.shared.plan.ChargeNear("osm:node/2", yabrp.shared.plan.VehiclePlug.TYPE2), read.stops[1].place(inside = true).wish.chargeNear)
        assertEquals(yabrp.shared.plan.ChargeNear(), readTrip(code("""{"stops":[{"label":"A","lat":60,"lon":10},{"label":"M","lat":60.5,"lon":10,"chargeNear":{}},{"label":"B","lat":61,"lon":10}]}"""))!!.stops[1].place(inside = true).wish.chargeNear)
    }

    @Test
    fun `always goes with the link, and a word that nobody knows is no wish`() {
        val always = trip.copy(stops = trip.stops.mapIndexed { i, it -> if (i == 1) it.copy(charger = null, stayCharge = "always") else it })
        fun of(link: String) = readTrip(link)!!.stops[1].place(inside = true).wish.stayCharge
        assertEquals(yabrp.shared.plan.StayCharge.ALWAYS, of(always.address("http://server")))
        assertNull(of(always.copy(stops = always.stops.map { it.copy(stayCharge = "sometimes") }).address("http://server")))
    }

    @Test
    fun `a link of the page with fields that this app does not know`() {
        val read = readTrip(code("""{"v":2,"stops":[{"label":"A","lat":60,"lon":10,"new":1},{"label":"B","lat":61,"lon":10}],"battery":80}"""))!!
        assertEquals(listOf("A", "B"), read.stops.map { it.label })
        assertEquals(80, read.battery)
    }

    @Test
    fun `a broken or false link gives nothing`() {
        for (bad in listOf("no link", "http://server/#trip=", "http://server/#trip=%%%", "http://server/#trip=abc", code("[]"), code("""{"stops":[]}"""), code("""{"stops":[{"label":"A","lat":60,"lon":10}]}"""), code("""{"stops":[{"label":"A","lat":95,"lon":10},{"label":"B","lat":61,"lon":10}]}"""))) assertNull(bad, readTrip(bad))
        assertEquals(100, readTrip(code("""{"stops":[{"label":"A","lat":60,"lon":10},{"label":"B","lat":61,"lon":10}],"battery":900}"""))!!.battery)
    }
}
