package yabrp.server.devsources

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import yabrp.shared.plan.Turn
import yabrp.shared.plan.TurnLane

/** "162; Ring 1" is on the signs as 162. */
internal fun roadNumber(step: JsonObject) = step["ref"]?.jsonPrimitive?.content?.substringBefore(';')?.trim()?.ifEmpty { null }

/** PROTOTYPE. An OSRM step in words. Null where the driver just goes on. [after] is the next step, which knows where a roundabout is left. */
// shortcut: English only. Valhalla sends finished sentences in many languages, and needs its own server.
internal fun turn(step: JsonObject, after: JsonObject? = null): Turn? {
    fun text(of: JsonObject, name: String) = of[name]?.jsonPrimitive?.content?.ifBlank { null }
    val maneuver = step["maneuver"]?.jsonObject ?: return null
    val type = text(maneuver, "type") ?: return null
    val modifier = text(maneuver, "modifier")
    val exit = maneuver["exit"]?.jsonPrimitive?.int
    val road = roadNumber(step) ?: text(step, "name")
    val signs = text(step, "destinations")?.substringAfter(": ")?.split(", ")?.take(2)?.joinToString(" and ")
    val onto = road?.let { " onto $it" }.orEmpty()
    val toward = signs?.let { " toward $it" } ?: onto
    val side = modifier?.substringAfterLast(' ')?.takeIf { it == "left" || it == "right" }
    val words = when {
        text(step, "mode") == "ferry" -> "Take the ferry" + text(step, "name")?.let { " $it" }.orEmpty()
        type == "depart" -> "Drive" + road?.let { " along $it" }.orEmpty()
        type == "roundabout" || type == "rotary" -> "At the roundabout, take the ${exit?.let(::ordinal) ?: "next"} exit$onto"
        type.startsWith("exit ") -> return null
        type == "merge" -> "Merge" + side?.let { " $it" }.orEmpty() + onto
        type == "on ramp" || type == "off ramp" -> "Take the ${if (type == "on ramp") "ramp" else "exit"}" + side?.let { " on the $it" }.orEmpty() + toward
        type == "fork" -> "Keep ${side ?: "straight"}$toward"
        modifier == "uturn" -> "Make a U-turn"
        modifier == null || side == null -> if (type == "turn" || type == "end of road") "Go straight on$onto" else return null
        type == "new name" -> return null
        type == "end of road" -> "At the end of the road, turn $side$onto"
        else -> (if (modifier.startsWith("slight")) "Bear $side" else "Turn $side") + onto
    }
    val lanes = step["intersections"]?.jsonArray?.firstOrNull()?.jsonObject?.get("lanes")?.jsonArray.orEmpty().map { it.jsonObject }.map { lane ->
        TurnLane(lane["indications"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }, lane["valid"]?.jsonPrimitive?.boolean ?: false)
    }
    val out = after?.get("maneuver")?.jsonObject?.takeIf { exit != null && text(it, "type").orEmpty().startsWith("exit ") }
    val angle = out?.let { ((it.getValue("bearing_after").jsonPrimitive.int - (maneuver["bearing_before"]?.jsonPrimitive?.int ?: return@let null) + 540).mod(360) - 180) }
    // The road behind the roundabout, and not the ring itself.
    val onward = if (out == null) step else after
    // "180: Hurdal, Eidsvoll Verk". The ramp itself often still has the number of the road that it leaves.
    val sign = text(onward, "destinations") ?: text(step, "destinations")
    val number = sign?.takeIf { ": " in it }?.substringBefore(": ")?.substringBefore(',')?.trim() ?: roadNumber(onward)
    return Turn(
        0.0, words, type, modifier, exit, lanes, number, text(onward, "name").takeIf { number == null }, sign?.substringAfter(": ")?.substringBefore(',')?.trim(), text(step, "exits")?.substringBefore(';'), angle,
    )
}

private fun ordinal(n: Int) = "$n" + when { n % 100 in 11..13 -> "th"; n % 10 == 1 -> "st"; n % 10 == 2 -> "nd"; n % 10 == 3 -> "rd"; else -> "th" }
