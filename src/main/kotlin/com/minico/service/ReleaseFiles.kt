package com.minico.service

import com.minico.domain.BuildTool
import com.minico.domain.ManagedService
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

internal class ReleaseFiles(svc: ManagedService, releases: String) {
    private val npm = svc.buildTool == BuildTool.NPM
    private val work = File(svc.workingDir).absoluteFile
    private val dir = File(releases, svc.name)
    val previous = File(dir, if (npm) "previous_build" else "previous.jar")
    private val fixedJar = Regex("""(?:^|\s)-jar\s+(?:"([^"]+)"|'([^']+)'|(\S+))""")
        .find(svc.startCommand)?.groupValues?.drop(1)?.firstOrNull { it.endsWith(".jar") }
    val live = if (npm) File(work, ".next") else (fixedJar ?: svc.jarPath)?.let { work.resolve(it) }
    private val snapshot = File(dir, ".current")
    private val displaced = File(dir, ".displaced")

    fun valid(file: File) = if (npm) file.isDirectory && !file.listFiles().isNullOrEmpty()
        else file.isFile && file.length() > 0

    fun capture() {
        require(live?.canonicalFile != previous.canonicalFile) { "Live and backup paths overlap" }
        Files.createDirectories(dir.toPath())
        if (displaced.exists() && !previous.exists()) move(displaced, previous)
        check(displaced.deleteRecursively())
        check(!snapshot.exists()) { "Unrecovered release at $snapshot" }
        if (live != null && live.exists()) {
            require(valid(live)) { "Invalid current release at $live" }
            replace(live, snapshot)
        }
    }

    fun restore() {
        if (snapshot.exists()) replace(snapshot, requireNotNull(live))
        else if (live != null) check(live.deleteRecursively())
    }

    fun discard() { snapshot.deleteRecursively() }

    fun install(built: File): File {
        require(valid(built)) { "Invalid release at $built" }
        val target = live ?: File(work, "build/libs/${built.name}")
        if (target.canonicalFile != built.canonicalFile) replace(built, target)
        return target
    }

    fun commit(target: File, recordSuccess: () -> Unit) {
        if (!snapshot.exists() || identical(snapshot, target)) return recordSuccess()
        if (previous.exists()) move(previous, displaced)
        try {
            move(snapshot, previous)
            try {
                recordSuccess()
            } catch (e: Exception) {
                move(previous, snapshot)
                throw e
            }
        } catch (e: Exception) {
            if (displaced.exists()) move(displaced, previous)
            throw e
        }
        displaced.deleteRecursively()
    }

    private fun identical(a: File, b: File): Boolean {
        if (!npm) return Files.mismatch(a.toPath(), b.toPath()) == -1L
        val id = File(a, "BUILD_ID").takeIf { it.isFile }?.readText()?.trim()
        if (!id.isNullOrEmpty() && File(b, "BUILD_ID").isFile) return id == File(b, "BUILD_ID").readText().trim()
        fun files(root: File) = root.walk().onFail { _, error -> throw error }
            .filter { it.isFile }.map { it.relativeTo(root) }.toSet()
        val paths = files(a)
        return paths == files(b) && paths.all { Files.mismatch(a.resolve(it).toPath(), b.resolve(it).toPath()) == -1L }
    }

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE)
    }

    // Finish copying on the destination filesystem before moving anything out of the way.
    private fun replace(source: File, target: File) {
        Files.createDirectories(target.parentFile.toPath())
        val temp = Files.createTempDirectory(target.parentFile.toPath(), ".release-").toFile()
        val staged = File(temp, "new")
        val old = File(temp, "old")
        try {
            check(source.copyRecursively(staged))
            if (target.exists()) move(target, old)
            try {
                move(staged, target)
            } catch (e: Exception) {
                if (old.exists()) move(old, target)
                throw e
            }
            old.deleteRecursively()
        } finally {
            if (!old.exists()) temp.deleteRecursively()
        }
    }
}
