package yabrp.server.files

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import yabrp.server.chargers.fileJson
import java.io.IOException
import java.time.Duration
import java.time.Instant

private const val MAX_LIST_BYTES = 1_000_000

/** A yabrp data server: the shared one or your own. It is asked for whole countries, so it never learns a position. */
class SharedFiles(client: HttpClient, address: String) {
    /** It has no reason to send anybody elsewhere, and elsewhere could be inside of the home network. */
    private val client = client.config { followRedirects = false }
    private val url = address.trimEnd('/')

    /** The file of [country]. Gives back the [known] one when the server has the same. Trusts nothing that comes. */
    suspend fun file(kind: FileKind, country: String, known: ByteArray? = null): Made {
        val list = fileJson.decodeFromString<FileList>(get("files.json", MAX_LIST_BYTES).decodeToString())
        check(list.format == LIST_FORMAT) { "$url has format ${list.format}, this version reads $LIST_FORMAT" }
        val same = list.files.filter { it.kind == kind.name }
        val entry = checkNotNull(same.find { it.country == country }) { "$url has no ${kind.name} for $country. It has ${same.joinToString { it.country }}" }
        val asOf = runCatching { Instant.parse(entry.asOf) }.getOrNull()
        // An hour, because the clocks of two servers differ.
        check(asOf != null && asOf < Instant.now() + Duration.ofHours(1)) { "$url names an impossible time for $country" }
        check(entry.size <= kind.maxBytes) { "The file ${kind.name} of $country is too large" }
        val bytes = known?.takeIf { sha256(it) == entry.sha256 } ?: get("${kind.name}/$country.json.gz", entry.size)
        check(bytes.size == entry.size) { "The file ${kind.name} of $country does not have the size that the list names" }
        check(sha256(bytes) == entry.sha256) { "The file ${kind.name} of $country has a wrong checksum" }
        check(kind.about(bytes, country).count == entry.count) { "The file ${kind.name} of $country does not have the ${entry.count} entries that the list names" }
        return Made(bytes, asOf)
    }

    /** Reads at most one byte more than [limit], so a wrong server cannot fill the memory. */
    private suspend fun get(path: String, limit: Int): ByteArray = try {
        client.prepareGet("$url/v1/$path").execute { reply ->
            check(reply.status.isSuccess()) { "$url answered with HTTP status ${reply.status.value}" }
            reply.bodyAsChannel().readBuffer(limit + 1L).readByteArray()
        }
    } catch (e: IOException) {
        throw IllegalStateException("$url did not answer, or stopped halfway", e)
    }
}
