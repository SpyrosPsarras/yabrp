package yabrp.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import androidx.annotation.DrawableRes
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.graphics.withClip
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import yabrp.shared.api.OtherRoad
import yabrp.shared.geo.nearest
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanAlternative
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.Turn
import kotlin.math.ceil
import kotlin.math.max

/** A label on the map: an icon, and the battery or the minutes at a charger. */
data class Pin(
    val lat: Double, val lon: Double, @DrawableRes val icon: Int, val text: String, val name: String,
    val charge: Boolean = false, val failed: Boolean = false, val chosen: Boolean = false,
    /** The number of the plan that this label chooses, when it is not a stop of this one. */
    val other: Int? = null,
    /** The charger to stop at now. */
    val big: Boolean = false,
    /** The car stands there, so the symbol is beside it. */
    val beside: Boolean = false,
    /** Its place in a list of chargers, whose card a tap chooses. Of two such pins close together the one with the higher [rank] wins, the other one is a dot. */
    val list: Int? = null,
    val rank: Int = 0,
    /** Only a dot: a charger of a list close to a stronger one. */
    val dot: Boolean = false,
)

/** What the picture of a pin shows, and so the name of its image: not where it is, its name or its place in a list. */
val Pin.look get() = copy(lat = 0.0, lon = 0.0, name = "", list = null, rank = 0)

/** A tenth of the size of the list, and never less than so many metres. */
private const val CLOSE_PART = 12
private const val CLOSE_LEAST_M = 300.0

/**
 * For a map that cannot hide a pin that covers another one: a charger of a list close to a stronger one is a dot. The chosen one is always
 * a pin. "Close" is a twelfth of the size of the list.
 */
fun Scene.flat(): List<Pin> {
    val listed = pins.filter { it.list != null }
    if (listed.size < 2) return pins
    val points = listed.map { LatLon(it.lat, it.lon) }
    val close = maxOf(points.maxOf { a -> points.maxOf { b -> distanceM(a, b) } } / CLOSE_PART, CLOSE_LEAST_M)
    val winners = mutableListOf<Pin>()
    for (pin in listed.sortedWith(compareByDescending<Pin> { it.chosen }.thenByDescending { it.rank })) {
        if (pin.chosen || winners.none { distanceM(LatLon(it.lat, it.lon), LatLon(pin.lat, pin.lon)) < close }) winners += pin
    }
    return pins.map { if (it.list != null && it !in winners) it.copy(dot = true) else it }
}

/** A ferry, from port to port. */
data class Crossing(val from: Pair<Double, Double>, val to: Pair<Double, Double>, val name: String, /** The way over the sea, as the road has it. */ val line: List<Pair<Double, Double>> = listOf(from, to)) {
    val middle get() = (from.first + to.first) / 2 to (from.second + to.second) / 2
    val pin get() = Pin(middle.first, middle.second, R.drawable.ic_ship, "", name)
}

/** What a map shows, the Google map and the sketch alike. */
data class Scene(
    val pins: List<Pin> = emptyList(), val road: List<Pair<Double, Double>> = emptyList(), val failed: List<List<Pair<Double, Double>>> = emptyList(), /** No road that anybody can drive: straight lines, or the road of another plan. Always dashed. */ val estimate: Boolean = false, val crossings: List<Crossing> = emptyList(),
    /** The part of the road that the battery does not reach yet, in grey. */
    val rest: List<Pair<Double, Double>> = emptyList(),
    /** The road between two stops each, when there is more than one. Neighbours have another colour. */
    val parts: List<List<Pair<Double, Double>>> = emptyList(),
    /** Where the road to the next stop ends, for a ring on the ground. */
    val end: Pair<Double, Double>? = null,
    /** From there to the charger, when it is beside the road. */
    val walk: List<Pair<Double, Double>> = emptyList(),
    /** The road through the next turn, for an arrow on it. */
    val turn: List<Pair<Double, Double>> = emptyList(),
    /** While driving the route is the brightest thing on the map. */
    val driving: Boolean = false,
    /** The charger is near. The map shows it together with the car. */
    val goal: Pair<Double, Double>? = null,
    /** The roads of other plans. */
    val others: List<List<Pair<Double, Double>>> = emptyList(),
    /** The number of the plan of each of [others]. A tap on number i of them counts as a tap on pin number i after the last pin. */
    val otherIds: List<Int> = emptyList(),
) {
    /** The plan that a tap on [i] chooses, a label or a road. */
    fun planAt(i: Int): Int? = pins.getOrNull(i).let { if (it != null) it.other else otherIds.getOrNull(i - pins.size) }
    val points get() = road + rest + pins.map { it.lat to it.lon }
}

