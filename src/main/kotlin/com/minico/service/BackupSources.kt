package com.minico.service

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread
import org.bson.RawBsonDocument
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteConnection

/** The message is logged, stored, shown and sent, so it must never contain command output. */
class BackupException(
    message: String,
) : Exception(message)

/** A database to back up. [dump] fills an existing empty file; both functions throw on any doubt. */
interface BackupSource {
    val name: String
    val extension: String

    fun dump(file: Path)

    fun validate(file: Path)
}

/** Dumps every database of a MongoDB container with the mongodump inside it. */
class MongoBackup(
    override val name: String,
    private val container: String,
    private val docker: String,
    private val timeout: Duration,
) : BackupSource {
    override val extension = "archive.gz"

    override fun dump(file: Path) {
        val process =
            try {
                ProcessBuilder(
                    docker,
                    "exec",
                    container,
                    "bash",
                    "-c",
                    SCRIPT,
                    "minico-backup",
                    timeout.toSeconds().toString(),
                ).redirectOutput(file.toFile())
                    .start()
            } catch (_: java.io.IOException) {
                throw BackupException("Docker command cannot be started")
            }
        var errors = ""
        val reader =
            thread(isDaemon = true, name = "backup-stderr") {
                runCatching {
                    process.errorStream.use {
                        errors = String(it.readNBytes(8192))
                        it.transferTo(java.io.OutputStream.nullOutputStream())
                    }
                }
            }
        try {
            process.outputStream.close()
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) throw BackupException("Dump timed out")
        } finally {
            // Also reached on shutdown. The dump inside the container has its own time limit.
            val children = process.descendants().toList()
            process.destroyForcibly()
            children.forEach { it.destroyForcibly() }
        }
        reader.join(2000)
        when (val code = process.exitValue()) {
            0 -> return
            75 -> throw BackupException("Another dump is still running in the container")
            124, 137 -> throw BackupException("Dump timed out")
            else -> throw BackupException(
                KNOWN_ERRORS.entries.firstOrNull { it.key in errors.lowercase() }?.value
                    ?: "Dump failed with exit code $code",
            )
        }
    }

    override fun validate(file: Path) {
        if (Files.size(file) == 0L) throw BackupException("Dump is empty")
        val documents =
            try {
                GZIPInputStream(Files.newInputStream(file)).use(::readArchive)
            } catch (e: BackupException) {
                throw e
            } catch (_: Exception) {
                throw BackupException("Dump is not a complete MongoDB archive")
            }
        if ((documents[name] ?: 0) == 0L) throw BackupException("Dump contains no data for database $name")
    }

    /**
     * Reads the whole archive and returns the number of documents per database.
     * Layout: magic number, then blocks that end with -1. The first block lists the collections.
     * Each other block holds documents of one collection, and one with EOF marks its end.
     */
    private fun readArchive(stream: InputStream): Map<String, Long> {
        val input = DataInputStream(BufferedInputStream(stream, 1 shl 16))
        if (Integer.reverseBytes(input.readInt()) !=
            MAGIC
        ) {
            throw BackupException("Dump is not a complete MongoDB archive")
        }
        document(input) ?: throw EOFException()
        val unfinished =
            generateSequence { document(input) }
                .map(::RawBsonDocument)
                .filter { it.getString("type", null)?.value != "view" } // views have no data
                .map { it.getString("db").value to it.getString("collection").value }
                .toMutableSet()
        val documents = mutableMapOf<String, Long>()
        while (true) {
            input.mark(1)
            if (input.read() == -1) break
            input.reset()
            val header = RawBsonDocument(document(input) ?: throw EOFException())
            val db = header.getString("db").value
            val collection = header.getString("collection").value
            documents.merge(db, generateSequence { document(input) }.count().toLong(), Long::plus)
            if (header.getBoolean("EOF").value) {
                unfinished.remove(db to collection)
                unfinished.remove(db to collection.removePrefix("system.buckets.")) // time series
            }
        }
        if (unfinished.isNotEmpty()) throw EOFException()
        return documents
    }

    /** One BSON document, or null at the end of a block. */
    private fun document(input: DataInputStream): ByteArray? {
        val size = Integer.reverseBytes(input.readInt())
        if (size == -1) return null
        if (size !in 5..MAX_DOCUMENT) throw EOFException()
        val bytes =
            ByteBuffer
                .allocate(size)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(size)
                .array()
        input.readFully(bytes, 4, size - 4)
        if (bytes.last() != 0.toByte()) throw EOFException()
        return bytes
    }

    private companion object {
        const val MAGIC = 0x8199e26d.toInt()
        const val MAX_DOCUMENT = 17 * 1024 * 1024

        /**
         * Credentials come from the container's environment and reach mongodump through a pipe, so they
         * are in no argument list and no file. The lock on /tmp covers a dump left by a killed minico.
         */
        val SCRIPT =
            """
            export LC_ALL=C
            exec 9</tmp && flock -n 9 || exit 75
            encode() {
              local i n
              for ((i = 0; i < ${'$'}{#1}; i++)); do printf -v n %d "'${'$'}{1:i:1}"; printf %%%02X ${'$'}((n & 255)); done
            }
            exec timeout -k 5 "${'$'}1" mongodump --archive --gzip --config=<(
              printf 'uri: "mongodb://%s:%s@127.0.0.1:27017/?authSource=admin"\n' \
                "${'$'}(encode "${'$'}MONGO_INITDB_ROOT_USERNAME")" "${'$'}(encode "${'$'}MONGO_INITDB_ROOT_PASSWORD")")
            """.trimIndent()

        val KNOWN_ERRORS =
            mapOf(
                "cannot connect to the docker daemon" to "Docker is not running",
                "failed to connect to the docker api" to "Docker is not running",
                "no such container" to "Database container does not exist",
                "is not running" to "Database container is not running",
                "authentication failed" to "Database login failed",
                "no space left" to "Disk is full",
            )
    }
}

/** Copies a live SQLite file with SQLite's online backup, which sees only committed data. */
class SqliteBackup(
    override val name: String,
    private val source: String,
) : BackupSource {
    override val extension = "db"

    override fun dump(file: Path) {
        if (!Files.isRegularFile(Path.of(source))) throw BackupException("SQLite file does not exist")
        val result = open(source).use { it.database.backup("main", file.toString(), null) }
        if (result != 0) throw BackupException("SQLite backup failed with code $result")
    }

    override fun validate(file: Path) {
        if (Files.size(file) == 0L) throw BackupException("Dump is empty")
        // "immutable" keeps SQLite from creating files next to the backup.
        open("file:$file?immutable=1").use { connection ->
            fun query(sql: String) =
                connection.createStatement().use { statement ->
                    statement.executeQuery(sql).use {
                        it.next()
                        it.getString(1)
                    }
                }
            if (query("PRAGMA integrity_check") != "ok") throw BackupException("SQLite integrity check failed")
            if (query("SELECT count(*) FROM sqlite_master WHERE type='table'") == "0") {
                throw BackupException("SQLite backup has no tables")
            }
        }
    }

    private fun open(path: String) =
        SQLiteConfig().apply { setReadOnly(true) }.createConnection("jdbc:sqlite:$path") as SQLiteConnection
}
