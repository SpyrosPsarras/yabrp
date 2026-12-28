package yabrp.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import yabrp.shared.plan.BatteryPoint

/** Battery percent over the distance, with the lowest arrival as a dashed line. */
@Composable
fun BatteryChart(state: AppState) {
    // An alternative has no battery line, so this one is straight between its stops.
    val line = state.plan?.plan?.battery?.takeIf { it.isNotEmpty() && state.shown == 0 } ?: buildList {
        var passed = 0.0
        state.shownStops.forEach { stop ->
            // On board the line is flat.
            stop.ferries.forEach { add(BatteryPoint(passed + it.afterM, it.batteryPercent)); add(BatteryPoint(passed + it.afterM + it.distanceM, it.batteryPercent)) }
            passed += stop.distanceM
            listOfNotNull(stop.arrivalPercent, stop.departurePercent).forEach { add(BatteryPoint(passed, it.coerceAtLeast(0.0))) }
        }
    }
    BatteryLine(line, (state.planned?.preferences ?: state.preferences).minArrivalChargerPercent)
}

/** [floor] is a dashed line. Null draws none. [planned] is a thin dashed line of what a plan expected. */
@Composable
fun BatteryLine(line: List<BatteryPoint>, floor: Double?, planned: List<BatteryPoint> = emptyList()) {
    val c = LocalColours.current
    val text = rememberTextMeasurer()
    if (line.size < 2) return
    val label = "Battery from ${percent(line.first().percent)} to ${percent(line.last().percent)}, lowest ${percent(line.minOf { it.percent })}"
    Canvas(Modifier.fillMaxWidth().height(170.dp).semantics { contentDescription = label }) {
        // Room for "100%", also with large text.
        val left = maxOf(38.dp.toPx(), text.measure("100%", Type.tiny).size.width + 8.dp.toPx())
        val bottom = size.height - 22.dp.toPx()
        val top = 8.dp.toPx()
        val right = size.width - 4.dp.toPx()
        val end = line.last().distanceM.coerceAtLeast(1.0)
        fun x(metres: Double) = left + (metres / end * (right - left)).toFloat()
        fun y(percent: Double) = bottom - (percent / 100 * (bottom - top)).toFloat()
        val style = Type.tiny.copy(color = c.muted)
        for (p in 0..100 step 25) {
            drawLine(c.line, Offset(left, y(p.toDouble())), Offset(right, y(p.toDouble())), 1.dp.toPx())
            val word = text.measure("$p%", style)
            drawText(word, topLeft = Offset(left - word.size.width - 6.dp.toPx(), y(p.toDouble()) - word.size.height / 2))
        }
        // With large text there is room for fewer numbers.
        for (i in 0..4 step if (fontScale > 1.2f) 2 else 1) {
            val word = text.measure(kilometres(end * i / 4).let { if (i == 0) "0 km" else it }, style)
            drawText(word, topLeft = Offset((x(end * i / 4) - word.size.width / 2).coerceIn(left, right - word.size.width), size.height - word.size.height))
        }
        if (floor != null) drawLine(c.bad, Offset(left, y(floor)), Offset(right, y(floor)), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())))
        val curve = Path().apply { line.forEachIndexed { i, p -> if (i == 0) moveTo(x(p.distanceM), y(p.percent)) else lineTo(x(p.distanceM), y(p.percent)) } }
        val under = Path().apply { addPath(curve); lineTo(right, bottom); lineTo(left, bottom); close() }
        drawPath(under, c.charge, alpha = 0.16f)
        drawPath(curve, c.charge, style = Stroke(2.5.dp.toPx(), join = StrokeJoin.Round))
        if (planned.size >= 2) {
            val plan = Path().apply { planned.forEachIndexed { i, p -> if (i == 0) moveTo(x(p.distanceM), y(p.percent)) else lineTo(x(p.distanceM), y(p.percent)) } }
            drawPath(plan, c.text, alpha = 0.7f, style = Stroke(1.5.dp.toPx(), join = StrokeJoin.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))))
        }
    }
}
