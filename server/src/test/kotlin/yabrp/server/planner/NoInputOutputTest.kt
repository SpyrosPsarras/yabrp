package yabrp.server.planner

import yabrp.server.weather.OpenMeteoWeather
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The planner gets roads, heights, weather and chargers through the sources of Sources.kt and never reaches a network or a disk itself (issue I3). */
class NoInputOutputTest {
    /** Classes that a compiled class names, as they stand in its constant pool. A table bundled with the code is read as a stream, which is fine. */
    private val forbidden = listOf(
        "java/net/", "java/io/File", "java/io/RandomAccessFile", "java/nio/file/", "java/nio/channels/", "java/sql/",
        "kotlin/io/FilesKt", "kotlin/io/path/", "java/lang/ProcessBuilder", "io/ktor/", "okhttp3/",
    )

    private fun classes(of: Class<*>): List<Path> {
        val root = Path.of(of.protectionDomain.codeSource.location.toURI())
        val folder = root.resolve(of.packageName.replace('.', '/'))
        return Files.list(folder).use { files -> files.filter { it.extension == "class" }.toList() }
    }

    private fun uses(files: List<Path>) = files.flatMap { file ->
        val text = String(file.readBytes(), Charsets.ISO_8859_1)
        forbidden.filter { it in text }.map { "${file.fileName} uses $it" }
    }

    @Test
    fun `the planner core uses no network and no disk`() {
        val planner = classes(Planner::class.java)
        assertTrue(planner.size > 20, "only ${planner.size} classes found")
        assertEquals(emptyList(), uses(planner))
    }

    @Test
    fun `the check finds a class that goes to the network`() {
        assertTrue(uses(classes(OpenMeteoWeather::class.java)).any { "io/ktor/" in it })
    }
}