/** With [others], the other plans have a pale label that chooses them. [numbers] puts the number of the stop in front, because the list in a car has the same ones. */
fun scene(plan: Plan?, other: PlanAlternative? = null, chosen: Int? = null, numbers: Boolean = false, others: Boolean = false, compares: Boolean = false): Scene {
    val stops = other?.stops ?: plan?.stops.orEmpty()
    if (plan == null || stops.isEmpty()) return Scene()
    // An alternative with only other chargers has no road of its own.
    // Where the ways are compared, a road that nobody has worked out must not look like one. Its stops are there, and the best way is pale below them.
    val guess = compares && other != null && other.polyline == null
    val road = decodePolyline(other?.polyline ?: plan.polyline).ifEmpty { stops.map { it.lat to it.lon } }
    val pins = stopLines(stops).zip(stops).mapIndexed { i, (line, stop) ->
        val text = if (stop.meal) duration(stop.stayMinutes ?: stop.waitMinutes) else if (stop.chargesNear && !numbers) "${percent((stop.arrivalPercent ?: 0.0).coerceAtLeast(0.0))} to ${percent(stop.departurePercent ?: 0.0)}" else if (stop.charger != null) duration(stop.chargeMinutes) else percent((stop.arrivalPercent ?: stop.departurePercent ?: 0.0).coerceAtLeast(0.0))
        Pin(stop.lat, stop.lon, if (stop.charger != null && !stop.meal) R.drawable.ic_zap else stopIcon(stops, i), if (numbers) "${line.marker}  $text" else if (compares && other?.estimated == true && stop.charger != null) "~$text" else text, line.name, stop.charger != null, !stop.validStep, i == chosen)
    }
    val drawn = road.zipWithNext { a, b -> distanceM(LatLon(a.first, a.second), LatLon(b.first, b.second)) }.sum() / stops.sumOf { it.distanceM }.coerceAtLeast(1.0)
    var passed = 0.0
    val crossings = stops.flatMap { stop ->
        val before = passed
        passed += stop.distanceM
        stop.ferries.map {
            val sea = if (other?.estimated == true) emptyList() else road.part((before + it.afterM) * drawn, (before + it.afterM + it.distanceM) * drawn)
            val ports = listOf(it.fromLat to it.fromLon, it.toLat to it.toLon)
            Crossing(ports[0], ports[1], it.name ?: "Ferry", sea.takeIf { line -> line.size > 1 } ?: ports)
        }
    }
    val labels = if (!others) emptyList() else otherPlans(plan, other, pins, guess)
    val pale = labels.filter { it.road != null }
    return Scene(pins + labels.mapNotNull { it.pin }, if (guess) emptyList() else road, if (other != null || plan.estimated) emptyList() else failedParts(road, stops), if (other != null) other.polyline == null else plan.estimated, crossings, others = pale.map { it.road!! }, otherIds = pale.map { it.id }, parts = if (stops.size < 3 || plan.estimated || other != null && other.polyline == null) emptyList() else legs(road, stops, if (other == null) plan.turns else emptyList()))
}

/**
 * How far along the [line] each stop is, in metres of the line. The plan says it with its [turns], one arrival for each stop. Without
 * them it is the place next to the stop around the metres of the plan: first close by, because the way out often passes the stop again.
 */
fun cuts(line: List<LatLon>, stops: List<PlanStop>, turns: List<Turn>): List<Double> {
    val at = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    if (line.size < 2) return stops.map { 0.0 }
    val arrivals = turns.filter { it.type == "arrive" }.map { it.lineM }
    if (arrivals.size == stops.size - 1) return (listOf(0.0) + arrivals.dropLast(1)).map { it.coerceIn(0.0, at.last()) } + at.last()
    val scale = at.last() / stops.sumOf { it.distanceM }.coerceAtLeast(1.0)
    var planned = 0.0
    var last = 0.0
    fun index(metres: Double) = at.binarySearch(metres).let { if (it >= 0) it else -it - 1 }.coerceIn(0, line.lastIndex)
    return stops.mapIndexed { i, stop ->
        planned += stop.distanceM * scale
        if (i == 0) return@mapIndexed 0.0
        if (i == stops.lastIndex) return@mapIndexed at.last()
        fun around(room: Double): Pair<Double, Double> {
            val from = (index(maxOf(last, planned - room)) - 1).coerceAtLeast(0)
            val spot = line.nearest(LatLon(stop.lat, stop.lon), from, index(planned + room).coerceAtLeast(from + 1).coerceAtMost(line.lastIndex))
            return at[spot.index] + spot.part * (at[minOf(spot.index + 1, line.lastIndex)] - at[spot.index]) to spot.distanceM
        }
        val (metres, _) = around(60 + planned * 0.001).takeIf { it.second < 60 } ?: around(1_000 + planned * 0.005)
        metres.coerceAtLeast(last).also { last = it }
    }
}

