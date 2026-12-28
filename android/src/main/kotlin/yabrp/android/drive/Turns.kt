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
data class NextTurn(val turn: Turn?, val metres: Double, val then: Turn? = null)

private const val ON_ROAD_M = 60.0

/** PROTOTYPE. Follows the turns of a plan and says what to say when. Plain Kotlin, without Android. */
// shortcut: it finds no new way when the car leaves the road. That needs a call to the server for a new plan.
class TurnGuide(plan: Plan) {
    private val line = decodePolyline(plan.polyline)
    private val lineM = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    private val all = plan.turns
    private var index = 0
    private var lastEndM = Double.MAX_VALUE
    private var last: Pair<Double, Double>? = null
    private var said = -1 to 0

    val hasTurns get() = all.isNotEmpty() && line.size > 1

    /** The turn ahead, and the sentence to say now, if any. The car is not further on the line than [endM]: the way out of a charger is often the way in. */
    fun at(here: LatLon, utc: Double, endM: Double = Double.MAX_VALUE): Pair<NextTurn, String?> {
        val end = lineM.indexOfFirst { it >= endM }.let { if (it == -1) line.lastIndex else it }
        // What comes after the stop is not said, not even as "then", before the car was there.
        val turns = all.indexOfFirst { it.type == "arrive" && it.lineM >= endM - 5 }.let { if (it == -1) all else all.subList(0, it + 1) }
        // The car was at the stop, so on the same road it is now on the way out.
        if (endM > lastEndM + 5) index = max(index, lineM.indexOfFirst { it >= lastEndM - 5 })
        lastEndM = endM
        // A new plan starts from its first point.
        index = min(index, end)
        // First only the road just ahead, because a road can pass the same place twice.
        val ahead = lineM.binarySearch(lineM[index] + 3_000).let { if (it >= 0) it else -it - 1 }.coerceIn(index, end)
        val spot = line.nearest(here, index, ahead).takeIf { it.distanceM < ON_ROAD_M } ?: line.nearest(here, 0, end)
        if (spot.distanceM > ON_ROAD_M) return NextTurn(null, spot.distanceM) to null
        index = spot.index
        val along = lineM[index] + spot.part * (lineM[min(index + 1, line.lastIndex)] - lineM[index])
        val speed = last?.let { (m, t) -> if (utc > t) ((along - m) / (utc - t)).coerceIn(3.0, 45.0) else null } ?: 10.0
        last = along to utc
        val i = turns.indexOfFirst { it.lineM > along + 5 }
        if (i < 0) return NextTurn(turns.last(), 0.0) to null
        val left = turns[i].lineM - along
        val stage = if (left < max(35.0, speed * 7)) 2 else if (left < max(200.0, speed * 35)) 1 else 0
        val then = turns.getOrNull(i + 1)?.takeIf { it.lineM - turns[i].lineM < 150 }
        val words = when {
            i < said.first || i == said.first && stage <= said.second || stage == 0 -> null
            stage == 2 -> turns[i].text + then?.let { ". Then ${it.text.replaceFirstChar(Char::lowercase)}" }.orEmpty()
            else -> "In ${spoken(left)}, ${turns[i].text.replaceFirstChar(Char::lowercase)}"
        }
        if (words != null) said = i to stage
        // "Then ..." has announced the next one, and an early sentence for it would cut this one off.
        if (stage == 2 && then != null && words != null) said = i + 1 to 1
        return NextTurn(turns[i], left, then) to words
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
}

private fun degrees(direction: String?) = when (direction) {
    "slight right" -> 45.0; "right" -> 90.0; "sharp right" -> 135.0; "uturn" -> 180.0
    "slight left" -> -45.0; "left" -> -90.0; "sharp left" -> -135.0
    else -> 0.0
}

private fun arrow(canvas: Canvas, paint: Paint, x: Float, size: Float, direction: String?) {
    val angle = Math.toRadians(degrees(direction) - 90)
    val (cx, cy) = x + size / 2 to size * 0.52f
    val (tx, ty) = cx + (cos(angle) * size * 0.34).toFloat() to cy + (sin(angle) * size * 0.34).toFloat()
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = size * 0.11f
    paint.strokeCap = Paint.Cap.ROUND
    paint.strokeJoin = Paint.Join.ROUND
    canvas.drawPath(Path().apply {
        moveTo(cx, size * 0.92f); lineTo(cx, cy); lineTo(tx, ty)
        for (side in listOf(-0.75, 0.75)) { moveTo(tx, ty); lineTo(tx - (cos(angle + side) * size * 0.2).toFloat(), ty - (sin(angle + side) * size * 0.2).toFloat()) }
    }, paint)
}

/** The arrow of a turn. A roundabout is a ring with the number of the exit. */
fun turnBitmap(turn: Turn, size: Int, color: Int): Bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { picture ->
    val canvas = Canvas(picture)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    if (turn.type == "roundabout" || turn.type == "rotary") {
        paint.textSize = size * 0.5f
        paint.textAlign = Paint.Align.CENTER
        paint.isFakeBoldText = true
        canvas.drawText("${turn.exit ?: ""}", size / 2f, size * 0.68f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = size * 0.09f
        canvas.drawCircle(size / 2f, size / 2f, size * 0.42f, paint)
    } else if (turn.type == "arrive") {
        canvas.drawCircle(size / 2f, size / 2f, size * 0.2f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = size * 0.08f
        canvas.drawCircle(size / 2f, size / 2f, size * 0.38f, paint)
    } else arrow(canvas, paint, 0f, size.toFloat(), turn.modifier)
}

/** All lanes side by side. The good ones are bright. */
fun lanesBitmap(lanes: List<TurnLane>, size: Int, color: Int): Bitmap = Bitmap.createBitmap(size * lanes.size, size, Bitmap.Config.ARGB_8888).also { picture ->
    val canvas = Canvas(picture)
    lanes.forEachIndexed { i, lane ->
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; alpha = if (lane.good) 255 else 80 }
        lane.directions.ifEmpty { listOf("straight") }.forEach { arrow(canvas, paint, (i * size).toFloat(), size.toFloat(), it) }
    }
}
