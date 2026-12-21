package com.minico.service

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class BackupFile(
    val path: Path,
    val time: Instant,
    val size: Long,
)

/**
 * The backup directory. A file gets its final name only after it was validated, so every file with
 * such a name is a good backup. The time in the name is when the backup started, in Asia/Seoul.
 */
class BackupFiles(
    location: String,
) {
    private val dir: Path = Path.of(location).toAbsolutePath().normalize()

    /**
     * Good backups of [source], newest first. Files from the future do not count as recent. An
     * unreadable directory counts as empty, so that a backup is due and reports what is wrong.
     */
    fun list(
        source: BackupSource,
        now: Instant,
    ): List<BackupFile> =
        try {
            matching(finalName(source))
                .mapNotNull { (path, match) ->
                    val time =
                        runCatching {
                            LocalDateTime
                                .parse(
                                    match.groupValues[1],
                                    TIME,
                                ).atZone(ZONE)
                                .toInstant()
                        }.getOrNull()
                    if (time == null || time > now) null else BackupFile(path, time, Files.size(path))
                }.filter { it.size > 0 }
                .sortedByDescending { it.time }
        } catch (_: java.io.IOException) {
            emptyList()
        }

    /** Runs [action] unless another process is already writing backups here. */
    fun withLock(action: () -> Unit): Boolean {
        prepare()
        val file = dir.resolve(".lock")
        if (!Files.exists(file, NOFOLLOW_LINKS)) Files.createFile(file, OWNER_FILE)
        FileChannel.open(file, WRITE, NOFOLLOW_LINKS).use { channel ->
            val lock =
                try {
                    channel.tryLock()
                } catch (_: java.nio.channels.OverlappingFileLockException) {
                    null
                }
            if (lock == null) return false
            action()
            return true
        }
    }

    fun store(
        source: BackupSource,
        time: Instant,
    ) {
        removePartials(source)
        val target = dir.resolve("${source.name}-${TIME.format(time.atZone(ZONE))}.${source.extension}")
        val partial = dir.resolve("${target.fileName}.part")
        try {
            Files.createFile(partial, OWNER_FILE)
            source.dump(partial)
            source.validate(partial)
            FileChannel.open(partial, READ, WRITE).use { it.force(true) }
            // Guards the good files: an atomic move would silently replace an existing one.
            if (Files.exists(target, NOFOLLOW_LINKS)) throw BackupException("Backup file already exists")
            Files.move(partial, target, ATOMIC_MOVE)
        } finally {
            runCatching { removePartials(source) }
        }
    }

    /** Call only after a successful [store]. */
    fun removeExpired(
        source: BackupSource,
        now: Instant,
    ) = list(source, now).drop(1).filter { it.time < now - RETENTION }.forEach { Files.delete(it.path) }

    private fun prepare() {
        if (generateSequence(dir) { it.parent }.any { Files.exists(it.resolve(".git")) }) {
            throw BackupException("Backup directory is inside a Git repository")
        }
        if (!Files.exists(dir, NOFOLLOW_LINKS)) Files.createDirectories(dir, OWNER_DIR)
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) throw BackupException("Backup directory is not a directory")
        if (Files.getOwner(dir).name != System.getProperty("user.name") ||
            PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)) != "rwx------"
        ) {
            throw BackupException("Backup directory must belong to this user with mode 0700")
        }
    }

    private fun removePartials(source: BackupSource) =
        matching(Regex(finalName(source).pattern + "\\.part(-journal|-wal|-shm)?")).forEach { Files.delete(it.first) }

    private fun finalName(source: BackupSource) =
        Regex("${Regex.escape(source.name)}-(\\d{8}-\\d{6})\\.${Regex.escape(source.extension)}")

    private fun matching(name: Regex): List<Pair<Path, MatchResult>> =
        Files.list(dir).use { paths ->
            paths
                .toList()
                .filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .mapNotNull { path -> name.matchEntire(path.fileName.toString())?.let { path to it } }
        }

    companion object {
        val ZONE: ZoneId = ZoneId.of("Asia/Seoul")
        val RETENTION: Duration = Duration.ofDays(30)
        private val TIME = DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss")
        private val OWNER_FILE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        private val OWNER_DIR = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
    }
}
