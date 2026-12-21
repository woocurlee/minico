package com.minico.service

import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal object Processes {
    data class Listener(
        val pid: Long?,
        val command: String,
    ) {
        override fun toString() = if (pid == null) command else "PID $pid ($command)"
    }

    /** Who accepts connections on [port]. Clients that are merely connected to it are not included. */
    fun listeners(port: Int): List<Listener> {
        val found = mutableListOf<Listener>()
        var pid: Long? = null
        lsof("-nP", "-iTCP:$port", "-sTCP:LISTEN", "-Fpc").forEach { line ->
            if (line.startsWith("p")) pid = line.drop(1).toLongOrNull()
            if (line.startsWith("c")) found += Listener(pid, line.drop(1))
        }
        // lsof does not show processes of other users.
        if (found.isEmpty() && accepts(port)) found += Listener(null, "a process of another user")
        return found
    }

    fun isAlive(pid: Long) = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    fun isSameOrDescendant(
        pid: Long,
        ancestor: Long,
    ) = generateSequence(ProcessHandle.of(pid).orElse(null)) { it.parent().orElse(null) }.any { it.pid() == ancestor }

    /** PIDs get reused, so a stored one is only trusted if the process runs in the service's directory. */
    fun runsIn(
        pid: Long,
        dir: String,
    ): Boolean {
        val cwd =
            lsof("-a", "-p", "$pid", "-d", "cwd", "-Fn").firstOrNull { it.startsWith("n") }?.drop(1) ?: return false
        return File(cwd).canonicalFile == File(dir).canonicalFile
    }

    fun tree(pid: Long): List<ProcessHandle> =
        ProcessHandle
            .of(pid)
            .map { root ->
                listOf(root) + root.descendants().toList()
            }.orElse(emptyList())

    /** SIGTERM first, SIGKILL for whatever is left after [seconds]. */
    fun terminate(
        handles: List<ProcessHandle>,
        seconds: Long,
    ) {
        handles.forEach { it.destroy() }
        if (awaitExit(handles, seconds)) return
        handles.filter { it.isAlive }.forEach { it.destroyForcibly() }
        check(awaitExit(handles, 5)) { "프로세스가 종료되지 않습니다: PID ${handles.filter { it.isAlive }.map { it.pid() }}" }
    }

    private fun awaitExit(
        handles: List<ProcessHandle>,
        seconds: Long,
    ): Boolean =
        try {
            CompletableFuture.allOf(*handles.map { it.onExit() }.toTypedArray()).get(seconds, TimeUnit.SECONDS)
            true
        } catch (_: java.util.concurrent.TimeoutException) {
            false
        }

    private fun accepts(port: Int) =
        listOf("127.0.0.1", "::1").any { address ->
            runCatching {
                Socket().use { it.connect(InetSocketAddress(InetAddress.getByName(address), port), 500) }
            }.isSuccess
        }

    private fun lsof(vararg args: String): List<String> {
        val process =
            ProcessBuilder("/usr/sbin/lsof", *args)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        return process.inputStream
            .bufferedReader()
            .readLines()
            .also { process.waitFor() }
    }
}

/** Polls until [condition] holds. Returns false after [millis]. */
internal fun waitUntil(
    millis: Long,
    every: Long = 100,
    condition: () -> Boolean,
): Boolean {
    val deadline = System.nanoTime() + millis * 1_000_000
    while (!condition()) {
        if (System.nanoTime() >= deadline) return false
        Thread.sleep(every)
    }
    return true
}
