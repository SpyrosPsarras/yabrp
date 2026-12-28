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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
    if (all.isEmpty()) return InfoHeading("No drives yet", "Each drive that you start in yabrp is here afterwards, with its battery against the plan. A demo is not.")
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
    val against = againstPlan(record)
    listOfNotNull(
        Triple("Distance", kilometres(record.metres), null), Triple("Time", duration(record.minutes), "Time with stops, ${duration(record.minutes)}"),
        Triple("Battery", "${percent(record.startPercent)} → ${percent(record.endPercent)}", "Battery ${batteryChange(record)}"),
        Triple("Used", "%.1f kWh".format(Locale.ROOT, record.usedKwh), null), Triple("Consumption", consumed(record) ?: "Too short", null), Triple("Charge stops", "${record.charges.size}", null),
        against?.let { Triple("Against the plan", signed(it), againstText(it)) },
    // With large text a number gets a whole line, so that no word breaks.
    ).chunked(if (LocalDensity.current.fontScale > 1.3f) 1 else 2).forEach { pair ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            pair.forEach { (name, value, said) ->
                CardBox(Modifier.weight(1f).semantics(mergeDescendants = true) { said?.let { contentDescription = it } }) { Text(name, color = c.muted, style = Type.small); Text(value, color = c.text, style = Type.strong) }
            }
        }
    }
    val planned = record.points.mapNotNull { point -> point.expected?.let { BatteryPoint(point.metres, it) } }
    val estimate = if (record.live) "" else " The car told no battery value on this drive, so its line is what yabrp worked out, or what you typed."
    InfoHeading("Battery", if (planned.isEmpty()) "Along the way.$estimate" else "The full line is your car, the dashed one what the plan expected. After a replan the new plan starts at the real battery.$estimate")
    BatteryLine(record.points.map { BatteryPoint(it.metres, it.percent) }, null, planned)
    if (planned.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) { Text("— Car", color = c.charge, style = Type.small); Text("- - Plan", color = c.text, style = Type.small) }
    if (record.charges.isNotEmpty()) {
        Heading("Charged")
        ListBox(record.charges.map { charge -> { Item(R.drawable.ic_zap, short(charge.name), value = clock(charge.startMs, record.startMs), second = "${percent(charge.fromPercent)} to ${percent(charge.toPercent)} · ${duration((charge.endMs - charge.startMs) / 60_000.0)}", end = null) { } } })
    }
    WideButton("Share as a table", icon = R.drawable.ic_share_2) { shareTable(context, record) }
    WideButton("Forget this drive", icon = R.drawable.ic_trash_2, tap = forget)
}

/** Battery points at the end against the plan, or null for a drive from before yabrp kept the plan. */
fun againstPlan(record: DriveRecord): Int? = record.points.lastOrNull { it.expected != null }?.let { it.percent - it.expected!! }?.roundToInt()

fun signed(points: Int) = when { points > 0 -> "+$points%"; points < 0 -> "−${-points}%"; else -> "±0%" }

/** For a screen reader. */
fun againstText(points: Int) = when {
    points == 0 -> "At the end as planned"
    points > 0 -> "At the end ${if (points == 1) "1 point" else "$points points"} above the plan"
    else -> "At the end ${if (points == -1) "1 point" else "${-points} points"} below the plan"
}

private fun shareTable(context: Context, record: DriveRecord) =
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/csv").putExtra(Intent.EXTRA_TEXT, csv(record)), "Share the drive"))
