package yabrp.android

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import yabrp.android.drive.DriveRecord
import yabrp.android.drive.batteryChange
import yabrp.android.drive.consumed
import yabrp.android.drive.csv
import yabrp.shared.plan.BatteryPoint
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private fun day(ms: Long) = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.ENGLISH).format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

private fun short(name: String) = name.substringBefore(',')

/** The drives of this phone, with their sum. */
@Composable
fun ColumnScope.Drives(state: AppState, open: (Int) -> Unit) {
    val all = state.drives
    if (all.isEmpty()) return Note("Each drive that you start in yabrp is here afterwards, with its battery and consumption. A demo is not.")
    val c = LocalColours.current
    val metres = all.sumOf { it.metres }
    CardBox {
        Text(kilometres(metres), color = c.text, style = Type.title)
        val used = all.sumOf { it.usedKwh }
        Text(
            "${if (all.size == 1) "1 drive" else "${all.size} drives"}, ${(if (used < 10) "%.1f" else "%.0f").format(Locale.ROOT, used)} kWh, on average ${"%.1f".format(Locale.ROOT, used / (metres / 100_000))} kWh/100 km",
            color = c.muted, style = Type.text,
        )
    }
    all.withIndex().groupBy { day(it.value.startMs) }.forEach { (day, drives) ->
        Heading(day)
        ListBox(drives.map { (i, record) ->
            { Item(R.drawable.ic_car, "${short(record.from)} to ${short(record.to)}", value = clock(record.startMs, record.startMs), second = listOfNotNull(kilometres(record.metres), batteryChange(record), consumed(record)).joinToString(" · ")) { open(i) } }
        })
    }
}

@Composable
fun ColumnScope.OneDrive(record: DriveRecord, forget: () -> Unit) {
    val c = LocalColours.current
    val context = LocalContext.current
    Text("${short(record.from)} to ${short(record.to)}", color = c.text, style = Type.large)
    Note("${day(record.startMs)}, ${clock(record.startMs, record.startMs)} to ${clock(record.endMs, record.startMs)}")
    listOf(
        "Distance" to kilometres(record.metres), "Time, with stops" to duration(record.minutes), "Battery" to batteryChange(record), "Used" to "%.1f kWh".format(Locale.ROOT, record.usedKwh),
        "Consumption" to (consumed(record) ?: "Too short"), "Charge stops" to "${record.charges.size}",
    ).chunked(2).forEach { pair ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { pair.forEach { (name, value) -> CardBox(Modifier.weight(1f)) { Text(name, color = c.muted, style = Type.small); Text(value, color = c.text, style = Type.strong) } } }
    }
    if (!record.live) Note("The car told no battery value on this drive. The numbers are what yabrp worked out, or what you typed.")
    val planned = record.points.mapNotNull { point -> point.expected?.let { BatteryPoint(point.metres, it) } }
    Heading(if (planned.isEmpty()) "Battery along the way" else "Battery against the plan")
    BatteryLine(record.points.map { BatteryPoint(it.metres, it.percent) }, null, planned)
    againstPlan(record)?.let { Note("$it. The full line is your car, the dashed one what the plan expected. After a replan the new plan starts at the real battery.") }
    if (record.charges.isNotEmpty()) {
        Heading("Charged")
        ListBox(record.charges.map { charge -> { Item(R.drawable.ic_zap, short(charge.name), value = clock(charge.startMs, record.startMs), second = "${percent(charge.fromPercent)} to ${percent(charge.toPercent)} · ${duration((charge.endMs - charge.startMs) / 60_000.0)}", end = null) { } } })
    }
    WideButton("Share as a table", icon = R.drawable.ic_share_2) { shareTable(context, record) }
    WideButton("Forget this drive", icon = R.drawable.ic_trash_2, tap = forget)
}

/** The battery at the end against the plan, or null for a drive from before yabrp kept the plan. */
fun againstPlan(record: DriveRecord): String? {
    val points = (record.points.lastOrNull { it.expected != null } ?: return null).let { it.percent - it.expected!! }.roundToInt()
    return when {
        points == 0 -> "At the end as planned"
        points > 0 -> "At the end ${if (points == 1) "1 point" else "$points points"} above the plan"
        else -> "At the end ${if (points == -1) "1 point" else "${-points} points"} below the plan"
    }
}

private fun shareTable(context: Context, record: DriveRecord) =
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/csv").putExtra(Intent.EXTRA_TEXT, csv(record)), "Share the drive"))
