package yabrp.android.drive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import yabrp.android.TAG
import yabrp.android.cuts
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import yabrp.shared.plan.Plan
import yabrp.shared.plan.Turn
import yabrp.shared.plan.TurnLane
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** The turn ahead. [turn] is null when the car is not on the road of the plan. */
data class NextTurn(val turn: Turn?, val metres: Double, val then: Turn? = null, /** Along the road to the next charge stop, when there is one. */ val toStopM: Double? = null, /** The number of the road that the car is on. */ val follow: String? = null) {
    /** The next turn is so far away that only the road itself counts now. */
    val far get() = turn != null && metres > FAR_M
}

/** The car stands at the destination, and "Now" above "Arrived" says nothing. While it still rolls the last arrow stays. */
fun NextTurn.isOver(live: DriveState) = live.arrived && turn?.type == "arrive" && metres < 50 && (live.speedKmh ?: 0.0) < 3

private const val ON_ROAD_M = 60.0
private const val FAR_M = 3_000.0

/** So long before a charge stop the turns name it. */
private const val STOP_AHEAD_M = 2_500.0

/** Then the voice says that it comes. */
private const val STOP_SOON_M = 1_050.0

/** PROTOTYPE. Follows the turns of a plan and says what to say when. Plain Kotlin, without Android. */
// shortcut: it finds no new way when the car leaves the road. That needs a call to the server for a new plan.
class TurnGuide(private val plan: Plan) {
    private val line = decodePolyline(plan.polyline)
    private val lineM = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    /** The charge stops: the number in the plan, the place on the line, and what to call it. */
    private val ends = cuts(line, plan.stops, plan.turns).withIndex().filter { (i, _) -> plan.stops[i].chargeMinutes > 0 }.map { (i, metres) -> End(i, metres, plan.stops[i].run { charger?.network ?: name.substringBefore(',') }) }
    private val turns = plan.turns.map(::named)
    private var index = 0
    private var lastStop: Int? = null
    private var last: Pair<Double, Double>? = null
    private var said = -1 to 0
    private var toldStop = -1

    private class End(val stop: Int, val lineM: Double, val name: String)

    /** Near a charge stop every turn says where it leads. The last one says how far the charger is behind it. */
    private fun named(turn: Turn): Turn {
        if (turn.type == "arrive" || turn.type == "depart") return turn
        val end = ends.firstOrNull { it.lineM > turn.lineM + 15 }?.takeIf { it.lineM - turn.lineM < STOP_AHEAD_M } ?: return turn
        val last = plan.turns.none { it.lineM > turn.lineM && it.lineM < end.lineM - 15 && it.type != "arrive" }
        return when {
            last -> turn.copy(text = "${turn.text}. The charger ${end.name} is ${spoken(end.lineM - turn.lineM)} after it")
            " onto " !in turn.text && " toward " !in turn.text -> turn.copy(text = "${turn.text} toward the charger ${end.name}")
            else -> turn
        }
    }

    val hasTurns get() = turns.isNotEmpty() && line.size > 1

