package com.minico.security

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
import org.slf4j.LoggerFactory

/**
 * A one-line secret that only its owner can access. It is read on every use, so replacing it takes
 * effect at once. Anything wrong with the file yields null, which callers must treat as no access.
 */
class SecretFile(
    private val label: String,
    private val format: Regex,
    private val path: () -> String,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile private var lastProblem: String? = null

    fun read(): String? {
        var value: String? = null
        val problem =
            try {
                val file = Path.of(path())
                when {
                    path().isBlank() -> "is not configured"
                    !Files.exists(file, NOFOLLOW_LINKS) -> "does not exist"
                    !Files.isRegularFile(file, NOFOLLOW_LINKS) -> "is not a regular file"
                    Files.getOwner(file).name != System.getProperty("user.name") -> "belongs to another user"
                    !setOf(OWNER_READ, OWNER_WRITE, OWNER_EXECUTE).containsAll(Files.getPosixFilePermissions(file)) ->
                        "is accessible by other users (needs mode 0600)"
                    Files.size(file) > 1024 -> "is malformed"
                    else -> {
                        value = Files.readString(file).trim().takeIf { format.matches(it) }
                        if (value == null) "is empty or malformed" else null
                    }
                }
            } catch (e: Exception) {
                "cannot be read: ${e.javaClass.simpleName}"
            }
        if (problem != lastProblem) {
            lastProblem = problem
            if (problem != null) {
                log.error("{} file {}, access that needs it is refused", label, problem)
            } else {
                log.info("{} file is usable", label)
            }
        }
        return value
    }
}
