package yabrp.server.chargers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import yabrp.server.files.SharedFiles
import yabrp.server.planner.Charger
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.moveTo
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/** The chargers of a data server. The last file stays in [cacheDir], so an unchanged country is not loaded again. */
class SharedImporter(private val shared: SharedFiles, private val cacheDir: Path) : ChargerImporter {
    override var asOf: Instant? = null
        private set

    override suspend fun chargers(country: String): List<Charger> = withContext(Dispatchers.IO) {
        val cache = cacheDir.resolve("shared-$country.json.gz")
        val known = if (cache.exists()) cache.readBytes() else null
        val made = shared.file(CHARGER_FILES, country, known)
        if (made.bytes !== known) {
            cacheDir.createDirectories()
            // Moved into place, so that a stopped import leaves no half file.
            cacheDir.resolve("shared-$country.tmp").apply { writeBytes(made.bytes) }.moveTo(cache, overwrite = true)
        }
        asOf = made.asOf
        readCountryFile(made.bytes, country).toChargers()
    }
}
