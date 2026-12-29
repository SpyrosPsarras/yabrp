package yabrp.android

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** MapLibre needs its native library, which the tests do not have. So this guards the settings that keep the map data small in its source. */
class MapDataTest {
    private val source = File("src/main/kotlin/yabrp/android/LibreMap.kt").readText()

    @Test
    fun `no tiles of other zooms than the picture needs`() {
        assertTrue("no prefetch of the tiles 4 zooms out", "prefetchZoomDelta = 0" in source)
        assertTrue("a fit over several zooms jumps", Regex("""abs\(\(goal\.getCameraPosition\(map\)\?\.zoom \?: 0\.0\) - map\.cameraPosition\.zoom\) <= 1""") in source)
    }

    @Test
    fun `no log line for each tile`() = assertTrue("HttpRequestUtil.setLogEnabled(false)" in source)

    @Test
    fun `the cache is larger than MapLibre's own 50 MB`() {
        val bytes = Regex("""CACHE_BYTES = ([\d_]+)L""").find(source)!!.groupValues[1].replace("_", "").toLong()
        assertTrue("$bytes", bytes >= 200_000_000)
    }
}
