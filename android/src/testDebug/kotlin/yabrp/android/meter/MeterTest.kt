package yabrp.android.meter

import org.junit.Assert.assertEquals
import org.junit.Test

class MeterTest {
    @Test
    fun `the paths of OpenFreeMap fall into the kinds of docs-measuring`() {
        assertEquals("tiles", Meter.kind("/planet/20251224_001001_pt/12/2170/1189.pbf"))
        assertEquals("glyphs", Meter.kind("/fonts/Noto%20Sans%20Regular/0-255.pbf"))
        assertEquals("style", Meter.kind("/styles/liberty"))
        assertEquals("sprites", Meter.kind("/sprites/ofm_f384/ofm@2x.png"))
        assertEquals("tilejson", Meter.kind("/planet"))
    }

    @Test
    fun `a tile has its zoom`() {
        assertEquals(12, Meter.zoom("/planet/20251224_001001_pt/12/2170/1189.pbf"))
        assertEquals(-1, Meter.zoom("/fonts/Noto%20Sans%20Regular/0-255.pbf"))
    }
}
