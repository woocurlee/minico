package com.minico.service

import com.sun.security.auth.module.UnixSystem
import java.io.File
import java.util.concurrent.TimeUnit
import org.springframework.stereotype.Component

/** What launchd reports about a loaded job. [runs] counts every start since the job was loaded. */
data class JobState(
    val pid: Long?,
    val runs: Int,
    val lastExit: String?,
)

interface Launchctl {
    /** Null only if launchd positively says that the job is not loaded. Any other failure throws. */
    fun find(label: String): JobState?

    fun bootstrap(plist: File)

    /** Asks launchd to stop and unload the job. May return before the process has exited. */
    fun bootout(label: String)
}

@Component
class SystemLaunchctl : Launchctl {
    private val domain by lazy { "gui/${UnixSystem().uid}" }

    override fun find(label: String): JobState? {
        val (exit, output) = run("print", "$domain/$label")
        if (exit == NOT_FOUND) return null
        check(exit == 0) { "launchctl print failed ($exit): ${output.trim()}" }
        return parse(output)
    }

    override fun bootstrap(plist: File) {
        val (exit, output) = run("bootstrap", domain, plist.path)
        check(exit == 0) { "launchctl bootstrap failed ($exit): ${output.lineSequence().first()}" }
    }

    override fun bootout(label: String) {
        val (exit, output) = run("bootout", "$domain/$label")
        check(exit in setOf(0, NO_SUCH_PROCESS, IN_PROGRESS, NOT_FOUND)) {
            "launchctl bootout failed ($exit): ${output.trim()}"
        }
    }

    private fun run(vararg args: String): Pair<Int, String> {
        val process = ProcessBuilder("/bin/launchctl", *args).redirectErrorStream(true).start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("launchctl ${args.first()} timed out")
        }
        return process.exitValue() to output
    }

    companion object {
        private const val NO_SUCH_PROCESS = 3
        private const val IN_PROGRESS = 36
        private const val NOT_FOUND = 113

        /** Only the job's own fields, which are indented by one tab; nested blocks go deeper. */
        internal fun parse(output: String): JobState {
            val fields =
                output
                    .lineSequence()
                    .filter { it.startsWith("\t") && !it.startsWith("\t\t") && " = " in it }
                    .associate { it.trim().substringBefore(" = ") to it.substringAfter(" = ").trim() }
            val exit =
                fields["last terminating signal"]?.let { "signal $it" }
                    ?: fields["last exit code"]?.takeUnless { it.startsWith("(never") }?.let { "exit code $it" }
            return JobState(
                fields["pid"]?.toLongOrNull(),
                checkNotNull(fields["runs"]?.toIntOrNull()) { "launchctl print has an unknown format" },
                exit,
            )
        }
    }
}