    /**
     * The turn ahead, and the sentence to say now, if any. [stop] is the charge stop that the car drives to: nothing behind it counts,
     * because the road out of a charger is often the road into it.
     */
    fun at(here: LatLon, utc: Double, stop: Int? = null): Pair<NextTurn, String?> {
        val end = ends.find { it.stop == stop }
        // A point more, so that the car can stand a bit behind it.
        val lastPoint = end?.let { lineM.binarySearch(it.lineM).let { i -> if (i >= 0) i else -i - 1 } }?.coerceIn(1, line.lastIndex) ?: line.lastIndex
        // The car was at the stop, so on the same road it is now on the way out.
        if (lastStop != stop) ends.find { it.stop == lastStop }?.let { was -> index = max(index, lineM.indexOfFirst { it >= was.lineM - 5 }) }
        lastStop = stop
        index = min(index, lastPoint)
        // First only the road just ahead, because a road can pass the same place twice.
        val ahead = lineM.binarySearch(lineM[index] + 3_000).let { if (it >= 0) it else -it - 1 }.coerceIn(index, lastPoint)
        val spot = line.nearest(here, index, ahead).takeIf { it.distanceM < ON_ROAD_M } ?: line.nearest(here, 0, lastPoint)
        if (spot.distanceM > ON_ROAD_M) return NextTurn(null, spot.distanceM) to null
        index = spot.index
        val along = lineM[index] + spot.part * (lineM[min(index + 1, line.lastIndex)] - lineM[index])
        val speed = last?.let { (m, t) -> if (utc > t) ((along - m) / (utc - t)).coerceIn(3.0, 45.0) else null } ?: 10.0
        last = along to utc
        val toStop = end?.let { (it.lineM - along).coerceAtLeast(0.0) }
        // Early and once, so that nobody drives past it.
        val stopWords = if (toStop != null && toStop < STOP_SOON_M && toldStop != end.stop) "Charging stop in ${spoken(toStop)}: ${end.name}".also { toldStop = end.stop } else null
        val follow = plan.roads.lastOrNull { it.lineM <= along + 5 }?.number
        val i = turns.indexOfFirst { it.lineM > along + 5 && (end == null || it.lineM < end.lineM + 15 && it.type != "depart") }
        if (i < 0) return (if (end != null) NextTurn(Turn(end.lineM, "Charge here", "arrive"), toStop!!, toStopM = toStop, follow = follow) else NextTurn(turns.last(), 0.0)) to stopWords
        val left = turns[i].lineM - along
        val stage = if (left < max(35.0, speed * 7)) 2 else if (left < max(200.0, speed * 35)) 1 else 0
        val then = turns.getOrNull(i + 1)?.takeIf { it.lineM - turns[i].lineM < 150 && (end == null || it.lineM < end.lineM + 15 && it.type != "depart") }
        val words = when {
            i < said.first || i == said.first && stage <= said.second || stage == 0 -> null
            stage == 2 -> turns[i].text + then?.let { ". Then ${it.text.replaceFirstChar(Char::lowercase)}" }.orEmpty()
            else -> "In ${spoken(left)}, ${turns[i].text.replaceFirstChar(Char::lowercase)}"
        }
        if (words != null) said = i to stage
        // "Then ..." has announced the next one, and an early sentence for it would cut this one off.
        if (stage == 2 && then != null && words != null) said = i + 1 to 1
        return NextTurn(turns[i], left, then, toStop, follow) to listOfNotNull(stopWords, words).joinToString(". ").ifEmpty { null }
    }
}

/** A distance as people say it. */
fun spoken(metres: Double): String = when {
    metres >= 1_950 -> "${(metres / 1000).toInt()} kilometres"
    metres >= 950 -> "one kilometre"
    metres >= 100 -> "${(metres / 100).toInt() * 100} metres"
    else -> "${max(1, (metres / 10).toInt()) * 10} metres"
}

/** Android's own voice, on the channel for navigation. Music gets quieter while it speaks. */
class Voice(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val kind = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    /** A warning is no instruction for the way, and the channel for navigation is only for those (Google's rule DD-1). */
    private val alert = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = if (Build.VERSION.SDK_INT >= 26) AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(kind).build() else null
    private var ready = false
    private val speaker: TextToSpeech = TextToSpeech(context) { status -> started(status) }

    private fun started(status: Int) {
        ready = status == TextToSpeech.SUCCESS
        Log.i(TAG, "Voice ready: $ready")
        if (!ready) return
        speaker.language = Locale.UK
        speaker.setAudioAttributes(kind)
        speaker.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) = Unit
            override fun onDone(id: String) { Log.i(TAG, "Said: $id"); quiet() }
            @Deprecated("Android calls it") override fun onError(id: String) { Log.w(TAG, "Could not say: $id"); quiet() }
        })
    }

    private fun quiet() { if (Build.VERSION.SDK_INT >= 26) audio.abandonAudioFocusRequest(focus!!) }

    fun say(text: String, warning: Boolean = false) {
        if (!ready) return
        speaker.setAudioAttributes(if (warning) alert else kind)
        if (Build.VERSION.SDK_INT >= 26) audio.requestAudioFocus(focus!!)
        speaker.speak(text, TextToSpeech.QUEUE_FLUSH, null, text)
    }

    fun stop() { speaker.stop() }

    /** yabrp speaks now: then the sound that plays is its own. */
    val speaking get() = ready && runCatching { speaker.isSpeaking }.getOrDefault(false)
}

private fun degrees(direction: String?) = when (direction) {
    "slight right" -> 45.0; "right" -> 90.0; "sharp right" -> 135.0; "uturn" -> 180.0
    "slight left" -> -45.0; "left" -> -90.0; "sharp left" -> -135.0
    else -> 0.0
}

