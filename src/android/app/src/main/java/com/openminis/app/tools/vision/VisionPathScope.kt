package com.openminis.app.tools.vision

import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files

/** Fail-closed: only the four session-private mounts, never the global bind map. */
internal class VisionPathScope(
    private val filesDir: File,
    val sessionId: String,
    private val resolve: (String) -> File?,
) {
    init {
        require(sessionId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid session id" }
    }

    private val mounts = setOf("workspace", "attachments", "browser", "offloads")
    private val base: File get() = File(filesDir, "minis-sessions/$sessionId")

    fun linuxPath(raw: String): String {
        require(raw.length in 1..4096 && raw.none { it.code < 32 || it == '\\' }) { "Invalid image path" }
        val path = if (raw.startsWith("minis://")) {
            val uri = URI(raw)
            require(uri.rawQuery == null && uri.rawFragment == null && uri.rawUserInfo == null && uri.port == -1) {
                "Image URLs cannot contain query, fragment, user info or port"
            }
            "/var/minis/" + URLDecoder.decode(raw.removePrefix("minis://").replace("+", "%2B"), "UTF-8")
        } else raw
        require(path.startsWith("/var/minis/") && path.none { it.code < 32 || it == '\\' }) { "Use a session-private Minis path" }
        val parts = path.removePrefix("/var/minis/").split('/')
        require(parts.size >= 2 && parts.first() in mounts && parts.none { it.isEmpty() || it == "." || it == ".." }) {
            "Only files in session workspace, attachments, browser or offloads are allowed; traversal is forbidden"
        }
        return path
    }

    private fun noSymlinks(file: File) {
        val root = filesDir.canonicalFile.toPath()
        val lexicalRoot = filesDir.absoluteFile.toPath().normalize()
        val lexicalTarget = file.absoluteFile.toPath().normalize()
        // Android may alias /data/data and /data/user/0 above filesDir. Trust only
        // that application-root alias, never canonicalize away session symlinks.
        val target = if (lexicalTarget.startsWith(lexicalRoot)) root.resolve(lexicalRoot.relativize(lexicalTarget))
            else lexicalTarget
        require(target.startsWith(root)) { "Path escapes application files directory" }
        var current = root
        for (part in root.relativize(target)) {
            current = current.resolve(part)
            require(!Files.isSymbolicLink(current)) { "Symbolic links are not allowed for local vision files" }
        }
    }

    private fun checked(path: String): File {
        val relative = path.removePrefix("/var/minis/")
        val expected = File(base, relative)
        noSymlinks(expected)
        val resolved = resolve(path) ?: throw IllegalArgumentException("Session image path cannot be resolved")
        noSymlinks(resolved)
        require(resolved.canonicalFile == expected.canonicalFile) { "Resolved image path is outside the owning session" }
        return expected.canonicalFile
    }

    fun input(raw: String): Pair<String, File> {
        val path = linuxPath(raw)
        val file = checked(path)
        require(file.isFile && file.canRead()) { "Image file is missing or not a regular readable file" }
        require(file.length() in 1..VisionImageCore.MAX_FILE_BYTES) { "Image file must be 1..${VisionImageCore.MAX_FILE_BYTES} bytes" }
        return path to file
    }

    fun artifactDirectory(): File {
        val dir = checked("/var/minis/workspace/vision-artifacts")
        require(dir.isDirectory || dir.mkdirs()) { "Cannot create session vision artifacts directory" }
        noSymlinks(dir)
        require(dir.isDirectory) { "Invalid artifacts directory" }
        var count = 0
        var bytes = 0L
        Files.newDirectoryStream(dir.toPath()).use { children ->
            for (child in children) {
                require(!Files.isSymbolicLink(child) && Files.isRegularFile(child)) { "Unexpected entry in artifacts directory" }
                count++
                bytes += Files.size(child)
                require(count <= 254 && bytes <= 128L * 1024 * 1024 - VisionImageCore.MAX_OUTPUT_BYTES - 64 * 1024) {
                    "Session vision artifacts quota reached; remove old artifacts first"
                }
            }
        }
        return dir
    }

    fun recheck(file: File) {
        noSymlinks(file)
        require(file.canonicalFile.toPath().startsWith(base.canonicalFile.toPath())) { "Path escaped owning session" }
    }
}