private fun legs(road: List<Pair<Double, Double>>, stops: List<PlanStop>, turns: List<Turn>) = cuts(road.map { it.latLon }, stops, turns).zipWithNext { a, b -> road.part(a, b) }

/** The pale label of another road, "+12 min", at a place that only it has. */
fun roadPin(road: OtherRoad, minutes: Double, i: Int) = Pin(road.via.lat, road.via.lon, R.drawable.ic_split, difference(road.minutes - minutes), "Another road", other = i)

/** Where a label still fits beside those at [places], on a map that shows all of [shown]. */
class Room(places: List<Pair<Double, Double>>, shown: List<Pair<Double, Double>> = places) {
    private val taken = places.toMutableList()
    private fun span(all: List<Pair<Double, Double>>, of: (Pair<Double, Double>) -> LatLon) = all.maxOfOrNull { a -> all.maxOf { b -> distanceM(of(a), of(b)) } } ?: 0.0
    private val whole = max(span(shown) { LatLon(it.first, shown[0].second) }, span(shown) { LatLon(shown[0].first, it.second) })

    /** Above a half open sheet a pin is about a third of the map wide and a seventh high. */
    fun take(at: Pair<Double, Double>): Boolean {
        val free = taken.none { distanceM(LatLon(at.first, 0.0), LatLon(it.first, 0.0)) < whole / 7 && distanceM(LatLon(at.first, at.second), LatLon(at.first, it.second)) < whole / 3 }
        if (free) taken += at
        return free
    }
}

private class OtherPlan(val id: Int, val pin: Pin?, val road: List<Pair<Double, Double>>?)

/**
 * A label for each plan that is not on the screen, at a charger or on the road, where it covers no other pin. With its road, when a source has checked it.
 * Without such a place there is no label. The Alternatives page has every plan.
 */
private fun otherPlans(plan: Plan, shown: PlanAlternative?, pins: List<Pin>, guess: Boolean): List<OtherPlan> {
    val now = (shown?.totals ?: plan.totals ?: return emptyList()).totalMinutes
    val room = Room(pins.map { it.lat to it.lon })
    return (listOf(null) + plan.alternatives).withIndex().filter { it.value !== shown }.mapNotNull { (i, other) ->
        val stops = other?.stops ?: plan.stops
        val totals = other?.totals ?: plan.totals!!
        val own = if (other == null) plan.polyline.takeIf { shown?.polyline != null || guess } else other.polyline
        val road = own?.let(::decodePolyline)?.takeIf { it.size > 1 }
        val place = (stops.filter { it.charger != null }.map { it.lat to it.lon } + road.orEmpty().let { r -> (1..3).mapNotNull { r.getOrNull(r.size * it / 4) } }).firstOrNull(room::take)
        val pin = place?.let { Pin(it.first, it.second, R.drawable.ic_split, difference(totals.totalMinutes - now), "Another plan", other = i) }
        if (pin == null && road == null) null else OtherPlan(i, pin, road)
    }
}

@DrawableRes
fun stopIcon(stops: List<PlanStop>, i: Int) = when {
    stops[i].charger != null && !stops[i].chargesNear -> R.drawable.ic_zap
    stops[i].meal -> R.drawable.ic_utensils
    i == 0 -> R.drawable.ic_navigate
    i == stops.lastIndex -> R.drawable.ic_flag
    else -> R.drawable.ic_map_pin
}

