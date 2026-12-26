package yabrp.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStop

val ROUTE_COLOR = Color.rgb(26, 115, 232)
private val CHARGER_COLOR = Color.rgb(0, 105, 92)
private val STOP_COLOR = Color.rgb(74, 85, 104)
private val FAILED_COLOR = Color.rgb(186, 26, 26)

fun markerColor(stop: PlanStop) = if (!stop.validStep) FAILED_COLOR else if (stop.charger != null) CHARGER_COLOR else STOP_COLOR

/** A round marker with a number or letter, centred on [x], [y]. */
fun drawMarker(canvas: Canvas, x: Float, y: Float, radius: Float, text: String, color: Int) {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    paint.color = Color.WHITE
    canvas.drawCircle(x, y, radius, paint)
    paint.color = color
    canvas.drawCircle(x, y, radius * 0.86f, paint)
    paint.color = Color.WHITE
    paint.textSize = radius * 1.15f
    paint.isFakeBoldText = true
    paint.textAlign = Paint.Align.CENTER
    canvas.drawText(text, x, y - (paint.ascent() + paint.descent()) / 2, paint)
}

fun markerBitmap(density: Float, text: String, color: Int): Bitmap {
    val size = (32 * density).toInt()
    return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { drawMarker(Canvas(it), size / 2f, size / 2f, size / 2f, text, color) }
}

/** Stands in for the map while there is no Google key: the route line and the stops, without roads. */
class RouteSketch(context: Context) : View(context) {
    private var stops: List<PlanStop> = emptyList()
    private var line: List<Pair<Double, Double>> = emptyList()
    var dark = false
        set(value) { field = value; invalidate() }

    /** The part of the view that nothing covers. Null is all of it. */
    var free: RectF? = null
        set(value) { field = value; invalidate() }

    /** Where the car is, during a drive. */
    var car: Pair<Double, Double>? = null
        set(value) { if (value != field) { field = value; invalidate() } }

    fun show(plan: Plan?) {
        stops = plan?.stops.orEmpty()
        line = decodePolyline(plan?.polyline.orEmpty()).ifEmpty { stops.map { it.lat to it.lon } }
        contentDescription = plan?.let { "Sketch of the route ${title(it)}" }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        // Compose does not clip a view, and drawColor fills everything.
        canvas.clipRect(0, 0, width, height)
        canvas.drawColor(if (dark) Color.rgb(32, 36, 40) else Color.rgb(232, 238, 236))
        if (stops.isEmpty()) return
        val density = resources.displayMetrics.density
        val radius = 12 * density
        val area = RectF(free ?: RectF(0f, 0f, width.toFloat(), height.toFloat())).apply { inset(radius * 1.6f, radius * 1.6f) }
        if (area.width() <= 0 || area.height() <= 0) return
        val all = project(line + stops.map { it.lat to it.lon } + listOfNotNull(car), area.width(), area.height())
        val path = Path()
        thin(all.take(line.size), 2 * density).forEachIndexed { i, (x, y) -> if (i == 0) path.moveTo(area.left + x, area.top + y) else path.lineTo(area.left + x, area.top + y) }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
        paint.color = if (dark) Color.BLACK else Color.WHITE
        paint.strokeWidth = 8 * density
        canvas.drawPath(path, paint)
        paint.color = if (dark) Color.rgb(138, 180, 248) else ROUTE_COLOR
        paint.strokeWidth = 5 * density
        canvas.drawPath(path, paint)
        val lines = stopLines(stops)
        // Start and end last, so a charger next to them does not hide them.
        all.drop(line.size).take(stops.size).withIndex().sortedBy { (i, _) -> i == 0 || i == stops.lastIndex }.forEach { (i, at) ->
            drawMarker(canvas, area.left + at.first, area.top + at.second, radius, lines[i].marker, markerColor(stops[i]))
        }
        if (car != null) all.last().let { (x, y) ->
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawCircle(area.left + x, area.top + y, 9 * density, paint)
            paint.color = Color.rgb(230, 81, 0)
            canvas.drawCircle(area.left + x, area.top + y, 6.5f * density, paint)
        }
    }
}