private fun arrow(canvas: Canvas, paint: Paint, x: Float, size: Float, direction: String?) {
    if (direction == "uturn") return back(canvas, paint, x, size)
    val angle = Math.toRadians(degrees(direction) - 90)
    val (cx, cy) = x + size / 2 to size * 0.52f
    val (tx, ty) = cx + (cos(angle) * size * 0.34).toFloat() to cy + (sin(angle) * size * 0.34).toFloat()
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = size * 0.14f
    paint.strokeCap = Paint.Cap.ROUND
    paint.strokeJoin = Paint.Join.ROUND
    canvas.drawPath(Path().apply {
        moveTo(cx, size * 0.92f); lineTo(cx, cy); lineTo(tx, ty)
        for (side in listOf(-0.75, 0.75)) { moveTo(tx, ty); lineTo(tx - (cos(angle + side) * size * 0.2).toFloat(), ty - (sin(angle + side) * size * 0.2).toFloat()) }
    }, paint)
}

/** Up, around to the left, and down. */
private fun back(canvas: Canvas, paint: Paint, x: Float, size: Float) {
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = size * 0.14f
    paint.strokeCap = Paint.Cap.ROUND
    paint.strokeJoin = Paint.Join.ROUND
    val (right, left, down) = Triple(x + size * 0.72f, x + size * 0.3f, size * 0.78f)
    canvas.drawPath(Path().apply {
        moveTo(right, size * 0.92f); lineTo(right, size * 0.36f)
        arcTo(left, size * 0.15f, right, size * 0.57f, 0f, -180f, false)
        lineTo(left, down)
        moveTo(left - size * 0.17f, down - size * 0.18f); lineTo(left, down); lineTo(left + size * 0.17f, down - size * 0.18f)
    }, paint)
}

/** The arrow of a turn. A roundabout shows the way through it, with the number of the exit in the middle. */
fun turnBitmap(turn: Turn, size: Int, color: Int): Bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { picture ->
    val canvas = Canvas(picture)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    if (turn.type == "roundabout" || turn.type == "rotary") roundabout(canvas, paint, size.toFloat(), turn)
    else if (turn.type == "arrive") {
        canvas.drawCircle(size / 2f, size / 2f, size * 0.2f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = size * 0.08f
        canvas.drawCircle(size / 2f, size / 2f, size * 0.38f, paint)
    } else arrow(canvas, paint, 0f, size.toFloat(), turn.modifier)
}

/** The car comes from below and goes round to the right of the middle. */
private fun roundabout(canvas: Canvas, paint: Paint, size: Float, turn: Turn) {
    // An old server does not say the angle, and then the number of the exit is a fair guess.
    val angle = (turn.angle ?: when (turn.exit) { 1 -> 90; 2 -> 0; 3 -> -90; else -> 0 }).toDouble()
    val (x, y, ring) = Triple(size * 0.5f, size * 0.5f, size * 0.25f)
    paint.style = Paint.Style.STROKE
    paint.strokeCap = Paint.Cap.ROUND
    paint.strokeJoin = Paint.Join.ROUND
    paint.strokeWidth = size * 0.07f
    paint.alpha = 90
    canvas.drawCircle(x, y, ring, paint)
    paint.alpha = 255
    paint.strokeWidth = size * 0.11f
    // 0 degrees is up. On a canvas 0 is to the right, and the way round goes against the clock.
    val out = Math.toRadians(angle - 90)
    fun at(far: Float) = x + (cos(out) * far).toFloat() to y + (sin(out) * far).toFloat()
    val sweep = -((180 - angle).mod(360.0)).toFloat().coerceAtLeast(20f)
    val tip = at(size * 0.47f)
    canvas.drawPath(Path().apply {
        moveTo(x, size * 0.97f); lineTo(x, y + ring)
        arcTo(x - ring, y - ring, x + ring, y + ring, 90f, sweep, false)
        lineTo(tip.first, tip.second)
        for (side in listOf(-0.7, 0.7)) { moveTo(tip.first, tip.second); lineTo(tip.first - (cos(out + side) * size * 0.16).toFloat(), tip.second - (sin(out + side) * size * 0.16).toFloat()) }
    }, paint)
    val number = turn.exit ?: return
    paint.style = Paint.Style.FILL
    paint.textAlign = Paint.Align.CENTER
    paint.isFakeBoldText = true
    paint.textSize = size * 0.28f
    canvas.drawText("$number", x, y + size * 0.1f, paint)
}

/** All lanes side by side. The good ones are bright. */
fun lanesBitmap(lanes: List<TurnLane>, size: Int, color: Int): Bitmap = Bitmap.createBitmap(size * lanes.size, size, Bitmap.Config.ARGB_8888).also { picture ->
    val canvas = Canvas(picture)
    lanes.forEachIndexed { i, lane ->
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; alpha = if (lane.good) 255 else 70 }
        lane.directions.ifEmpty { listOf("straight") }.forEach { arrow(canvas, paint, (i * size).toFloat(), size.toFloat(), it) }
    }
}
