package com.minico.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.minico.config.MinicoProperties
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import org.bson.BsonBoolean
import org.bson.BsonDocument
import org.bson.BsonString
import org.bson.RawBsonDocument
import org.bson.codecs.BsonDocumentCodec
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator

/** Uses a fake docker command and temporary files only. Alerts are recorded instead of sent. */
class BackupServiceTest {
    @TempDir lateinit var temp: Path
    private val db = SingleConnectionDataSource("jdbc:sqlite::memory:", true)
    private val jdbc = JdbcTemplate(db)
    private val sent = CopyOnWriteArrayList<String>()
    private val services = mutableListOf<BackupService>()
    private val alerts =
        MinicoProperties().let { off ->
            object : MonitoringAlerts(MonitoringSlack(off, jacksonObjectMapper()), MonitoringEmail(off)) {
                override fun send(message: String) {
                    sent += message
                }
            }
        }
    private val dir get() = temp.resolve("private/backups")
    private val dump get() = temp.resolve("dump")
    private val calls get() =
        temp
            .resolve("calls")
            .takeIf { it.exists() }
            ?.readLines()
            ?.size ?: 0
    private var now = at("2026-12-19T09:00")

    private fun at(local: String): Instant = LocalDateTime.parse(local).atZone(BackupFiles.ZONE).toInstant()

    @BeforeEach
    fun prepare() {
        ResourceDatabasePopulator(ClassPathResource("schema.sql")).execute(db)
        dump.writeBytes(gzip(archive()))
        docker("cat '$dump'")
    }

    @AfterEach
    fun cleanUp() {
        services.forEach { it.close() }
        alerts.close()
        db.destroy()
    }

    private fun docker(script: String) {
        val file = temp.resolve("docker")
        file.writeText("#!/bin/bash\necho \"\$*\" | tr '\\n' ' ' >> '$temp/calls'\necho >> '$temp/calls'\n$script\n")
        file.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
    }

    private fun service(configure: MinicoProperties.BackupProps.() -> Unit = {}): BackupService {
        val props =
            MinicoProperties().apply {
                backup.enabled = true
                backup.dir = dir.toString()
                backup.timeout = Duration.ofSeconds(20)
                backup.dockerCommand = temp.resolve("docker").toString()
                backup.mongoContainer = "fake"
                backup.mongoDatabase = "bookview"
                backup.configure()
            }
        return BackupService(props, jdbc, alerts).also {
            it.clock =
                object : Clock() {
                    override fun instant() = now

                    override fun getZone() = BackupFiles.ZONE

                    override fun withZone(zone: java.time.ZoneId) = this
                }
            services += it
        }
    }

    /** One scheduler tick, and the end of the run it may have started. */
    private fun BackupService.tickAndWait() {
        tick()
        awaitIdle()
    }

    private fun BackupService.awaitIdle() {
        val field = BackupService::class.java.getDeclaredField("runningSince").apply { isAccessible = true }
        await { field.get(this) == null }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (!condition()) {
            assertTrue(System.nanoTime() < deadline, "timed out")
            Thread.sleep(10)
        }
    }

    private fun names() =
        if (dir.exists()) {
            dir
                .listDirectoryEntries()
                .map {
                    it.name
                }.filter { it != ".lock" }
                .sorted()
        } else {
            emptyList()
        }

    private fun BackupService.only() = overview().backups.single()

