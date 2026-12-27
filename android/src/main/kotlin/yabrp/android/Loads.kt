package yabrp.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

private const val NO_LIMIT_KMH = 135

/** Roof box, trailer and the like. One is on at a time. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ColumnScope.Loads(state: AppState, model: Model) {
    // Without the numbers of the car there is nothing to add to.
    if (state.vehicle?.facts == null) return
    var adding by rememberSaveable { mutableStateOf(false) }
    Heading("On the car now")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Chip("Nothing", state.load == null) { model.load(null) }
        state.loads.forEach { load -> Chip(load.name, load.name == state.loaded) { model.load(load.name) } }
        Chip("Other", adding) { adding = !adding }
    }
    if (adding) NewLoad { name -> adding = false; if (state.loads.none { it.name.equals(name, ignoreCase = true) }) model.changeLoad(Load(name, 10)); model.load(state.loads.find { it.name.equals(name, ignoreCase = true) }?.name ?: name) }
    val load = state.load ?: return
    CardBox {
        SlideRow("Extra consumption", load.extraPercent, 0..60, text = { "+$it%" }) { model.changeLoad(load.copy(extraPercent = it)) }
        SlideRow("Not faster than", load.maxKmh ?: NO_LIMIT_KMH, 60..NO_LIMIT_KMH, step = 5, text = { if (it == NO_LIMIT_KMH) "No limit" else "$it km/h" }) { model.changeLoad(load.copy(maxKmh = it.takeIf { v -> v < NO_LIMIT_KMH })) }
        Note("${consumption(state.carValues.referenceWhPerKm!!)} at 110 km/h with it. The first number is a guess. Compare it with what your car shows, and change it.")
        WideButton("Forget ${load.name}", Modifier.padding(top = 8.dp), icon = R.drawable.ic_trash_2) { model.forgetLoad(load.name) }
    }
}

@Composable
private fun NewLoad(add: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    val done = { if (name.isNotBlank()) add(name.trim()) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(name, { name = it.take(30) }, Modifier.weight(1f), singleLine = true, label = { Text("For example bicycles") }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions { done() })
        RoundButton(R.drawable.ic_add, "Add it") { done() }
    }
}
