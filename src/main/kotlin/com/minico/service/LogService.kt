package com.minico.service

import com.minico.config.MinicoProperties
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

data class LogEntry(
    val line: String,
    val level: String,
    val timestamp: String?,
)

@Service
class LogService(
    private val props: MinicoProperties,
) {
    private val tailExecutors = ConcurrentHashMap<String, java.util.concurrent.ExecutorService>()
    private val LOG_PATTERN =
        Regex("""(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}) \[.+?] (ERROR|WARN|INFO|DEBUG|TRACE) .* - (.*)""")
    private val ANSI_ESCAPE = Regex("""\[[0-9;]*m""")

    fun getLogDir(serviceName: String) = child(File(props.logDir), serviceName)

    /** Names come from the URL, so they must not lead outside the log directory. */
    private fun child(
        dir: File,
        name: String,
    ): File {
        if (name.isBlank() || name == "." || name == ".." || name.any { it == '/' || it == '\\' || it == '\u0000' }) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        }
        return File(dir, name)
    }

    fun listLogFiles(serviceName: String): List<String> {
        val dir = getLogDir(serviceName)
        return if (dir.exists()) dir.list()?.sorted() ?: emptyList() else emptyList()
    }

    fun readLogs(
        serviceName: String,
        level: String? = null,
        keyword: String? = null,
        lines: Int = 200,
        fileName: String? = null,
    ): List<LogEntry> {
        val logFile =
            if (fileName != null) {
                child(getLogDir(serviceName), fileName)
            } else {
                File(getLogDir(serviceName), "$serviceName.log")
            }
        if (!logFile.exists()) return emptyList()

        val allLines = logFile.readLines().map { stripAnsi(it) }
        val filtered =
            allLines
                .filter { line -> level == null || extractLevel(line) == level }
                .filter { line -> keyword == null || line.contains(keyword, ignoreCase = true) }
                .takeLast(lines)

        return filtered.map { line ->
            val match = LOG_PATTERN.find(line)
            LogEntry(
                line = line,
                level = match?.groupValues?.get(2) ?: extractLevel(line),
                timestamp = match?.groupValues?.get(1),
            )
        }
    }

    /** Streams until the client leaves or [allowed], checked every two seconds, turns false. */
    fun tailLog(
        serviceName: String,
        emitter: SseEmitter,
        allowed: () -> Boolean,
    ) {
        val logDir = getLogDir(serviceName)
        val key = "${serviceName}_${System.currentTimeMillis()}"
        val executor = Executors.newSingleThreadExecutor()
        tailExecutors[key] = executor

        executor.execute {
            try {
                val logFile = File(logDir, "$serviceName.log")
                if (!logFile.exists()) {
                    logFile.parentFile.mkdirs()
                    logFile.createNewFile()
                }
                val raf = RandomAccessFile(logFile, "r")
                raf.seek(maxOf(0L, logFile.length() - 50_000L))

                var nextCheck = System.nanoTime()
                while (!Thread.currentThread().isInterrupted) {
                    if (System.nanoTime() - nextCheck >= 0) {
                        if (!allowed()) break
                        nextCheck = System.nanoTime() + 2_000_000_000L
                    }
                    val line = raf.readLine()
                    if (line != null) {
                        emitter.send(
                            SseEmitter
                                .event()
                                .name("log")
                                .data(stripAnsi(line))
                                .build(),
                        )
                    } else {
                        Thread.sleep(300)
                        // re-check if file was rotated
                        val currentLength = logFile.length()
                        if (raf.filePointer > currentLength) {
                            raf.seek(0)
                        }
                    }
                }
                raf.close()
                emitter.complete()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                emitter.completeWithError(e)
            } finally {
                tailExecutors.remove(key)
            }
        }

        emitter.onCompletion {
            executor.shutdownNow()
            tailExecutors.remove(key)
        }
        emitter.onTimeout {
            executor.shutdownNow()
            tailExecutors.remove(key)
        }
        emitter.onError {
            executor.shutdownNow()
            tailExecutors.remove(key)
        }
    }

    private fun stripAnsi(line: String) = ANSI_ESCAPE.replace(line, "")

    private fun extractLevel(line: String): String =
        when {
            line.contains(" ERROR ") -> "ERROR"
            line.contains(" WARN ") -> "WARN"
            line.contains(" INFO ") -> "INFO"
            line.contains(" DEBUG ") -> "DEBUG"
            line.contains(" TRACE ") -> "TRACE"
            else -> "INFO"
        }

    fun cleanOldLogs() {
        val cutoff =
            java.time.LocalDate
                .now()
                .minusDays(props.logRetentionDays.toLong())
        File(props.logDir)
            .walkTopDown()
            .filter { it.isFile && it.extension == "log" }
            .filter { file ->
                // match files like service.2025-05-09.log
                val datePart = file.nameWithoutExtension.substringAfterLast(".")
                try {
                    java.time.LocalDate
                        .parse(datePart)
                        .isBefore(cutoff)
                } catch (_: Exception) {
                    false
                }
            }.forEach { it.delete() }
    }
}