    private fun put(name: String) =
        dir
            .createDirectories(
                PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------"),
                ),
            ).resolve(name)
            .also { it.writeText("old") }

    @Test
    fun successIsPrivateAndReported() {
        val service = service()
        assertEquals("PENDING", service.only().state)
        service.tickAndWait()
        assertEquals(listOf("bookview-20261219-090000.archive.gz"), names())
        assertArrayEquals(dump.readBytes(), dir.resolve(names().single()).readBytes())
        assertEquals("rwx------", PosixFilePermissions.toString(dir.getPosixFilePermissions()))
        for (file in dir.listDirectoryEntries()) {
            assertEquals(
                "rw-------",
                PosixFilePermissions.toString(file.getPosixFilePermissions()),
            )
        }
        assertEquals(BackupStatus("bookview", "OK", now.toEpochMilli(), dump.fileSize(), null), service.only())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun runsOnceADayAndCatchesUp() {
        val service = service()
        service.tickAndWait()
        service.tickAndWait()
        now = at("2026-12-20T03:29")
        service.tickAndWait()
        assertEquals(1, calls)
        now = at("2026-12-20T03:30")
        service.tickAndWait()
        service.tickAndWait()
        assertEquals(2, calls)
        // Down for three days: one backup right after startup, and no overdue alert before it.
        now = at("2026-12-23T14:00")
        val restarted = service()
        restarted.tickAndWait()
        assertEquals(3, calls)
        now = at("2026-12-23T15:00")
        service().tickAndWait()
        assertEquals(3, calls)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun disabledDoesNothing() {
        val service = service { enabled = false }
        service.tickAndWait()
        assertEquals(0, calls)
        assertFalse(dir.exists())
        assertEquals(BackupOverview(false, emptyList()), service.overview())
    }

    @Test
    fun failureAlertsOnceAcrossRestartsAndThenRecovers() {
        val good = put("bookview-20261218-033000.archive.gz")
        val old = put("bookview-20261001-033000.archive.gz")
        docker("cat '$dump'; echo 'Error: No such container: secret-text' >&2; exit 1")
        service().run {
            tickAndWait()
            tickAndWait()
            assertEquals(1, calls, "retried too early")
            now += Duration.ofHours(1)
            tickAndWait()
            assertEquals(2, calls)
            assertEquals("FAILED", only().state)
            assertEquals("Database container does not exist", only().reason)
            assertEquals(at("2026-12-18T03:30").toEpochMilli(), only().lastSuccessAt)
        }
        now += Duration.ofHours(30)
        val restarted = service()
        restarted.tickAndWait()
        restarted.tickAndWait()
        assertEquals(listOf("minico: bookview backup FAILED — Database container does not exist"), sent)
        assertEquals(listOf(old.name, good.name), names())

        docker("cat '$dump'")
        now += Duration.ofHours(1)
        restarted.tickAndWait()
        now += Duration.ofDays(1)
        restarted.tickAndWait()
        assertEquals(listOf("minico: bookview backup RECOVERED"), sent.drop(1))
        assertEquals("OK", restarted.only().state)
        assertFalse(old.exists())
        assertTrue(good.exists())
    }

    @Test
    fun suspiciousDumpsAreRejected() {
        val whole = archive()
        val bad =
            mapOf(
                "empty" to ByteArray(0),
                "not gzip" to whole,
                "truncated gzip" to gzip(whole).let { it.copyOf(it.size - 5) },
                "half gzip" to gzip(whole).let { it.copyOf(it.size / 2) },
                "corrupt gzip" to gzip(whole).also { it[it.size - 6] = (it[it.size - 6] + 1).toByte() },
                "empty gzip" to gzip(ByteArray(0)),
                "other content" to gzip("no archive, just some text".toByteArray()),
                "truncated archive" to gzip(whole.copyOf(whole.size - 10)),
                "collection without end" to gzip(archive(finished = false)),
                "other database" to gzip(archive(database = "other")),
                "no documents" to gzip(archive(documents = 0)),
            )
        val service = service()
        for ((label, bytes) in bad) {
            dump.writeBytes(bytes)
            service.tickAndWait()
            assertEquals("FAILED", service.only().state, label)
            assertEquals(emptyList<String>(), names(), label)
            now += Duration.ofHours(1)
        }
        assertEquals(bad.size, calls)
        assertEquals(1, sent.size)
    }

    @Test
    fun hangingDumpTimesOutWithoutBlockingTheScheduler() {
        docker("sleep 60 & echo \$! > '$temp/child'; wait")
        val service = service { timeout = Duration.ofSeconds(2) }
        val start = System.nanoTime()
        service.tick()
        repeat(5) { service.tick() }
        assertTrue(Duration.ofNanos(System.nanoTime() - start) < Duration.ofSeconds(1))
        service.awaitIdle()
        assertEquals(1, calls, "two backups at once")
        assertEquals("Dump timed out", service.only().reason)
        assertEquals(emptyList<String>(), names())
        val child =
            temp
                .resolve("child")
                .readText()
                .trim()
                .toLong()
        await { ProcessHandle.of(child).map { !it.isAlive }.orElse(true) }
    }

    @Test
    fun overdueIsReportedEvenWhileARunHangs() {
        put("bookview-20261218-033000.archive.gz")
        docker("sleep 60")
        val service = service()
        now = at("2026-12-19T05:20")
        service.tick()
        assertTrue(sent.isEmpty())
        now = at("2026-12-19T05:29")
        repeat(3) { service.tick() }
        assertTrue(sent.isEmpty(), "26 hours have not passed")
        now = at("2026-12-19T05:31")
        repeat(3) { service.tick() }
        assertEquals(listOf("minico: bookview backup FAILED — No good backup for more than 26 hours"), sent)
    }

    @Test
    fun shutdownStopsTheDumpSilently() {
        docker("sleep 60")
        val service = service()
        service.tick()
        await { names().any { it.endsWith(".part") } && calls == 1 }
        service.close()
        assertEquals(emptyList<String>(), names())
        assertTrue(sent.isEmpty())
        assertEquals("PENDING", service.only().state)
    }

    @Test
    fun otherProcessHoldingTheLockPostponesTheRun() {
        put("ignored.txt")
        FileChannel.open(dir.resolve(".lock"), CREATE, WRITE).use { channel ->
            channel.lock().use { service().tickAndWait() }
        }
        assertEquals(0, calls)
        assertTrue(sent.isEmpty())
        service().tickAndWait()
        assertEquals(1, calls)
    }

    @Test
    fun retentionKeepsThirtyDaysAndForeignFiles() {
        now = at("2026-12-31T03:30")
        val kept =
            listOf(
                "bookview-20261201-033000.archive.gz",
                "bookview-20261215-033000.archive.gz",
                "bookview-20261001-033000.archive.gz.bak",
                "bookview-20261001.archive.gz",
                "xbookview-20261001-033000.archive.gz",
                "bookview-20261001-033000.db",
                "tasky-20261001-033000.db",
                "bookview-20261399-033000.archive.gz",
                "notes.txt",
            )
        kept.forEach { put(it) }
        put("bookview-20261201-032959.archive.gz")
        put("bookview-20261001-033000.archive.gz")
        put("bookview-20261230-033000.archive.gz.part")
        val folder = dir.resolve("bookview-20261002-033000.archive.gz").createDirectory()
        val link = dir.resolve("bookview-20261003-033000.archive.gz").createSymbolicLinkPointingTo(temp.resolve("dump"))
        service().tickAndWait()
        assertEquals((kept + folder.name + link.name + "bookview-20261231-033000.archive.gz").sorted(), names())
    }

    @Test
    fun futureFilesDoNotHideAMissingBackup() {
        put("bookview-20300101-033000.archive.gz")
        val service = service()
        service.tickAndWait()
        assertEquals(now.toEpochMilli(), service.only().lastSuccessAt)
        assertEquals(2, names().size)
    }

    @Test
    fun unsafeDirectoriesAreRefused() {
        val open =
            temp.resolve("open").createDirectory(
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-x---")),
            )
        val link = temp.resolve("link").createSymbolicLinkPointingTo(open)
        temp.resolve("repo/.git").createDirectories()
        for (path in listOf(open, link, temp.resolve("repo/backups"))) {
            val service = service { dir = path.toString() }
            service.tickAndWait()
            assertTrue(service.only().reason!!.startsWith("Backup directory"), "$path ${service.only().reason}")
        }
        assertEquals(emptyList<Path>(), open.listDirectoryEntries())
        open.setPosixFilePermissions(emptySet())
        val service = service { dir = open.toString() }
        service.tickAndWait()
        assertEquals("Backup directory must belong to this user with mode 0700", service.only().reason)
        open.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
        assertEquals(0, calls)
    }

    @Test
    fun brokenSettingsDoNotStopMinico() {
        assertTrue(
            service { mongoContainer = "" }
                .apply { tickAndWait() }
                .overview()
                .backups
                .isEmpty(),
        )
        assertTrue(
            service { mongoDatabase = "../x" }
                .apply { tickAndWait() }
                .overview()
                .backups
                .isEmpty(),
        )
        service { dockerCommand = "/missing/docker" }.run {
            tickAndWait()
            assertEquals("Docker command cannot be started", only().reason)
        }
    }

    @Test
    fun sqliteBackupIsConsistentAndIndependentOfMongo() {
        val source = temp.resolve("tasky.db")
        docker("exit 1")
        DriverManager.getConnection("jdbc:sqlite:$source").use { writer ->
            writer.createStatement().use {
                it.execute("PRAGMA journal_mode=WAL")
                it.execute("CREATE TABLE todo(title TEXT)")
                it.execute("INSERT INTO todo VALUES('committed')")
                it.execute("BEGIN IMMEDIATE")
                it.execute("INSERT INTO todo VALUES('open transaction')")
            }
            val service = service { sqlite = mapOf("tasky" to source.toString()) }
            service.tickAndWait()
            assertEquals(listOf("FAILED", "OK"), service.overview().backups.map { it.state })
            assertEquals(listOf("tasky-20261219-090000.db"), names())
            assertEquals(
                "rw-------",
                PosixFilePermissions.toString(dir.resolve(names().single()).getPosixFilePermissions()),
            )
        }
        val copy = Files.copy(dir.resolve(names().single()), temp.resolve("copy.db"))
        DriverManager.getConnection("jdbc:sqlite:$copy").use { connection ->
            connection.createStatement().executeQuery("SELECT group_concat(title) FROM todo").use {
                assertEquals("committed", it.getString(1))
            }
        }
    }

    @Test
    fun unusableSqliteFilesAreRejected() {
        val source = temp.resolve("tasky.db")
        val service =
            service {
                mongoDatabase = ""
                sqlite = mapOf("tasky" to source.toString())
            }
        service.tickAndWait()
        assertEquals("SQLite file does not exist", service.only().reason)
        assertFalse(source.exists(), "the source was created")
        for (content in listOf("", "not a database ".repeat(500))) {
            source.writeText(content)
            now += Duration.ofHours(1)
            service.tickAndWait()
            assertEquals("FAILED", service.only().state)
            assertEquals(emptyList<String>(), names())
        }
        assertEquals(1, sent.size)
    }

    @Test
    fun credentialsStayOutOfArgumentsAndMessages() {
        docker("echo 'cannot log in as root:hunter2' >&2; exit 1")
        val service = service()
        service.tickAndWait()
        assertEquals("Dump failed with exit code 1", service.only().reason)
        val command = temp.resolve("calls").readText()
        assertTrue(command.startsWith("exec fake bash -c "))
        assertFalse("--password" in command || "--username" in command || "--uri" in command)
    }

    private fun gzip(bytes: ByteArray) =
        ByteArrayOutputStream()
            .also { out ->
                GZIPOutputStream(out).use {
                    it.write(bytes)
                }
            }.toByteArray()

    /** Same layout as `mongodump --archive`. */
    private fun archive(
        database: String = "bookview",
        documents: Int = 3,
        finished: Boolean = true,
    ): ByteArray {
        val out = ByteArrayOutputStream()

        fun int(value: Int) =
            out.write(
                ByteBuffer
                    .allocate(4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(value)
                    .array(),
            )

        fun write(vararg fields: Pair<String, Any>) {
            val document = BsonDocument()
            for ((key, value) in fields) {
                document[key] =
                    if (value is Boolean) BsonBoolean(value) else BsonString(value.toString())
            }
            val buffer = RawBsonDocument(document, BsonDocumentCodec()).byteBuffer
            out.write(buffer.array(), buffer.position(), buffer.remaining())
        }
        int(0x8199e26d.toInt())
        write("version" to "0.1")
        write("db" to database, "collection" to "users", "type" to "collection")
        write("db" to database, "collection" to "names", "type" to "view")
        int(-1)
        write("db" to database, "collection" to "users", "EOF" to false)
        repeat(documents) { write("n" to "$it") }
        int(-1)
        if (finished) {
            write("db" to database, "collection" to "users", "EOF" to true)
            int(-1)
        }
        return out.toByteArray()
    }
}
