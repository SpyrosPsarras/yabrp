package yabrp.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import yabrp.android.GeoAsk.How

/** The examples are those of Google's page about navigation intents. */
class GeoAskTest {
    private fun go(link: String, action: String = CAR_NAVIGATE) = geoAsk(action, link) as GeoAsk.Go

    @Test
    fun `navigate to words, to a position, and to both`() {
        assertEquals(GeoAsk.Go("Googleplex", null, How.START), go("geo:0,0?q=Googleplex"))
        assertEquals(GeoAsk.Go("1600 Amphitheatre parkway", null, How.STOP_ON_THE_WAY), go("geo:0,0?q=1600+Amphitheatre+parkway&mode=b&intent=add_a_stop"))
        val both = go("geo:1.1,2.2?q=Starbucks+on+Main+Street&mode=w&intent=navigation", NAVIGATE)
        assertEquals(Place("Starbucks on Main Street", 1.1, 2.2), both.place)
        assertEquals(Place("1.1000 2.2000", 1.1, 2.2), go("geo:1.1,2.2?mode=w&intent=directions").place)
        assertEquals(How.ONLY_SHOW, go("geo:1.1,2.2?intent=directions").how)
        assertEquals("a place in the words", Place("Treasure", 34.99, -106.61), go("geo:0,0?q=34.99,-106.61(Treasure)").place)
        assertEquals("Kvænangen Ø", go("geo:0,0?q=Kv%C3%A6nangen%20%C3%98").words)
    }

    @Test
    fun `a search shows a list, and a link to a place does not start by itself`() {
        assertEquals(GeoAsk.Find("restaurants nearby"), geoAsk("android.intent.action.VIEW", "geo:0,0?q=restaurants+nearby"))
        assertEquals(How.ONLY_SHOW, (geoAsk("android.intent.action.VIEW", "geo:59.91,10.75?z=11") as GeoAsk.Go).how)
    }

    @Test
    fun `other actions, and what is no such link`() {
        assertEquals(GeoAsk.End, geoAsk("android.intent.action.VIEW", "geo.action:?act=exit_navigation"))
        assertEquals(GeoAsk.Voice(false), geoAsk("android.intent.action.VIEW", "geo.action:?act=mute"))
        assertEquals(GeoAsk.Unknown, geoAsk("android.intent.action.VIEW", "geo.action:?act=report_crash&accident_type=major"))
        for (bad in listOf(null, "", "geo", "geo:", "geo:0,0", "geo:95,10", "geo:a,b?q=", "https://example.com?q=1,2", "tel:12")) assertNull(bad, geoAsk(NAVIGATE, bad))
        assertEquals("%zz", (geoAsk(NAVIGATE, "geo:0,0?q=%zz") as GeoAsk.Go).words)
    }
}