/** The parts of the road that lead to a stop which the battery does not reach. */
private fun failedParts(road: List<Pair<Double, Double>>, stops: List<PlanStop>): List<List<Pair<Double, Double>>> {
    if (stops.all { it.validStep }) return emptyList()
    var passed = 0.0
    val at = road.mapIndexed { i, (lat, lon) -> if (i > 0) passed += distanceM(LatLon(road[i - 1].first, road[i - 1].second), LatLon(lat, lon)); passed }
    var from = 0.0
    return stops.mapNotNull { stop ->
        val start = from
        from += stop.distanceM
        if (stop.validStep) null else road.filterIndexed { i, _ -> at[i] in start..from }
    }
}

/** Draws a [Pin] with its point at [x], [y], and gives back its box. */
fun drawPin(canvas: Canvas, context: Context, x: Float, y: Float, density: Float, pin: Pin, c: Colours): RectF {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 15 * density; typeface = Typeface.DEFAULT_BOLD }
    if (pin.dot) {
        val middle = y - DOT * density
        paint.color = c.panel.toArgb()
        canvas.drawCircle(x, middle, DOT * density, paint)
        paint.color = (if (pin.failed) c.bad else c.charge).toArgb()
        canvas.drawCircle(x, middle, (DOT - 2) * density, paint)
        return RectF(x - DOT * density, middle - DOT * density, x + DOT * density, middle + DOT * density)
    }
    val icon = 16 * density
    val wide = icon + if (pin.text.isEmpty()) 20 * density else paint.measureText(pin.text) + 24 * density
    val box = RectF(x - wide / 2, y - 34 * density, x + wide / 2, y - 6 * density)
    val shape = Path().apply {
        addRoundRect(box, 14 * density, 14 * density, Path.Direction.CW)
        moveTo(x - 6 * density, box.bottom - 1); lineTo(x, y); lineTo(x + 6 * density, box.bottom - 1); close()
    }
    paint.color = (if (pin.chosen) c.accent else if (pin.other != null) c.accentSoft else c.card).toArgb()
    paint.setShadowLayer(4 * density, 0f, density, 0x66000000)
    canvas.drawPath(shape, paint)
    paint.clearShadowLayer()
    val camera = pin.icon == R.drawable.ic_cctv
    if (pin.failed || camera) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = (if (camera) 3 else 2) * density
        paint.color = (if (camera) CAMERA_EDGE else c.bad).toArgb()
        canvas.drawRoundRect(box, 14 * density, 14 * density, paint)
        paint.style = Paint.Style.FILL
    }
    val text = (if (pin.chosen) c.onAccent else if (pin.other != null) c.onAccentSoft else c.text).toArgb()
    ContextCompat.getDrawable(context, pin.icon)?.mutate()?.run {
        setTint(if (pin.chosen || pin.other != null) text else if (pin.failed) c.bad.toArgb() else if (pin.charge) c.charge.toArgb() else text)
        val left = (box.left + 10 * density).toInt()
        val top = (box.centerY() - icon / 2).toInt()
        setBounds(left, top, left + icon.toInt(), top + icon.toInt())
        draw(canvas)
    }
    paint.color = text
    canvas.drawText(pin.text, box.left + 14 * density + icon, box.centerY() - (paint.ascent() + paint.descent()) / 2, paint)
    return box
}

/** The radius of a dot. */
const val DOT = 6f

/** So much larger is the charger to stop at now. */
private const val BIG_PIN = 1.6f

/** The same label for a marker of the Google map. Its point is at the bottom in the middle. */
fun pinBitmap(context: Context, normal: Float, pin: Pin, c: Colours): Bitmap {
    val density = if (pin.big) normal * BIG_PIN else normal
    val wide = drawPin(Canvas(), context, 0f, 0f, density, pin, c).width() + 12 * density
    val high = 42 * density
    return Bitmap.createBitmap(ceil(wide).toInt(), ceil(high).toInt(), Bitmap.Config.ARGB_8888).also { drawPin(Canvas(it), context, wide / 2, high - 1, density, pin, c) }
}

/**
 * Takes the place of the map while there is no Google key: the real shape of the route on a grid of latitude and longitude, with a scale.
 * It has no roads and no names, and does not pretend to.
 */
class RouteSketch(context: Context) : View(context) {
    var scene = Scene()
        set(value) {
            field = value
            contentDescription = if (value.pins.isEmpty()) "Empty map" else "Sketch of the route: ${(value.pins.map { "${it.name}, ${it.text}" } + value.crossings.map { "ferry ${it.name}" }).joinToString()}"
            invalidate()
        }
    var dark = true
        set(value) { field = value; invalidate() }

