package yabrp.server.chargers

import io.ktor.client.HttpClient
import java.nio.file.Path

/** What an importer may use. With [forSharing] it leaves out records whose licence does not clearly allow passing them on. */
class Access(val client: HttpClient, val env: Map<String, String>, val dataDir: Path, val forSharing: Boolean)

class Source(
    /** Also the first part of every charger ID. */
    val name: String,
    /** The setting that holds the key. Null when the source needs none. */
    val keySetting: String?,
    /** Null for every country. */
    val countries: Set<String>?,
    val licence: String,
    val licenceUrl: String,
    val credit: String,
    val importer: (access: Access, key: String) -> ChargerImporter,
)

/** The address of the project's shared data server. YABRP_DATA_URL replaces it. */
// shortcut: it has no address yet, so a country without an own key comes from the open sources. With one here, it comes from there.
val SHARED_DATA_SERVER: String? = null

private const val CC_BY = "https://creativecommons.org/licenses/by/4.0/"

/**
 * Every charger source, best first. To add one, write a [ChargerImporter] and add it here. Then a yabrp server uses it
 * with its own key, and the data server serves it. Add only sources whose licence allows passing the data on.
 */
val sources = listOf(
    Source("nobil", "YABRP_NOBIL_KEY", nobilCountries.keys, "CC BY 4.0", CC_BY, NOBIL_CREDIT) { access, key ->
        NobilImporter(access.client, key)
    },
    Source("bnetza", null, setOf("DE"), "CC BY 4.0", CC_BY, BNETZA_CREDIT) { access, _ -> BundesnetzagenturImporter(access.client) },
    Source("ndw", null, setOf("NL"), "CC0 1.0", "https://creativecommons.org/publicdomain/zero/1.0/", NDW_CREDIT) { access, _ ->
        NdwImporter(access.client)
    },
    Source("irve", null, setOf("FR"), "Licence Ouverte", "https://www.etalab.gouv.fr/licence-ouverte-open-licence", IRVE_CREDIT) { access, _ ->
        IrveImporter(access.client)
    },
    Source("fintraffic", null, setOf("FI"), "CC BY 4.0", CC_BY, FINTRAFFIC_CREDIT) { access, _ -> FinlandImporter(access.client) },
    Source("vialietuva", null, setOf("LT"), "CC BY 4.0", CC_BY, VIALIETUVA_CREDIT) { access, _ -> LithuaniaImporter(access.client) },
    Source("ocm", "YABRP_OCM_KEY", null, "CC BY 4.0, or the licence named at the station", CC_BY, "Open Charge Map") { access, key ->
        OcmImporter(access.client, key, access.forSharing)
    },
    Source("osm", null, null, "ODbL 1.0", "https://opendatacommons.org/licenses/odbl/1-0/", OSM_CREDIT) { access, _ ->
        OsmImporter(access.client, overpassUrl(access.env), access.dataDir.resolve("charger-cache"))
    },
)

/** Its terms allow use by apps without a key. It has Europe only. */
internal fun overpassUrl(env: Map<String, String>) = env.setting("YABRP_OVERPASS_URL") ?: "https://ovp.dresel.systems/api/interpreter"

/** The best source with a key for [country]. Null when there is none. */
fun keyedSource(country: String, env: Map<String, String>): Source? = sources.find {
    it.keySetting != null && env.setting(it.keySetting) != null && (it.countries == null || country in it.countries)
}

/** The best source for [country] that works with the keys that are there. OpenStreetMap has every country. */
fun bestSource(country: String, env: Map<String, String>): Source = sources.first {
    (it.keySetting == null || env.setting(it.keySetting) != null) && (it.countries == null || country in it.countries)
}

fun Source.open(access: Access) = importer(access, keySetting?.let(access.env::setting).orEmpty())

internal fun Map<String, String>.setting(name: String) = this[name]?.trim()?.ifEmpty { null }
