package com.minico.service

import com.minico.config.MinicoProperties
import com.minico.domain.ManagedService
import org.springframework.stereotype.Component
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions

/**
 * One LaunchAgent per service. The plist exists exactly while the service is supposed to run, because
 * launchd starts everything in the agents directory at login, with or without minico.
 */
@Component
class ServiceJobs(private val props: MinicoProperties, private val launchctl: Launchctl = SystemLaunchctl()) {
    private val agents get() = File(props.launchd.agentsDir).absoluteFile

    fun label(svc: ManagedService) = props.launchd.labelPrefix + svc.name

    fun plist(svc: ManagedService) = File(agents, "${label(svc)}.plist")

    fun find(svc: ManagedService): JobState? = if (NAME.matches(svc.name)) launchctl.find(label(svc)) else null

    /** Everything that can be checked while the service still runs. */
    fun validate(svc: ManagedService) {
        require(NAME.matches(svc.name)) { "'${svc.name}' cannot be used in a launchd label" }
        require(File(svc.workingDir).isDirectory) { "Working directory ${svc.workingDir} does not exist" }
        svc.envFile?.takeIf { it.isNotBlank() }?.let { require(File(it).canRead()) { "Env file $it is not readable" } }
        check(File(PERL).canExecute()) { "$PERL is missing" }
        render(svc)
    }

    /** Throws unless the service still runs after two seconds. The job is gone again if it does not. */
    fun start(svc: ManagedService): JobState {
        validate(svc)
        check(find(svc) == null) { "launchd job ${label(svc)} is already loaded" }
        write(svc)
        try {
            launchctl.bootstrap(plist(svc))
            // Catches what fails at once: a missing JAR, a bad command, an unreadable env file.
            var job: JobState? = null
            waitUntil(2000) { job = find(svc); job.let { it == null || it.runs > 1 || it.lastExit != null } }
            return checkNotNull(job?.takeIf { it.pid != null && it.runs == 1 && it.lastExit == null }) {
                "Service '${svc.name}' exited immediately after start (${job?.lastExit ?: "not loaded"}) — check logs"
            }
        } catch (e: Exception) {
            runCatching { stop(svc) }.onFailure { e.addSuppressed(it) }
            throw e
        }
    }

    /** Returns once the job is unloaded and its processes are gone. Does nothing if it is not loaded. */
    fun stop(svc: ManagedService) {
        // First the file, so that a login during the stop does not bring the service back.
        removePlist(svc)
        val job = find(svc) ?: return
        val processes = job.pid?.let(Processes::tree).orEmpty()
        launchctl.bootout(label(svc))
        val limit = (props.launchd.exitTimeout.seconds + 10) * 1000
        check(waitUntil(limit) { find(svc) == null }) { "launchd did not stop ${label(svc)}" }
        // launchd ends the process group. A child that left the group has to be ended here.
        processes.filter { it.isAlive }.takeIf { it.isNotEmpty() }?.let { Processes.terminate(it, 5) }
    }

    fun removePlist(svc: ManagedService) {
        if (NAME.matches(svc.name)) Files.deleteIfExists(plist(svc).toPath())
    }

    fun write(svc: ManagedService) {
        File(props.logDir, svc.name).mkdirs()
        Files.createDirectories(agents.toPath())
        // launchd reads *.plist only, so it never sees the unfinished file.
        val temp = Files.createTempFile(agents.toPath(), ".minico-", ".tmp",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        try {
            Files.writeString(temp, render(svc))
            FileChannel.open(temp, WRITE).use { it.force(true) }
            Files.move(temp, plist(svc).toPath(), ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    internal fun render(svc: ManagedService): String {
        val log = File(props.logDir, "${svc.name}/${svc.name}.log").absoluteFile.normalize().path
        val envFile = svc.envFile?.takeIf { it.isNotBlank() }?.let { File(it).absolutePath }.orEmpty()
        // The old method passes minico's environment on, which is where java and node are found.
        val environment = INHERITED.mapNotNull { name -> System.getenv(name)?.let { name to it } }.toMap()
        return plistXml(linkedMapOf(
            "Label" to label(svc),
            "ProgramArguments" to listOf(PERL, "-e", LOADER, envFile, svc.command()),
            "WorkingDirectory" to File(svc.workingDir).absolutePath,
            "EnvironmentVariables" to environment,
            "StandardOutPath" to log,
            "StandardErrorPath" to log,
            "RunAtLoad" to true,
            "KeepAlive" to true,
            "ThrottleInterval" to props.launchd.restartThrottle.seconds,
            "ExitTimeOut" to props.launchd.exitTimeout.seconds,
            // launchd's default is 256. Children of minico's JVM get 10240.
            "SoftResourceLimits" to mapOf("NumberOfFiles" to 10240L),
        ))
    }

    companion object {
        private const val PERL = "/usr/bin/perl"
        private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
        private val INHERITED = listOf("PATH", "JAVA_HOME", "LANG", "LC_ALL")

        private val LOADER = ServiceJobs::class.java.getResource("/service-loader.pl")!!.readText()

        private fun plistXml(root: Map<String, Any>) = buildString {
            append("""<?xml version="1.0" encoding="UTF-8"?>""" + "\n")
            append("""<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">""" + "\n")
            append("""<plist version="1.0">""" + "\n")
            element(root)
            append("</plist>\n")
        }

        private fun StringBuilder.element(value: Any?) {
            when (value) {
                is Map<*, *> -> {
                    append("<dict>\n")
                    value.forEach { (key, item) -> append("<key>${escape(key as String)}</key>"); element(item) }
                    append("</dict>\n")
                }
                is List<*> -> { append("<array>\n"); value.forEach { element(it) }; append("</array>\n") }
                is Boolean -> append("<$value/>\n")
                is Long -> append("<integer>$value</integer>\n")
                else -> append("<string>${escape(value as String)}</string>\n")
            }
        }

        private fun escape(text: String): String {
            require(text.none { it < ' ' && it !in "\t\n" || it == '\uFFFE' || it == '\uFFFF' }) {
                "Control characters are not allowed in service settings"
            }
            return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        }
    }
}

internal fun ManagedService.command() = jarPath?.let { startCommand.replace("{jar_path}", it) } ?: startCommand

/** The env file format of both start methods: the first `=` separates, one pair of quotes is removed. */
internal fun parseEnv(file: File): Map<String, String> = file.readLines()
    .filter { it.contains("=") && !it.startsWith("#") }
    .associate { line ->
        val (k, v) = line.split("=", limit = 2)
        k.trim() to unquote(v.trim())
    }

private fun unquote(value: String): String {
    val quoted = value.length >= 2 && value.first() == value.last() && value.first() in "\"'"
    return if (quoted) value.substring(1, value.length - 1) else value
}