    /** Where the car is, during a drive. */
    var car: Pair<Double, Double>? = null
        set(value) { if (value != field) { field = value; invalidate() } }

    /** How much of each side something covers. */
    var covered = Rect()
        set(value) { field = value; invalidate() }

    /** Room for the note at the top. */
    var noteDp = 0f
        set(value) { field = value; invalidate() }

    /** The part of the view that nothing covers. */
    private val free get() = RectF(covered.left.toFloat(), covered.top.toFloat(), (width - covered.right).toFloat(), (height - covered.bottom).toFloat())

    /** Gets the number of the pin that the user taps. */
    var tap: ((Int) -> Unit)? = null
    private var boxes = emptyList<Pair<Int, RectF>>()

    override fun onDraw(canvas: Canvas) = canvas.withClip(0, 0, width, height) {
        val c = colours(dark)
        val density = resources.displayMetrics.density
        // Labels grow with the text size of the phone, as far as the map has room.
        val text = resources.configuration.fontScale.coerceIn(1f, 1.3f)
        drawColor(c.ground.toArgb())
        // A long name needs more room at the sides, or the edge cuts it off.
        val names = Paint().apply { textSize = 15 * density * text; typeface = Typeface.DEFAULT_BOLD }
        val side = (scene.pins.maxOfOrNull { (names.measureText(it.text) + 40 * density * text) / 2 + 6 * density } ?: 0f).coerceIn(44 * density, free.width().coerceAtLeast(1f) / 4 + 44 * density)
        val area = free.apply { left += side; right -= side; top += (44 * text + noteDp) * density; bottom -= 20 * density }
        if (area.width() <= 0 || area.height() <= 0) return@withClip
        // Without a trip it shows the middle of Norway. One place alone gets some room around it.
        val points = scene.points.ifEmpty { listOf(58.5 to 6.0, 64.0 to 12.0) }.let { all -> if (all.distinct().size > 1) all else all.first().let { (lat, lon) -> listOf(lat - 0.2 to lon, lat + 0.2 to lon) } }
        val flat = Flat(points, area.width(), area.height())
        val lines = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
        grid(this, flat, area, lines, c, density)

        lines.style = Paint.Style.STROKE
        fun draw(road: List<Pair<Double, Double>>, color: Int, wide: Float) {
            val path = Path()
            thin(road.map { (lat, lon) -> flat.x(lon) + area.left to flat.y(lat) + area.top }, 2 * density).forEachIndexed { i, (x, y) -> if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
            lines.color = color
            lines.strokeWidth = wide * density
            drawPath(path, lines)
        }
        scene.others.forEach { draw(it, c.muted.toArgb(), 5f) }
        if (scene.rest.isNotEmpty()) { draw(scene.rest, c.routeEdge.toArgb(), 10f); draw(scene.rest, c.muted.toArgb(), 6f) }
        draw(scene.road, c.routeEdge.toArgb(), 10f)
        if (scene.estimate) lines.pathEffect = DashPathEffect(floatArrayOf(1f, 11 * density), 0f)
        if (scene.parts.isEmpty()) draw(scene.road, c.route.toArgb(), 6f)
        scene.parts.filterIndexed { i, _ -> i % 2 == 1 }.forEach { draw(it, c.routeNext.toArgb(), 8f) }
        scene.parts.filterIndexed { i, _ -> i % 2 == 0 }.forEach { draw(it, c.route.toArgb(), 4f) }
        lines.pathEffect = null
        scene.failed.forEach { draw(it, c.bad.toArgb(), 6f) }
        if (scene.walk.isNotEmpty()) {
            lines.pathEffect = DashPathEffect(floatArrayOf(1f, 8 * density), 0f)
            draw(scene.walk, c.route.toArgb(), 5f)
            lines.pathEffect = null
        }
        scene.end?.let { (lat, lon) ->
            lines.color = c.routeEdge.toArgb()
            lines.strokeWidth = 4 * density
            drawCircle(flat.x(lon) + area.left, flat.y(lat) + area.top, 9 * density, lines)
        }
        scene.crossings.forEach { sea ->
            draw(listOf(sea.from, sea.to), c.routeEdge.toArgb(), 8f)
            lines.pathEffect = DashPathEffect(floatArrayOf(1f, 9 * density), 0f)
            draw(listOf(sea.from, sea.to), c.route.toArgb(), 4f)
            lines.pathEffect = null
        }
        scene.crossings.forEach { sea -> drawPin(this, context, flat.x(sea.middle.second) + area.left, flat.y(sea.middle.first) + area.top, density * text, sea.pin, c) }

        // Start and end last, so a charger next to them does not hide them. The open stop is on top of all.
        val last = scene.pins.indexOfLast { it.other == null && it.list == null }
        boxes = scene.flat().withIndex().sortedBy { (i, pin) -> if (pin.dot) -2 else if (pin.other != null) -1 else if (pin.chosen) 2 else if (i == 0 || i == last) 1 else 0 }
            .map { (i, pin) -> i to drawPin(this, context, flat.x(pin.lon) + area.left, flat.y(pin.lat) + area.top, density * text * (if (pin.big) BIG_PIN else 1f), pin, c) }
        car?.let { (lat, lon) ->
            lines.style = Paint.Style.FILL
            lines.color = c.panel.toArgb()
            drawCircle(flat.x(lon) + area.left, flat.y(lat) + area.top, 10 * density, lines)
            lines.color = c.charge.toArgb()
            drawCircle(flat.x(lon) + area.left, flat.y(lat) + area.top, 7 * density, lines)
        }
    }

    /** Whole degrees or parts of them, about 90 dp apart, with their numbers at the edge, and a scale in km. */
    private fun grid(canvas: Canvas, flat: Flat, area: RectF, paint: Paint, c: Colours, density: Float) {
        val shown = free
        fun step(span: Double, pixels: Float) = GRID.firstOrNull { it / span * pixels >= 90 * density } ?: GRID.last()
        val north = flat.latAt(-area.top)
        val south = flat.latAt(height - area.top)
        val west = flat.lonAt(-area.left)
        val east = flat.lonAt(width - area.left)
        paint.style = Paint.Style.FILL
        paint.textSize = 11 * density
        fun degrees(value: Double, step: Double, letters: String) =
            "%.${if (step >= 1) 0 else if (step >= 0.1) 1 else 2}f° ${if (value < 0) letters[1] else letters[0]}".format(java.util.Locale.ROOT, kotlin.math.abs(value))
        val high = step(north - south, height.toFloat())
        for (n in ceil(south / high).toInt()..(north / high).toInt()) {
            val y = flat.y(n * high) + area.top
            paint.color = c.grid.toArgb()
            canvas.drawRect(0f, y, width.toFloat(), y + density, paint)
            paint.color = c.muted.toArgb()
            if (y > shown.top + (30 + noteDp) * density && y < shown.bottom - 30 * density) canvas.drawText(degrees(n * high, high, "NS"), shown.left + 8 * density, y - 4 * density, paint)
        }
        val wide = step(east - west, width.toFloat())
        for (n in ceil(west / wide).toInt()..(east / wide).toInt()) {
            val x = flat.x(n * wide) + area.left
            paint.color = c.grid.toArgb()
            canvas.drawRect(x, 0f, x + density, height.toFloat(), paint)
        }
        val km = SCALE.lastOrNull { it / 111.2 * flat.scale <= 90 * density } ?: return
        val right = shown.right - 16 * density
        val left = right - (km / 111.2 * flat.scale).toFloat()
        val y = shown.bottom - 12 * density
        paint.color = c.muted.toArgb()
        canvas.drawRect(left, y, right, y + 2 * density, paint)
        for (x in listOf(left, right - 2 * density)) canvas.drawRect(x, y - 5 * density, x + 2 * density, y, paint)
        val text = "${if (km < 1) "${(km * 1000).toInt()} m" else "${km.toInt()} km"}"
        canvas.drawText(text, (left + right - paint.measureText(text)) / 2, y - 6 * density, paint)
    }

    // The list of the stops does the same for TalkBack and a keyboard.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val open = tap ?: return false
        if (event.action != MotionEvent.ACTION_UP) return true
        val room = 8 * resources.displayMetrics.density
        boxes.lastOrNull { (_, box) -> RectF(box).apply { inset(-room, -room) }.contains(event.x, event.y) }?.let { open(it.first) }
        return true
    }

    private companion object {
        val GRID = listOf(0.01, 0.02, 0.05, 0.1, 0.2, 0.5, 1.0, 2.0, 5.0, 10.0, 20.0, 45.0)
        val SCALE = listOf(0.1, 0.2, 0.5, 1.0, 2.0, 5.0, 10.0, 20.0, 50.0, 100.0, 200.0, 500.0, 1000.0)
    }
}
