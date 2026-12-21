package com.minico.service

import com.minico.domain.BuildTool
import com.minico.domain.ManagedService
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

/**
 * The files of one service's current and previous version.
 *
 * A JAR is a version by itself. A Next.js build is not: `next start` also needs the matching node_modules,
 * package.json, next.config and public files. Its copies therefore hold node_modules and the Git commit, too,
 * in [RUNTIME] inside the copied `.next`, so that they can only be replaced together.
 */
internal class ReleaseFiles(
    svc: ManagedService,
    releases: String,
) {
    private val npm = svc.buildTool == BuildTool.NPM
    private val work = File(svc.workingDir).absoluteFile
    private val dir = File(releases, svc.name)
    val previous = File(dir, if (npm) "previous_build" else "previous.jar")
    private val fixedJar =
        Regex("""(?:^|\s)-jar\s+(?:"([^"]+)"|'([^']+)'|(\S+))""")
            .find(svc.startCommand)
            ?.groupValues
            ?.drop(1)
            ?.firstOrNull { it.endsWith(".jar") }
    val live = if (npm) File(work, ".next") else (fixedJar ?: svc.jarPath)?.let { work.resolve(it) }
    private val snapshot = File(dir, ".current")
    private val displaced = File(dir, ".displaced")

    /** A version to go back to is set aside. */
    val captured get() = snapshot.exists()

    /** What could not be put back, although the rest was. */
    var warning: String? = null
        private set

    fun isComplete(file: File) = !npm || File(file, RUNTIME).exists()

    fun valid(file: File) =
        if (npm) {
            file.isDirectory && !file.listFiles().isNullOrEmpty()
        } else {
            file.isFile && file.length() > 0
        }

    fun capture() {
        require(live?.canonicalFile != previous.canonicalFile) { "실행 파일과 백업 경로가 같습니다" }
        Files.createDirectories(dir.toPath())
        if (displaced.exists() && !previous.exists()) move(displaced, previous)
        check(delete(displaced)) { "$displaced 을(를) 지우지 못했습니다" }
        // Left by a restore that failed, so it is still the last version that worked.
        if (snapshot.exists()) return
        // Left by a copy that was cut off.
        listOfNotNull(dir, live?.parentFile)
            .flatMap {
                it.listFiles().orEmpty().filter { file ->
                    file.name.startsWith(TEMP)
                }
            }.forEach { delete(it) }
        if (live != null && live.exists()) {
            require(valid(live)) { "현재 버전의 파일이 올바르지 않습니다: $live" }
            replace(live, snapshot) { if (npm) addRuntime(it) }
            // The build may write into the live JAR. The running process keeps the file it has open.
            if (!npm) replace(snapshot, live)
        }
    }

    fun restore() {
        if (snapshot.exists()) {
            activate(snapshot, requireNotNull(live))
        } else if (live != null) {
            check(delete(live)) { "$live 을(를) 지우지 못했습니다" }
        }
    }

    fun discard() {
        delete(snapshot)
    }

    fun install(built: File): File {
        require(valid(built)) { "빌드 결과물이 올바르지 않습니다: $built" }
        val target = live ?: File(work, "build/libs/${built.name}")
        if (target.canonicalFile != built.canonicalFile) activate(built, target)
        return target
    }

    fun commit(
        target: File,
        recordSuccess: () -> Unit,
    ) {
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
        delete(displaced)
    }

    private fun identical(
        a: File,
        b: File,
    ): Boolean {
        if (!npm) return Files.mismatch(a.toPath(), b.toPath()) == -1L
        val id = File(a, "BUILD_ID").takeIf { it.isFile }?.readText()?.trim()
        if (!id.isNullOrEmpty() && File(b, "BUILD_ID").isFile) return id == File(b, "BUILD_ID").readText().trim()

        fun files(root: File) =
            root
                .walk()
                .onFail { _, error -> throw error }
                .filter { it.isFile }
                .map { it.relativeTo(root) }
                .filterNot { it.startsWith(RUNTIME) }
                .toSet()
        val paths = files(a)
        return paths == files(b) && paths.all { Files.mismatch(a.resolve(it).toPath(), b.resolve(it).toPath()) == -1L }
    }

    private fun activate(
        source: File,
        target: File,
    ) {
        warning = null
        replace(source, target)
        if (npm) takeRuntime(target)
    }

    private fun addRuntime(build: File) {
        val runtime = File(build, RUNTIME).also { delete(it) }
        check(runtime.mkdir())
        val modules = File(work, MODULES)
        if (modules.exists()) copy(modules, File(runtime, MODULES))
        git("rev-parse", "HEAD")?.let { File(runtime, "commit").writeText(it) }
    }

    private fun takeRuntime(build: File) {
        val runtime = File(build, RUNTIME).takeIf { it.exists() } ?: return
        val modules = File(runtime, MODULES)
        if (modules.exists()) {
            val current = File(work, MODULES)
            if (current.exists()) move(current, File(runtime, "replaced"))
            move(modules, current)
        }
        File(runtime, "commit").takeIf { it.exists() }?.readText()?.let(::checkOut)
        delete(runtime)
    }

    /** Moves the branch back, so the next pull is a normal fast-forward. Never overwrites local changes. */
    private fun checkOut(commit: String) {
        if (git("rev-parse", "HEAD") == commit) return
        // npm install may have rewritten the lock file. The pull would have failed on an older change to it.
        if (git("diff", "--quiet", commit, "HEAD", "--", LOCK) == null) git("checkout", "HEAD", "--", LOCK)
        if (git("reset", "--keep", commit) ==
            null
        ) {
            warning = "소스 파일은 커밋 ${commit.take(7)}(으)로 되돌리지 못했습니다 (로컬 변경 사항 확인 필요)."
        }
    }

    /** Null if the command fails. */
    private fun git(vararg args: String) = run("git", *args).let { (exit, output) -> output.takeIf { exit == 0 } }

    private fun move(
        from: File,
        to: File,
    ) {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE)
    }

    // Finish copying on the destination filesystem before moving anything out of the way.
    private fun replace(
        source: File,
        target: File,
        complete: (File) -> Unit = {},
    ) {
        Files.createDirectories(target.parentFile.toPath())
        val temp = Files.createTempDirectory(target.parentFile.toPath(), TEMP).toFile()
        val staged = File(temp, "new")
        val old = File(temp, "old")
        try {
            copy(source, staged)
            complete(staged)
            if (target.exists()) move(target, old)
            try {
                move(staged, target)
            } catch (e: Exception) {
                if (old.exists()) move(old, target)
                throw e
            }
            delete(old)
        } finally {
            if (!old.exists()) delete(temp)
        }
    }

    // Kotlin's recursive functions follow symbolic links, which node_modules is full of. On APFS, cp -c clones.
    private fun copy(
        from: File,
        to: File,
    ) = run("/bin/cp", "-cRHp", from.absolutePath, to.absolutePath).let { (exit, output) ->
        check(exit == 0) { "파일을 복사하지 못했습니다: ${output.lineSequence().first()}" }
    }

    private fun delete(file: File) = run("/bin/rm", "-rf", file.absolutePath).first == 0

    private fun run(vararg args: String): Pair<Int, String> {
        val process = ProcessBuilder(*args).directory(work.takeIf { it.isDirectory }).redirectErrorStream(true).start()
        val output =
            process.inputStream
                .bufferedReader()
                .readText()
                .trim()
        return process.waitFor() to output
    }

    private companion object {
        const val RUNTIME = ".minico-runtime"
        const val MODULES = "node_modules"
        const val LOCK = "package-lock.json"
        const val TEMP = ".release-"
    }
}
