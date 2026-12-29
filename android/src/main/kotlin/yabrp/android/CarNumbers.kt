package yabrp.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import yabrp.shared.api.ShownAverage
import yabrp.shared.api.ShownReply
import yabrp.shared.car.CarFacts
import yabrp.shared.car.CarSettings
import yabrp.shared.car.ChargeLearned
import yabrp.shared.car.Learned
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

const val WHAT_IT_MEANS = "What the car needs at a steady 110 km/h, on a flat road on a mild day. yabrp works out every other speed, hill and weather from it."

/** As a Volkswagen shows it, for example "19 kWh/100 km". */
fun consumption(whPerKm: Double): String = "${tenth(whPerKm / 10)} kWh/100 km"

private fun tenth(value: Double) = String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0")

/** Reads 15.5, 15,5 or 155 as Wh/km. No car needs more than 60 kWh/100 km or less than 60 Wh/km. */
fun whPerKm(text: String): Double? = number(text)?.let { if (it < 60) it * 10 else it }?.takeIf { it in 60.0..500.0 }

private fun number(text: String) = text.trim().replace(',', '.').toDoubleOrNull()

/** Where the number comes from, for the user. */
fun learnedText(learned: Learned?, facts: CarFacts, zone: ZoneId = ZoneId.systemDefault()): String {
    if (learned == null) return "This is the number of the profile. After each real drive of 20 km or more it moves a little towards what your car needed, by at most 5%."
    val since = DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH).format(Instant.ofEpochMilli(learned.sinceMs).atZone(zone))
    val from = if (learned.drives == 0) "From what your car showed on $since" else "Learned from ${learned.km.roundToInt()} km in ${if (learned.drives == 1) "1 drive" else "${learned.drives} drives"}, since $since"
    return "$from. The profile says ${consumption(facts.referenceWhPerKm)}."
}

/** The same in a few words, for the page. */
fun learnedShort(learned: Learned?) = when {
    learned == null -> "From the profile"
    learned.drives == 0 -> "From what your car showed"
    else -> "From ${learned.km.roundToInt()} km in ${if (learned.drives == 1) "1 drive" else "${learned.drives} drives"}"
}

/** How fast the car charges, for the user. */
fun chargeText(charge: ChargeLearned?, zone: ZoneId = ZoneId.systemDefault()): String {
    val how = "The server compares fast charges with the power your car tells, warm and below 80%. A slower charge moves it by at most 5%, a faster one by 2% and only after two of them."
    if (charge == null) return "Nothing learned yet. $how"
    val since = DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH).format(Instant.ofEpochMilli(charge.sinceMs).atZone(zone))
    return "Learned from ${if (charge.charges == 1) "1 charge" else "${charge.charges} charges"}, since $since. $how"
}

/** Which of the two numbers the drives teach. */
fun batteryText(settings: CarSettings): String = when {
    settings.usableKwh != null -> "Set by you. The drives teach only the consumption."
    settings.automatic && settings.learned?.usableKwh != null -> "Measured with the dongle."
    else -> "Without a dongle yabrp learns only the consumption, because a smaller battery and a thirstier car look the same. With the dongle it learns both."
}

/** Consumption and battery of the car, on the page of the car. */
@Composable
fun CarNumbers(state: AppState, model: Model) {
    val facts = state.vehicle?.facts ?: return
    val settings = state.car
    val c = LocalColours.current
    var asking by rememberSaveable { mutableStateOf(false) }
    val reference = settings.values().referenceWhPerKm ?: facts.referenceWhPerKm
    Heading("Consumption", WHAT_IT_MEANS)
    CardBox {
        Segments("Consumption", listOf(true to "Automatic", false to "Manual"), settings.automatic) { automatic ->
            // The manual mode starts with the number that counted until now.
            model.changeCar { copy(automatic = automatic, referenceWhPerKm = referenceWhPerKm ?: reference.takeIf { !automatic }) }
        }
        // With large letters the second number goes below the first one.
        FlowRow(Modifier.padding(top = 12.dp), Arrangement.spacedBy(10.dp)) {
            Text(consumption(reference), Modifier.alignByBaseline(), c.text, style = Type.title)
            Text("${reference.roundToInt()} Wh/km", Modifier.alignByBaseline(), c.muted, style = Type.text)
        }
        if (settings.automatic) {
            Note(learnedShort(settings.learned), learnedText(settings.learned, facts))
            settings.learned?.let { learned ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (learned.drives > 0) WideButton("Undo last drive", Modifier.weight(1f)) { model.changeCar { undo(changedMs) } }
                    WideButton("Reset", Modifier.weight(1f)) { model.changeCar { forget(changedMs) } }
                }
            }
        } else {
            val limits = facts.references
            SlideRow("Your number", reference.roundToInt(), limits.start.roundToInt()..limits.endInclusive.toInt(), Modifier.padding(top = 10.dp), text = { consumption(it.toDouble()) }) { model.changeCar { copy(referenceWhPerKm = it.toDouble()) } }
            Note("Stays until you change it", "During a drive yabrp still corrects the rest of that trip.")
            if (abs(reference - facts.referenceWhPerKm) >= 0.5) WideButton("Back to ${consumption(facts.referenceWhPerKm)}", Modifier.padding(top = 8.dp)) { model.changeCar { copy(referenceWhPerKm = facts.referenceWhPerKm) } }
        }
        if (!asking) WideButton("What your car shows", Modifier.padding(top = 8.dp)) { asking = true }
    }
    if (asking) ShownCard(state, model) { asking = false }
    Heading("Battery")
    CardBox {
        val limits = facts.batteries
        val size = settings.values().usableKwh ?: facts.usableKwh
        SlideRow("Usable", (size * 10).roundToInt(), (limits.start * 10).roundToInt()..(limits.endInclusive * 10).toInt(), text = { "${tenth(it / 10.0)} kWh" }) { model.changeCar { battery(it / 10.0, facts, changedMs) } }
        Note("Profile: ${tenth(facts.usableKwh)} kWh", batteryText(settings))
        if (settings.usableKwh != null) WideButton("Back to the default", Modifier.padding(top = 8.dp)) { model.changeCar { battery(null, facts, changedMs) } }
    }
    ChargeSpeed(settings, model)
}

