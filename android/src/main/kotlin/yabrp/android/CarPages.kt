package yabrp.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import yabrp.shared.api.VehicleSummary
import kotlin.math.roundToInt

/** Stays above the list while it scrolls. No keyboard before a tap, because it would cover the makes. */
@Composable
fun CarSearch(text: String, change: (String) -> Unit) {
    val c = LocalColours.current
    val focus = LocalFocusManager.current
    Row(Modifier.fillMaxWidth().heightIn(48.dp).background(c.card, RoundedCornerShape(24.dp)).padding(start = 14.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Sign(R.drawable.ic_search, c.muted)
        BasicTextField(
            text, change, Modifier.weight(1f).padding(vertical = 12.dp).semantics { contentDescription = "Search a car" }, singleLine = true, textStyle = Type.text.copy(color = c.text), cursorBrush = SolidColor(c.accent),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done), keyboardActions = KeyboardActions { focus.clearFocus() },
            decorationBox = { field -> Box { if (text.isEmpty()) Text("Model 3, ID.4", color = c.muted, style = Type.text, maxLines = 1); field() } },
        )
        if (text.isNotEmpty()) RoundButton(R.drawable.ic_close, "Clear the search", color = Color.Transparent) { change("") }
    }
}

/**
 * The cars in steps: your cars and the makes, then the models of a make, then the versions of a model. [step] is "", "Make" or
 * "Make\nModel", and [open] goes to one. With a [text] it is what the search found.
 */
@Composable
fun ColumnScope.CarList(state: AppState, model: Model, step: String, text: String, open: (String) -> Unit, own: (OwnCarStart) -> Unit, chosen: () -> Unit) {
    state.error?.let { Message(it, bad = true) }
    if (state.vehicles.isEmpty()) {
        Note(state.busy ?: "No cars. Check the server.")
        if (state.busy == null) WideButton("Try again", tap = model::loadCars)
        return
    }
    val index = remember(state.vehicles) { CarIndex(state.vehicles) }
    val make = step.substringBefore('\n')
    fun car(car: VehicleSummary, name: String): @Composable () -> Unit = { CarRow(car, name, car.id == state.vehicle?.id) { model.chooseCar(car); chosen() } }
    val new: @Composable () -> Unit = { Item(R.drawable.ic_add, "New own car") { own(if (state.vehicle == null) OwnCarStart.EMPTY else OwnCarStart.CHOSEN) } }
    when {
        text.isNotBlank() -> {
            val found = remember(index, text) { index.find(text) }
            if (found.isEmpty()) Text("No such car", Modifier.semantics { liveRegion = LiveRegionMode.Polite }, LocalColours.current.text, style = Type.text)
            else ListBox(found.take(MOST_FOUND).map { car(it, fullName(it)) }, Modifier.clearTaps())
            if (found.size > MOST_FOUND) Note("${found.size - MOST_FOUND} more")
            ListBox(listOf(new))
        }
        '\n' in step -> ListBox(index.versions(make, step.substringAfter('\n')).map { car(it, it.place()!!.version.ifEmpty { step.substringAfter('\n') }) }, Modifier.clearTaps())
        step.isNotEmpty() -> ListBox(index.models(make).map { group ->
            group.cars.singleOrNull()?.let { car(it, "${group.text} ${it.place()!!.version}".trim()) } ?: { GroupRow(group) { open("$make\n${group.text}") } }
        }, Modifier.clearTaps())
        else -> {
            val yours = (state.usedCars.mapNotNull { id -> state.vehicles.find { it.id == id } } + index.own).distinct()
            if (yours.isNotEmpty()) {
                Heading("Your cars")
                val change = state.vehicle?.takeIf { it.own }?.let { mine -> @Composable { Item(R.drawable.ic_settings, "Change ${mine.name}") { own(OwnCarStart.CHANGE) } } }
                ListBox(yours.map { car(it, fullName(it)) } + listOfNotNull(change), Modifier.clearTaps())
                Heading("Makes")
            }
            ListBox(index.makes.map { group -> group.cars.singleOrNull()?.let { car(it, fullName(it)) } ?: { GroupRow(group) { open(group.text) } } }, Modifier.clearTaps())
            ListBox(listOf(new))
        }
    }
}

/** "Mercedes-Benz EQS". With large letters only the model, or the end of it is cut. */
@Composable
fun stepTitle(step: String) = if (LocalDensity.current.fontScale > 1.3f) step.substringAfter('\n') else step.replace('\n', ' ')

/** Without the years, which stand below it. */
private fun fullName(car: VehicleSummary) = car.place()?.run { "$make $model $version".trim() } ?: car.name

@Composable
private fun GroupRow(group: CarGroup, tap: () -> Unit) {
    val c = LocalColours.current
    Row(
        Modifier.fillMaxWidth().heightIn(52.dp).clickable(role = Role.Button, onClick = tap).semantics(mergeDescendants = true) { contentDescription = "${group.text}, ${group.cars.size} cars" }.padding(14.dp, 8.dp),
        Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
    ) {
        Text(group.text, Modifier.weight(1f), c.text, style = Type.text)
        Text("${group.cars.size}", color = c.muted, style = Type.text)
        Sign(R.drawable.ic_chevron_right, c.muted)
    }
}

/** A car with what tells it from the next one: the battery, the fastest charging and the years. */
@Composable
private fun CarRow(car: VehicleSummary, name: String, on: Boolean, tap: () -> Unit) {
    val c = LocalColours.current
    Row(
        Modifier.fillMaxWidth().heightIn(56.dp).clickable(role = Role.Button, onClick = tap).semantics(mergeDescendants = true) { selected = on }.padding(14.dp, 8.dp),
        Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, color = c.text, style = if (on) Type.strong else Type.text)
            FlowRow(Modifier.padding(top = 4.dp), Arrangement.spacedBy(14.dp), Arrangement.spacedBy(2.dp)) {
                val battery = car.numbers?.usableKwh ?: car.facts?.usableKwh
                battery?.let { Fact(R.drawable.ic_battery_medium, "${it.roundToInt()} kWh", "Usable battery") }
                car.numbers?.let { Fact(R.drawable.ic_zap, "${it.dcKw.roundToInt()} kW", "Fastest charging") }
                (if (car.own) "Own" else years(car.place()))?.let { Text(it, color = c.muted, style = Type.small) }
            }
        }
        if (on) Sign(R.drawable.ic_check, c.accent, description = "Chosen")
    }
}
