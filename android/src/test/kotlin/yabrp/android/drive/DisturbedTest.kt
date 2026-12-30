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
}
