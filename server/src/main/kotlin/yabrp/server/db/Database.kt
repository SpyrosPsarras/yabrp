package yabrp.server.db

import org.sqlite.SQLiteConfig
import java.nio.file.Path
import java.sql.Connection
import kotlin.io.path.deleteIfExists
import kotlin.io.path.moveTo

/** The main SQLite file. Queries are plain SQL, in the package of the feature that owns the table. */
class Database(file: Path) {
    private val url = "jdbc:sqlite:$file"
    private val reading = SQLiteConfig().apply {
        enforceForeignKeys(true)
        busyTimeout = 5_000
    }
    private val writing = SQLiteConfig().apply {
        enforceForeignKeys(true)
        // Take the write lock at the start, so a read followed by a write cannot fail halfway with SQLITE_BUSY.
        setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE)
        // Somebody who reads does not hold up who writes. The file remembers it. It needs a disk of this computer, not a network share.
        setJournalMode(SQLiteConfig.JournalMode.WAL)
        busyTimeout = 5_000
    }

    /** Commits when [block] returns. Rolls back when it throws. Blocks the thread, so call it on `Dispatchers.IO`. */
    fun <T> transaction(block: (Connection) -> T): T = run(writing, block)

    /** For queries only. Takes no write lock, so many can run next to each other. Blocks the thread too. */
    fun <T> read(block: (Connection) -> T): T = run(reading, block)

    /** A whole copy in one file, also while the server writes. */
    fun copyTo(file: Path) {
        val part = file.resolveSibling("${file.fileName}.part").apply { deleteIfExists() }
        reading.createConnection(url).use { connection ->
            connection.prepareStatement("VACUUM INTO ?").use {
                it.setString(1, "$part")
                it.executeUpdate()
            }
        }
        part.moveTo(file, overwrite = true)
    }

    private fun <T> run(config: SQLiteConfig, block: (Connection) -> T): T =
        config.createConnection(url).use { connection ->
            connection.autoCommit = false
            // Without the commit, closing the connection rolls back.
            block(connection).also { connection.commit() }
        }
}
