package yabrp.server.api

import yabrp.shared.api.ErrorCode
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ErrorCodesTest {
    /** The app has words only for the codes of [ErrorCode], so the server may send no other. */
    @Test
    fun `the server sends only the codes of the shared module`() {
        val near = Regex("""\b(?:SourceException|ApiError|orFail|const val SOURCE_UNAVAILABLE =)[\s\S]{0,120}?"([A-Z][A-Z_]+)"""")
        val sources = File("src/main/kotlin").walk().filter { it.extension == "kt" }.toList()
        assertTrue(sources.size > 50, "run from the folder server")
        val sent = sources.flatMap { file -> near.findAll(file.readText()).map { it.groupValues[1] }.toList() }.toSet()
        assertEquals(emptySet(), sent - ErrorCode.entries.map { it.name }.toSet())
        // The search finds them, so it would find a new one.
        assertTrue(setOf("GOOGLE_KEY_REJECTED", "WEATHER_UNAVAILABLE", "NO_LINK", "SOURCE_UNAVAILABLE").all { it in sent }, "found only $sent")
    }
}
