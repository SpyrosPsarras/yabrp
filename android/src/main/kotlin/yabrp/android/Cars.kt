package yabrp.android

import yabrp.shared.api.CarKind
import yabrp.shared.api.VehicleSummary
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.min

/** A [text] of a list with the cars behind it. With one car it is that car. */
class CarGroup(val text: String, val cars: List<VehicleSummary>)

/** So many rows a search shows. Who sees more types another letter. */
const val MOST_FOUND = 30

/** Makes of more than one word, only for a server that does not tell the make. */
private val LONG_MAKES = listOf("Alfa Romeo", "Aston Martin", "GAC Aion", "Land Rover", "MG Motor")

/** What people type for a make. */
private val SHORT_MAKES = mapOf("vw" to "volkswagen", "merc" to "mercedes")

private val YEARS = Regex(" (\\d{4})(?: to (\\d{4}))?$")

/** From the catalogue, or read from the name when an old server does not tell it. Null for an own car. */
fun VehicleSummary.place(): CarKind? {
    if (own) return null
    kind?.let { return it }
    val years = YEARS.find(name)
    val plain = name.removeSuffix(years?.value.orEmpty())
    val make = LONG_MAKES.find { plain.startsWith("$it ") } ?: plain.substringBefore(' ')
    val first = years?.groupValues?.get(1)?.toInt() ?: 0
    return CarKind(make, plain.removePrefix(make).trim().ifEmpty { plain }, "", first, years?.groupValues?.get(2)?.toIntOrNull() ?: first)
}

/** Small letters without accents, and nothing but letters and digits: "ID.4" and "id 4" are the same, and "Citroën" is "citroen". */
private fun plain(text: String) = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).filter { it in 'a'..'z' || it in '0'..'9' }

/** The cars of the server in steps and for a search. Made once for a list, and all of it on the phone. */
class CarIndex(all: List<VehicleSummary>) {
    private class Entry(val car: VehicleSummary, val kind: CarKind?) {
        private val name = kind?.run { "$make $model $version" } ?: car.name
        private val years = kind?.run { firstYear..lastYear }

        /** Without spaces, so that "model3" and "id4" fit. The battery is apart, or "4" with "77" would be "477". */
        val whole = plain(name)
        val battery = car.numbers?.let { "${Math.round(it.usableKwh)}kwh" }.orEmpty()
        val words = name.split(' ', '-', '.').map(::plain).filter { it.isNotEmpty() }
        val starts = words + listOfNotNull(kind?.let { plain(it.model) }, whole)

        /** 0 when [word] is a word of the car, 1 when one begins with it, 2 when it is somewhere in the name, null when it is not there. */
        fun fits(word: String) = when {
            word in starts -> 0
            starts.any { it.startsWith(word) } || battery.isNotEmpty() && battery.startsWith(word) && word.length > 1 -> 1
            word in whole || word.length == 4 && years != null && word.toIntOrNull()?.let { it in years } == true -> 2
            else -> null
        }

        /** The same for a word with a small mistake. Short words and numbers must be right, or everything fits. */
        fun almost(word: String): Int? = fits(word) ?: if (word.length < 4 || word.any(Char::isDigit)) null else {
            val most = if (word.length < 8) 1 else 2
            3.takeIf { words.any { known -> known.length >= 4 && (-1..1).any { mistakes(word, known.take(word.length + it)) <= most } } }
        }
    }

    private val entries = all.map { Entry(it, it.place()) }
    // Without accents, or Škoda comes after Zeekr.
    private val byText = compareBy<String> { plain(it) }.thenBy { it }

    /** The cars that the user made. */
    val own = all.filter { it.own }

    val makes: List<CarGroup> = groups(entries.filter { it.kind != null }) { it.make }

    fun models(make: String): List<CarGroup> = groups(entries.filter { it.kind?.make == make }) { it.model }

    /** The newest years of each version first. */
    fun versions(make: String, model: String): List<VehicleSummary> = entries.filter { it.kind?.make == make && it.kind.model == model }
        .sortedWith(compareBy<Entry, String>(byText) { it.kind!!.version }.thenBy { it.car.numbers?.usableKwh ?: 0.0 }.thenByDescending { it.kind!!.lastYear }).map { it.car }

    private fun groups(of: List<Entry>, by: (CarKind) -> String) = of.groupBy { by(it.kind!!) }.map { (text, cars) -> CarGroup(text, cars.map { it.car }) }.sortedWith(compareBy(byText) { it.text })

    /** The cars that have every word of [text], in any order, the best first. When there is none, a small mistake in a word is fine. */
    fun find(text: String): List<VehicleSummary> {
        val words = text.split(' ').map(::plain).filter { it.isNotEmpty() }.map { SHORT_MAKES[it] ?: it }
        if (words.isEmpty()) return emptyList()
        fun rated(rate: Entry.(String) -> Int?) = entries.mapNotNull { entry -> var sum = 0; for (word in words) sum += entry.rate(word) ?: return@mapNotNull null; entry to sum }
        return rated { fits(it) }.ifEmpty { rated { almost(it) } }.sortedBy { it.second }.map { it.first.car }
    }
}

/** How many letters are wrong, missing, too much, or in the place of their neighbour. */
internal fun mistakes(a: String, b: String): Int {
    if (abs(a.length - b.length) > 2) return 3
    val rows = Array(a.length + 1) { i -> IntArray(b.length + 1) { j -> if (i == 0) j else if (j == 0) i else 0 } }
    for (i in 1..a.length) for (j in 1..b.length) {
        rows[i][j] = minOf(rows[i - 1][j] + 1, rows[i][j - 1] + 1, rows[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) rows[i][j] = min(rows[i][j], rows[i - 2][j - 2] + 1)
    }
    return rows[a.length][b.length]
}

/** "2023", or "2023 to 2025". Null when nobody knows. */
fun years(kind: CarKind?) = kind?.takeIf { it.firstYear > 0 }?.run { if (firstYear == lastYear) "$firstYear" else "$firstYear to $lastYear" }
