package yabrp.android.drive

import kotlinx.coroutines.sync.Mutex
import yabrp.android.ServerException
import yabrp.android.TOO_LARGE
import yabrp.android.YabrpClient
import yabrp.android.json
import yabrp.shared.api.LiveReply
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.StopVisit
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.logging.Logger

// About 14 hours of driving.
private const val MAX_WAITING = 20_000

/**
 * Samples on their way to the server. They wait while there is no signal, and for a server that says when it wants them, until then.
 * With a [file] they also wait through a restart of the app.
 */
class Outbox(private val file: File? = null) {
    private class Waiting(val planId: String?, val sample: LiveSample)

    private val waiting = ArrayDeque<Waiting>()
    private val forgotten = mutableSetOf<String>()
    private val sending = Mutex()

    /** The call on its way. The server has not confirmed these, so they stay in the file. */
    private var flying = emptyList<Waiting>()

    /** False when a write failed, so the file lacks something. The next change writes all of it. */
    private var saved = true

    /** A server with [LiveReply.nextS] wants the samples of [duePlan] at [dueAt], in larger calls and in gzip. Null for an old server. */
    private var dueAt: Double? = null
    private var duePlan: String? = null

    init {
        runCatching { file?.takeIf { it.exists() }?.readLines() }.getOrNull().orEmpty().takeLast(MAX_WAITING).forEach { line ->
            runCatching { Waiting(line.substringBefore('\t').ifEmpty { null }, json.decodeFromString<LiveSample>(line.substringAfter('\t'))) }.getOrNull()?.let(waiting::add)
        }
    }

    fun add(planId: String?, sample: LiveSample) {
        val new = Waiting(planId, sample)
        waiting += new
        if (waiting.size > MAX_WAITING) waiting.removeFirst()
        if (saved) saved = runCatching { file?.appendText(line(new)) }.isSuccess else save()
    }

    /** The user takes the location back. Battery values may stay, without the place, also in the file. */
    fun forgetPositions() {
        flying = flying.mapNotNull(::placeless)
        val kept = waiting.mapNotNull(::placeless)
        waiting.clear()
        waiting += kept
        save()
        // Better no file than one with the positions.
        if (!saved) file?.delete()
    }

    private fun save() {
        val file = file ?: return
        saved = try {
            file.replaceWith((flying + waiting).joinToString("") { line(it) })
            true
        } catch (e: Exception) {
            // java.util.logging reaches the log of Android, and works in the tests without Android.
            Logger.getLogger("yabrp").warning("The samples that wait are not saved, the old file stays: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun placeless(one: Waiting) = one.sample.let { if (it.lat == null && it.lon == null) one else if (it.soc == null) null else Waiting(one.planId, it.copy(lat = null, lon = null, heading = null, elevation = null, speed = null)) }

    private fun line(it: Waiting) = "${it.planId.orEmpty()}\t${json.encodeToString(it.sample)}\n"

    /**
     * The last answer for a trip, or null. [force] sends also what could wait, for example before a replan or at the end of a trip.
     * [visits] is what the phone knows about the charge stops of a plan. It is asked for each call: a sample that comes during one goes with
     * the next, and with older knowledge the server would open a charge stop again that this sample has closed. One send at a time: a forced
     * one waits for the one on its way and then sends the rest, another one does nothing.
     */
    suspend fun send(client: YabrpClient, profileVersion: Int, now: Double, force: Boolean = false, visits: (planId: String) -> Map<Int, StopVisit> = { emptyMap() }): LiveReply? {
        if (force) sending.lock() else if (!sending.tryLock()) return null
        var reply: LiveReply? = null
        // Halves after each call that was too large.
        var most = LiveRequest.MAX_SAMPLES
        try {
            val first = waiting.firstOrNull()?.planId
            if (!force && first != null && first == duePlan && now < (dueAt ?: 0.0)) return null
            while (waiting.isNotEmpty()) {
                val planId = waiting.first().planId
                val telemetry = planId == null || planId in forgotten
                // Telemetry has no gzip, and the server takes 100 KB.
                val batch = waiting.takeWhile { it.planId == planId }.take(minOf(most, if (dueAt == null || telemetry) LiveRequest.OLD_MAX_SAMPLES else LiveRequest.MAX_SAMPLES))
                repeat(batch.size) { waiting.removeFirst() }
                flying = batch
                val samples = batch.map { it.sample.short() }
                val packed = dueAt != null && !telemetry
                try {
                    if (planId == null || telemetry) client.telemetry(samples)
                    else client.live(planId, LiveRequest(samples, profileVersion, visits(planId), status = false), gzip = packed).let { answer ->
                        reply = answer
                        dueAt = answer.nextS?.let { now + it }
                        duePlan = planId
                    }
                    flying = emptyList()
                } catch (e: ServerException) {
                    if (planId != null && e.code in FORGOTTEN) forgotten += planId
                    // An older server took the place of the one that knew gzip: once more, as it wants them.
                    if (e.code == "BAD_REQUEST" && packed) dueAt = null
                    // The server will never take these.
                    else if (e.code == "BAD_REQUEST") flying = emptyList()
                    else if (e.code == TOO_LARGE && batch.size > 1) most = batch.size / 2
                    // A forgotten trip goes on as telemetry. Anything else tries again later.
                    else if (e.code !in FORGOTTEN || telemetry) return reply
                } finally {
                    // Not confirmed, also when the call was cancelled: back in front, without the positions that the user took back meanwhile.
                    waiting.addAll(0, flying)
                    if (flying.isEmpty()) save()
                    flying = emptyList()
                }
            }
            return reply
        } finally {
            sending.unlock()
        }
    }
}

/** Beside the file first, then in its place in one step, so that a full disk or the end of the app never leaves half a file. */
internal fun File.replaceWith(text: String) {
    val next = File("$path.new")
    try {
        FileOutputStream(next).use { out ->
            out.write(text.toByteArray())
            out.fd.sync()
        }
        // rename(2), which replaces the old file in one step.
        if (!next.renameTo(this)) throw IOException("no rename")
    } catch (e: Exception) {
        next.delete()
        throw e
    }
}

/**
 * The same sample in fewer digits. The speed is a float of Android, and the power a product of quarters (EGolf.kt) that 7 decimals
 * hold exactly. 7 decimals of a degree are 1 cm, far below what GPS knows. The trip on the phone has the numbers as they came.
 */
private fun LiveSample.short() = copy(speed = speed?.toFloat()?.toString()?.toDouble(), power = power?.digits7(), lat = lat?.digits7(), lon = lon?.digits7())

private fun Double.digits7() = Math.round(this * 1e7) / 1e7
