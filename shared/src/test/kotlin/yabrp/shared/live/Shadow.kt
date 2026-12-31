package yabrp.shared.live

import yabrp.shared.api.LiveSample
import yabrp.shared.api.LiveStatus
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.StopVisit
import yabrp.shared.plan.Correction
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Plan
import yabrp.shared.live.old091.TripTracker as OldTracker

/** What the comparisons of one test have seen. */
internal class Seen {
    var samples = 0
    /** Not equal to 0.9.1 because of the repair for a queue behind a charger, and in how many drives. */
    var queue = 0
    var queueDrives = 0
    /** Samples with a low warning of 0.9.1, and the ones where the new tracker has none. It may never have less. */
    var warned = 0
    var missing = 0
    operator fun plusAssign(other: Seen) {
        samples += other.samples; queue += other.queue; queueDrives += other.queueDrives; warned += other.warned; missing += other.missing
    }
    override fun toString() = "$samples samples, equal to 0.9.1 but for $queue in $queueDrives drives (a queue behind a charger), $warned with a low warning of 0.9.1, of them missing or later $missing"
}

/**
 * The tracker of 0.9.1 with the same samples as [new]. All that a driver sees must be equal at each sample. [named] is 0.9.1 with the one
 * change that is allowed to act, so any other difference fails.
 */
internal class Shadow(plan: Plan, private val new: TripTracker, start: Correction = plan.correction, known: Map<Int, StopVisit>? = emptyMap(), private val seen: Seen) {
    private val old = OldTracker(plan, start, known)
    private val named = OldTracker(plan, start, known).also { it.queue = true }
    private var acted = false

    fun answer(charged: Boolean) { old.answer(charged); named.answer(charged) }
    fun take(known: Map<Int, StopVisit>) { old.take(known); named.take(known) }
    fun goOn() { old.goOn(); named.goOn() }
    fun use(profile: EnergyProfile) { old.use(profile); named.use(profile) }

    /** Null when all is well, else what is not. Call it after the new tracker has the [sample]. */
    fun add(sample: LiveSample): String? {
        old.add(sample)
        named.add(sample)
        return compare()
    }

    // The question about a passed charger can end earlier, which is no number and no warning.
    private fun LiveStatus.seen() = copy(passedChargeStop = null)
    private fun OldTracker.numbers(status: LiveStatus) = listOf(status.seen(), percentAt(distanceM), distanceM, isOffRoute, unseenCharge, instead, lineEndM, correction)
    private fun TripTracker.numbers(status: LiveStatus) = listOf(status.seen(), percentAt(distanceM), distanceM, isOffRoute, unseenCharge, instead, lineEndM, correction)
    private fun LiveStatus.low() = notices.filter { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }.map { it.stopIndex }

    fun compare(): String? {
        val (status, before) = new.status() to old.status()
        seen.samples++
        if (before.low().isNotEmpty()) {
            seen.warned++
            val now = status.low()
            if (!now.containsAll(before.low())) {
                seen.missing++
                return "SAME: 0.9.1 warns about ${before.low()}, and the new tracker about $now"
            }
        }
        val now = new.numbers(status)
        val other = named.numbers(named.status())
        if (now != other) return "SAME: not equal to 0.9.1: " + now.zip(other).filter { (a, b) -> a != b }.joinToString { (a, b) -> "$a instead of $b" }
        if (now != old.numbers(before)) {
            seen.queue++
            if (!acted) seen.queueDrives++
            acted = true
        }
        return null
    }
}
