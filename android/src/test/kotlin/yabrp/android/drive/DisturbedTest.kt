package yabrp.android.drive

import org.junit.Assert.assertEquals
import org.junit.Test

class DisturbedTest {
    @Test
    fun `a part says what else used the battery, as far as an app sees it`() {
        assertEquals(emptyList<String>(), disturbed("screen on, yabrp shown", false, 1.0, 1.0, 0.0, 50_000))
        assertEquals(listOf("plugged in", "another app in front for a while", "sound played", "other apps used 3000 KB of network"), disturbed("screen on, yabrp shown", true, 1.0, 0.5, 0.6, 3_000_000))
        assertEquals(listOf("screen on for a while"), disturbed("screen off", false, 0.3, 0.0, 0.0, 0))
        assertEquals(listOf("yabrp in front for a while"), disturbed("screen on, yabrp not shown", false, 1.0, 0.4, 0.0, 0))
        assertEquals(listOf("screen off for a while"), disturbed("screen on, yabrp shown, black", false, 0.5, 1.0, 0.0, 0))
    }

    @Test
    fun `the cover counts whole minutes down to 1 and then 0`() {
        assertEquals(10L, minutesLeft(600_000))
        assertEquals(7L, minutesLeft(361_000))
        assertEquals(1L, minutesLeft(1))
        assertEquals(0L, minutesLeft(0))
    }

    @Test
    fun `the comparison adds up the minutes of each setting and says how far the two of as now lie apart`() {
        fun row(minutes: Double, mah: Double, bytes: Double) = doubleArrayOf(minutes, mah, 0.0, 0.0, bytes, 10.0, 600.0)
        val text = compareSummary(listOf("as now" to row(1.0, 5.0, 100_000.0), "less data" to row(1.0, 4.0, 30_000.0), "as now again" to row(1.0, 5.5, 110_000.0), "as now" to row(1.0, 5.0, 100_000.0), "as now again" to row(1.0, 5.5, 90_000.0)))
        val lines = text.lines()
        assertEquals("as now,2,2.00,10.00,0.00,0.00,200000.00,20.00,1200.00", lines[2])
        assertEquals("less data,1,1.00,4.00,0.00,0.00,30000.00,10.00,600.00", lines[3])
        assertEquals("noise: as now again against as now, per column,charge_used_mAh +9%,android_cpu_mAh 0,android_mobile_mAh 0,bytes +0%,app_cpu_s +0%,map_frames +0%", lines[5])
    }
}
