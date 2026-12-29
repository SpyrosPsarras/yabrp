package yabrp.android

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import yabrp.shared.api.CarNumbers
import yabrp.shared.plan.VehiclePlug
import java.util.Locale

/** How [Page.OWN_CAR] opens. */
enum class OwnCarStart { CHOSEN, EMPTY, CHANGE }

private val PLUG_NAMES = listOf(VehiclePlug.TYPE2 to "Type 2", VehiclePlug.CCS2 to "CCS", VehiclePlug.CHADEMO to "CHAdeMO")

/** A field: its icon, its few words, its unit, and the whole name for a screen reader. The consumption is in kWh/100 km. */
private class Field(@DrawableRes val icon: Int, val label: String, val unit: String, val spoken: String)

private val FIELDS = listOf(
    Field(R.drawable.ic_battery_medium, "Usable", "kWh", "Usable battery in kWh"),
    Field(R.drawable.ic_battery_charging, "Total", "kWh", "Whole battery in kWh"),
    Field(R.drawable.ic_leaf, "110 km/h", "kWh/100 km", "Consumption at 110 km/h in kWh per 100 km"),
    Field(R.drawable.ic_car, "Weight", "kg", "Weight in kg"),
    Field(R.drawable.ic_zap, "DC", "kW", "Fastest charging in kW"),
    Field(R.drawable.ic_house, "AC", "kW", "Charging at home in kW"),
)

private fun Double.text() = String.format(Locale.ROOT, "%.1f", this).removeSuffix(".0")

private fun CarNumbers?.texts() = ArrayList(this?.let { listOf(usableKwh, grossKwh, referenceWhPerKm / 10, massKg, dcKw, acKw).map { it.text() } } ?: List(FIELDS.size) { "" })

/** What the user typed, or null when a field has no number. The server checks the limits. */
fun ownNumbers(name: String, texts: List<String>, plugs: Set<VehiclePlug>, from: String?): CarNumbers? {
    val n = texts.map { it.trim().replace(',', '.').toDoubleOrNull() ?: return null }
    // 15.5 and 155 mean the same, as on the web page.
    return CarNumbers(name.trim(), n[0], n[1], if (n[2] < 60) n[2] * 10 else n[2], n[3], n[5], n[4], plugs, from)
}

/** A new own car starts with the numbers of the chosen car, or empty. Or it changes the chosen own car. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ColumnScope.OwnCar(state: AppState, model: Model, start: OwnCarStart, startEmpty: () -> Unit, done: () -> Unit) {
    val chosen = state.vehicle
    val numbers = chosen?.numbers.takeIf { start != OwnCarStart.EMPTY }
    var name by rememberSaveable(start) { mutableStateOf(numbers?.let { if (start == OwnCarStart.CHANGE) it.name else "My ${it.name}" }.orEmpty()) }
    var texts by rememberSaveable(start) { mutableStateOf(numbers.texts()) }
    var plugs by rememberSaveable(start) { mutableStateOf(numbers?.plugs ?: setOf(VehiclePlug.TYPE2, VehiclePlug.CCS2)) }
    var missing by rememberSaveable(start) { mutableStateOf(false) }
    var info by rememberSaveable { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(name, { name = it.take(60) }, Modifier.weight(1f), singleLine = true, label = { Text("Name") })
        RoundButton(R.drawable.ic_info, "About these numbers", color = Color.Transparent) { info = !info }
    }
    if (info) Note(
        when {
            start == OwnCarStart.CHANGE -> "Old plans keep the numbers they were made with. yabrp guesses what is not here."
            numbers != null -> "The numbers start as those of ${chosen?.name}. yabrp guesses the rest as for that car."
            else -> "yabrp guesses what is not here."
        } + " Consumption: at a steady 110 km/h on a flat road on a mild day.",
    )
    FIELDS.forEachIndexed { i, field ->
        OutlinedTextField(
            texts[i], { texts = ArrayList(texts).apply { set(i, it) } }, Modifier.fillMaxWidth().semantics { contentDescription = field.spoken }, singleLine = true,
            label = { Text(field.label, maxLines = 1) }, leadingIcon = { Sign(field.icon, LocalColours.current.muted) }, suffix = { Text(field.unit, maxLines = 1) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        )
    }
    Heading("Plugs")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PLUG_NAMES.forEach { (plug, text) -> Chip(text, plug in plugs) { plugs = if (plug in plugs) plugs - plug else plugs + plug } }
    }
    if (missing) Message("A number in every field", bad = true)
    state.error?.let { Message(it, bad = true) }
    val from = chosen?.id.takeIf { start == OwnCarStart.CHOSEN }
    WideButton(state.busy ?: "Save", main = true, enabled = state.busy == null, icon = R.drawable.ic_check) {
        val typed = ownNumbers(name, texts, plugs, from)
        missing = typed == null
        if (typed != null) model.saveCar(chosen?.id.takeIf { start == OwnCarStart.CHANGE }, typed, done)
    }
    when {
        start == OwnCarStart.CHANGE && chosen != null -> WideButton("Delete", icon = R.drawable.ic_trash_2, enabled = state.busy == null) { model.deleteCar(chosen.id, done) }
        numbers != null -> WideButton("Start empty", tap = startEmpty)
    }
}
