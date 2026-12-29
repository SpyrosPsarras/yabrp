package yabrp.android.drive

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Alert
import androidx.car.app.model.CarText
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Template
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import yabrp.android.CardBox
import yabrp.android.Info
import yabrp.android.LocalColours
import yabrp.android.Note
import yabrp.android.R
import yabrp.android.RoundButton
import yabrp.android.Type
import yabrp.android.WideButton
import yabrp.android.button
import yabrp.android.percent
import yabrp.android.row
import yabrp.android.rowLimit
import kotlin.math.roundToInt

/** The car stood at a charger of the plan, and nobody told the battery since. yabrp must not guess that it charged. */
data class ChargeQuestion(
    val charger: String,
    /** What yabrp counted with when the car left the charger: the battery without a charge. */
    val batteryPercent: Double,
    /** What the plan had for leaving. It is only a suggestion. */
    val plannedPercent: Double,
    /** The car stood near this charger, so perhaps it charged at another one. */
    val near: Boolean = false,
) {
    val suggestion get() = plannedPercent.roundToInt().coerceIn(0, 100)

    /** Where the battery number comes from, as long as nobody answered. */
    val source get() = "without a charge at ${charger.substringBefore(',')}"
}

/** The answer belongs to the driver, so it stays on the screen until it is there. */
@Composable
fun AskCharge(question: ChargeQuestion) {
    val c = LocalColours.current
    val driving = LocalContext.current.driving
    var to by rememberSaveable(question.charger) { mutableIntStateOf(question.suggestion) }
    CardBox {
        val place = question.charger.substringBefore(',')
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (question.near) "Charged near $place?" else "Charged at $place?", Modifier.weight(1f), c.text, style = Type.large)
            Info("Until you answer, yabrp counts with ${percent(question.batteryPercent)}, as if you did not charge.")
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            RoundButton(R.drawable.ic_minus, "Charged one percent less") { to = (to - 1).coerceAtLeast(0) }
            Text("$to%", Modifier.weight(1f), c.text, textAlign = TextAlign.Center, style = Type.title)
            RoundButton(R.drawable.ic_add, "Charged one percent more") { to = (to + 1).coerceAtMost(100) }
        }
        WideButton("Yes, to $to%", Modifier.heightIn(56.dp), main = true) { driving.charged(to) }
        WideButton("I did not charge", Modifier.padding(top = 8.dp).heightIn(56.dp)) { driving.charged(null) }
    }
}

/** In the car: yes with the number of the plan, or another number on a page of its own. An alert has room for two buttons. */
fun chargeAlert(id: Int, question: ChargeQuestion, driving: Driving, other: () -> Unit): Alert =
    Alert.Builder(id, CarText.create("Did you charge${if (question.near) " near there" else ""} to ${question.suggestion}%?"), 25_000).setSubtitle(CarText.create("Until you answer, yabrp counts with ${percent(question.batteryPercent)}"))
        .addAction(button("Yes") { driving.charged(question.suggestion) }).addAction(button("Other", other)).build()

/** The titles stay the same, so a tap counts as a refresh and not as another screen. */
class ChargeScreen(carContext: CarContext, private val question: ChargeQuestion) : Screen(carContext) {
    private var to = question.suggestion

    private fun answer(percent: Int?) {
        carContext.driving.charged(percent)
        finish()
    }

    override fun onGetTemplate(): Template {
        fun step(by: Int) = row(if (by > 0) "$by% more" else "${-by}% less").setOnClickListener { to = (to + by).coerceIn(0, 100); invalidate() }.build()
        val rows = listOf(
            row("Yes, I charged", "To $to%").setOnClickListener { answer(to) }.build(), row("I did not charge", "yabrp goes on with ${percent(question.batteryPercent)}").setOnClickListener { answer(null) }.build(),
            step(5), step(-5), step(1), step(-1),
        ).take(carContext.rowLimit())
        return ListTemplate.Builder().setSingleList(ItemList.Builder().apply { rows.forEach(::addItem) }.build())
            .setHeader(Header.Builder().setTitle("Did you charge?").setStartHeaderAction(Action.BACK).build()).build()
    }
}