/** How fast the car charged against its profile, with a reset. */
@Composable
fun ChargeSpeed(settings: CarSettings, model: Model) {
    val c = LocalColours.current
    Heading("Charging speed", chargeText(settings.charge))
    CardBox {
        val speed = ((settings.charge?.factor ?: 1.0) * 100).roundToInt()
        val charges = settings.charge?.charges ?: 0
        Row(
            Modifier.semantics(mergeDescendants = true) { contentDescription = "$speed% of the charge curve of the profile, ${if (charges == 1) "1 charge" else "$charges charges"} measured" },
            Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
        ) {
            Sign(R.drawable.ic_zap, c.muted)
            Text("$speed%", Modifier.weight(1f, fill = false), c.text, style = Type.title)
            Sign(R.drawable.ic_plug_zap, c.muted, size = 16.dp)
            Text("$charges", color = c.muted, style = Type.text)
        }
        if (settings.charge != null) WideButton("Reset", Modifier.padding(top = 8.dp)) { model.changeCar { forgetCharge(changedMs) } }
    }
}

/** Works out the number from the average on the display of the car. */
@Composable
private fun ShownCard(state: AppState, model: Model, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var average by rememberSaveable { mutableStateOf("") }
    var speed by rememberSaveable { mutableStateOf("") }
    var distance by rememberSaveable { mutableStateOf("") }
    var temperature by rememberSaveable { mutableStateOf("") }
    var reply by remember { mutableStateOf<ShownReply?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    CardBox {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Between { Text("What your car shows", color = LocalColours.current.text, style = Type.strong); RoundButton(R.drawable.ic_close, "Close what your car shows", tap = close) }
            Note("The long-term average on the display", "It is over all your roads, so yabrp works out what it means at 110 km/h. You can leave out what you do not know.")
            Field("Average, for example 15.5 or 155", average, "kWh/100 km or Wh/km") { average = it; reply = null }
            Field("Average speed", speed, "km/h") { speed = it; reply = null }
            Field("Over how many km", distance, "km") { distance = it; reply = null }
            Field("Usual outside temperature", temperature, "°C") { temperature = it; reply = null }
            problem?.let { Message(it, bad = true) }
            val answer = reply
            if (answer == null) WideButton("Work it out", main = true, enabled = whPerKm(average) != null) {
                problem = null
                scope.launch {
                    try {
                        reply = model.client().shown(state.vehicle!!.id, ShownAverage(whPerKm(average)!!, number(distance), number(speed), number(temperature)))
                    } catch (e: ServerException) {
                        problem = e.message
                    }
                }
            } else {
                Message(answer.text)
                if (answer.differs) WideButton("Use ${consumption(answer.adviceWhPerKm)}", main = true) { model.useShown(answer, number(distance)); close() }
                else WideButton("OK", main = true, tap = close)
            }
        }
    }
}

@Composable
private fun Field(label: String, value: String, unit: String, change: (String) -> Unit) = OutlinedTextField(
    value, { change(it.take(8)) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(label) }, suffix = { Text(unit) },
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
)

/** Takes over the number that fits to the display. In automatic mode the drives go on from it. */
fun Model.useShown(shown: ShownReply, overKm: Double?) = changeCar {
    if (!automatic) copy(referenceWhPerKm = shown.adviceWhPerKm)
    else copy(learned = Learned(shown.adviceWhPerKm, minOf(0.15, shown.doubtWhPerKm / shown.referenceWhPerKm), overKm ?: 0.0, 0, changedMs, changedMs, learned?.usableKwh, learned?.usableSpread ?: 0.1))
}
