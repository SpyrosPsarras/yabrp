package yabrp.shared.share

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Public places only. The expanded links are built from web links, not from real shares. */
class ShareParserTest {
    private fun parse(url: String) = ShareParser.parse(url)

    @Test
    fun `a place uses the pin, not the camera`() {
        val shared = parse("https://www.google.com/maps/place/Brandenburg+Gate/@52.5200,13.3700,17z/data=!3m1!4b1!4m6!3m5!1s0x47a851c655f20989:0x26bbfb4e84674c63!8m2!3d52.5162746!4d13.3777041!16zL20v")
        assertEquals(Shared(ShareKind.PLACE, listOf(SharedPlace("Brandenburg Gate", 52.5162746, 13.3777041))), shared)
    }

    @Test
    fun `a dropped pin has a position and no name`() {
        val pin = listOf(SharedPlace(null, 52.516275, 13.377704))
        assertEquals(pin, parse("https://www.google.com/maps/search/52.516275,+13.377704?entry=tts").places)
        assertEquals(pin, parse("https://maps.google.com/?q=52.516275,13.377704&g_st=ac").places)
    }

    @Test
    fun `an address without a position keeps its name`() {
        assertEquals(listOf(SharedPlace("Brandenburg Gate, Berlin", null, null)), parse("https://maps.google.com/?q=Brandenburg+Gate,+Berlin&ftid=0x47a8:0x26bb").places)
    }

    @Test
    fun `directions keep the order of their stops`() {
        val shared = parse("https://www.google.com/maps/dir/Brandenburg+Gate/52.5096,13.3759/Alexanderplatz/Reichstag/East+Side+Gallery/data=!4m2!1d13.1!2d52.1!1d13.3!2d52.3!1d13.4!2d52.4!1d13.5!2d52.5")
        assertEquals(listOf("Brandenburg Gate", null, "Alexanderplatz", "Reichstag", "East Side Gallery"), shared.places.map { it.name })
        assertEquals(listOf(52.1, 52.5096, 52.3, 52.4, 52.5), shared.places.map { it.lat })
        assertFalse(shared.fromHere)
    }

    @Test
    fun `directions with an empty start begin at the phone`() {
        val shared = parse("https://www.google.com/maps/dir//Alexanderplatz/@52.5,13.3,14z/data=!4m2!1d13.41!2d52.52")
        assertTrue(shared.fromHere)
        assertEquals(listOf(SharedPlace("Alexanderplatz", 52.52, 13.41)), shared.places)
        assertTrue(parse("https://www.google.com/maps/dir/?api=1&destination=Alexanderplatz").fromHere)
    }

    @Test
    fun `positions are not guessed when the count differs`() {
        val shared = parse("https://www.google.com/maps/dir/A/B/C/data=!1d13.1!2d52.1")
        assertEquals(3, shared.places.size)
        assertTrue(shared.places.all { it.lat == null })
    }

    @Test
    fun `the documented directions link works`() {
        val shared = parse("https://www.google.com/maps/dir/?api=1&origin=Brandenburg+Gate&destination=Alexanderplatz&waypoints=Reichstag%7CPotsdamer+Platz")
        assertEquals(listOf("Brandenburg Gate", "Reichstag", "Potsdamer Platz", "Alexanderplatz"), shared.places.map { it.name })
    }

    @Test
    fun `lists and rubbish are named as such`() {
        assertEquals(ShareKind.LIST, parse("https://www.google.com/maps/placelists/list/abc123").kind)
        assertEquals(ShareKind.LIST, parse("https://www.google.com/maps/@52.5,13.3,12z/data=!4m3!11m2!2sabc!3e3").kind)
        assertEquals(ShareKind.UNKNOWN, parse("https://example.com/maps/place/X").kind)
        assertEquals(ShareKind.UNKNOWN, parse("https://www.google.com/maps").kind)
        parse("https://www.google.com/maps/dir/%ZZ") // must not throw
        parse("https://www.google.com/maps/place/")
        assertEquals(listOf(SharedPlace(null, null, null)), parse("https://maps.google.com/?q=952.5,13.3").places)
    }

    @Test
    fun `finds the link in the shared text`() {
        assertEquals("https://maps.app.goo.gl/AbC123?g_st=ac", ShareParser.findUrl("Brandenburg Gate\nPariser Platz, Berlin\nhttps://maps.app.goo.gl/AbC123?g_st=ac"))
        assertNull(ShareParser.findUrl("no link"))
    }

    @Test
    fun `only https links to Google hosts count`() {
        assertTrue(ShareParser.isGoogle("https://maps.app.goo.gl/x"))
        assertTrue(ShareParser.isGoogle("https://www.google.co.uk/maps"))
        assertFalse(ShareParser.isGoogle("https://google.com.evil.example/maps"))
        assertFalse(ShareParser.isGoogle("https://notgoogle.com/maps"))
        assertFalse(ShareParser.isGoogle("http://www.google.com/maps"))
    }

    @Test
    fun `the consent page gives the real link`() {
        assertEquals("https://www.google.com/maps/place/X", ShareParser.unwrapConsent("https://consent.google.com/m?continue=https://www.google.com/maps/place/X&gl=DE"))
    }
}
