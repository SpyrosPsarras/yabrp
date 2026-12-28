package yabrp.server

import yabrp.server.chargers.ChargerStore
import java.time.Instant
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.atomic.DoubleAdder

/** Numbers for Prometheus since the start. None has a place, an address or a code. */
class Metrics {
    private val sums = ConcurrentSkipListMap<String, DoubleAdder>()

    /** [labels] are names and values in turn. */
    fun add(name: String, vararg labels: String, amount: Double = 1.0) {
        val text = labels.toList().chunked(2).joinToString(",") { (label, value) -> "$label=\"$value\"" }
        sums.computeIfAbsent(if (text.isEmpty()) name else "$name{$text}") { DoubleAdder() }.add(amount)
    }

    suspend fun text(chargers: ChargerStore) = buildString {
        fun number(value: Double) = if (value % 1 == 0.0) value.toLong().toString() else value.toString()
        for ((name, sum) in sums) appendLine("$name ${number(sum.sum())}")
        appendLine("yabrp_chargers ${chargers.summary().first}")
        val now = Instant.now().epochSecond
        for ((country, time) in chargers.ages()) appendLine("yabrp_charger_data_age_seconds{country=\"$country\"} ${now - time.epochSecond}")
        for ((country, time) in chargers.countries()) appendLine("yabrp_charger_check_age_seconds{country=\"$country\"} ${now - time.epochSecond}")
    }
}
