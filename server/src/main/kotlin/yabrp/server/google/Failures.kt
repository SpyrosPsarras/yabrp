package yabrp.server.google

import kotlinx.coroutines.CancellationException
import yabrp.server.planner.SourceException

/** Design 8.6 has no code for a source that is down or answers nonsense. Blaming the key or the quota would mislead. */
const val SOURCE_UNAVAILABLE = "SOURCE_UNAVAILABLE"

/**
 * Turns any failure of [block] into a [SourceException].
 * It leaves out the cause, because HTTP errors carry the URL, with the Google key or the places of a trip in it.
 */
internal suspend fun <T> orFail(source: String, code: String = SOURCE_UNAVAILABLE, block: suspend () -> T): T =
    try {
        block()
    } catch (e: SourceException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw SourceException(code, "$source did not give a usable answer (${e::class.simpleName})")
    }

/** The same error for the log, with its kind and place in the code. Its message can hold an address, a position or a key. */
internal fun Throwable.withoutMessage(): Throwable = Exception(javaClass.name, cause?.withoutMessage()).also { it.stackTrace = stackTrace }
