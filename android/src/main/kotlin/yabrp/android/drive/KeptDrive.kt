package yabrp.android.drive

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import yabrp.android.json
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.Position
import yabrp.shared.api.StopVisit
import yabrp.shared.live.PassedChargers
import yabrp.shared.plan.Correction
import java.io.File
import java.util.logging.Logger

/** Younger than this, a drive that Android ended goes on by itself when yabrp starts again. An older one is a question. */
const val GOES_ON_MS = 2 * 3_600_000L

/** The running drive is written when it changes, at most this often. */
const val KEEP_EVERY_MS = 10_000L

/** What a running drive needs to go on after Android ended the app. The plan is in a file of its own, written only when it changes. */
@Serializable
data class KeptDrive(
    val planId: String,
    val atMs: Long,
    val passed: Int = 0,
    /** Only what was known. A stop that is missing becomes unsure, never charged. */
    val visits: Map<Int, StopVisit> = emptyMap(),
    val correction: Correction? = null,
    /** The last battery value, of the car or typed, with its time and place. */
    @SerialName("typed") val battery: LiveSample? = null,
    /** The stops that Google Maps leads to. */
    val handed: List<Position>? = null,
    val record: DriveRecord? = null,
    /** The chargers that the car has driven past. */
    val passedChargers: Map<String, PassedChargers.Step> = emptyMap(),
    /** Those of them that the driver skipped with a tap. */
    val skippedChargers: Set<String> = emptySet(),
)

/** The running drive in two files beside the outbox, each written as [replaceWith] does. */
class DriveKeeper(dir: File) {
    private val planFile = File(dir, "drive-plan")
    private val file = File(dir, "drive")
    private var written: PlanResponse? = null

    fun save(plan: PlanResponse, drive: KeptDrive) = try {
        if (plan !== written) planFile.replaceWith(json.encodeToString(plan))
        written = plan
        file.replaceWith(json.encodeToString(drive))
    } catch (e: Exception) {
        // The next change tries again.
        Logger.getLogger("yabrp").warning("The drive is not kept: ${e.javaClass.simpleName}")
    }

    fun load(): Pair<PlanResponse, KeptDrive>? = runCatching {
        val drive = json.decodeFromString<KeptDrive>(file.readText())
        json.decodeFromString<PlanResponse>(planFile.readText()).takeIf { it.id == drive.planId }?.let { it to drive }
    }.getOrNull()

    fun forget() {
        file.delete()
        planFile.delete()
        written = null
    }
}
