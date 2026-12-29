package yabrp.android.drive

import yabrp.android.ServerException
import yabrp.android.YabrpClient
import yabrp.shared.api.LiveReply
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.StopVisit

// shortcut: samples wait in memory, up to about 14 hours of driving, and are gone when Android ends the app. Use a file if the server ever needs them all.
private const val MAX_WAITING = 20_000

/** Samples on their way to the server. They wait while there is no signal. */
class Outbox {
    private class Waiting(val planId: String?, val sample: LiveSample)

    private val waiting = ArrayDeque<Waiting>()
    private val forgotten = mutableSetOf<String>()
    private var sending = false

    /** Goes up when the user takes the location back. */
    private var taken = 0

    fun add(planId: String?, sample: LiveSample) {
        waiting += Waiting(planId, sample)
        if (waiting.size > MAX_WAITING) waiting.removeFirst()
    }

    /** The user takes the location back. Battery values may stay, without the place. */
    fun forgetPositions() {
        taken++
        val kept = waiting.mapNotNull(::placeless)
        waiting.clear()
        waiting += kept
    }

    private fun placeless(one: Waiting) = one.sample.let { if (it.lat == null && it.lon == null) one else if (it.soc == null) null else Waiting(one.planId, it.copy(lat = null, lon = null, heading = null, elevation = null, speed = null)) }

    /** The last answer for a trip, or null. [visits] is what the phone knows about the charge stops of the plan [of]. */
    suspend fun send(client: YabrpClient, profileVersion: Int, visits: Map<Int, StopVisit> = emptyMap(), of: String? = null): LiveReply? {
        if (sending) return null
        sending = true
        var reply: LiveReply? = null
        try {
            while (waiting.isNotEmpty()) {
                val planId = waiting.first().planId
                val batch = waiting.takeWhile { it.planId == planId }.take(LiveRequest.MAX_SAMPLES)
                repeat(batch.size) { waiting.removeFirst() }
                val samples = batch.map { it.sample }
                val before = taken
                try {
                    if (planId == null || planId in forgotten) client.telemetry(samples)
                    else reply = client.live(planId, LiveRequest(samples, profileVersion, if (planId == of) visits else emptyMap()))
                } catch (e: ServerException) {
                    if (planId != null && e.code in FORGOTTEN) forgotten += planId
                    // The server will never take these.
                    if (e.code == "BAD_REQUEST") continue
                    waiting.addAll(0, if (taken == before) batch else batch.mapNotNull(::placeless))
                    if (e.code !in FORGOTTEN || planId == null) return reply
                }
            }
            return reply
        } finally {
            sending = false
        }
    }
}
