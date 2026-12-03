package com.openminis.app.tools.vision

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class VisionPathScopeTest {
    @get:Rule val temp = TemporaryFolder()
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Expected scope rejection") } catch (_: IllegalArgumentException) { }
    }
    private fun scope(id: String = "session_A", resolver: ((String) -> File?)? = null): VisionPathScope =
        VisionPathScope(temp.root, id, resolver ?: { File(temp.root, "minis-sessions/$id/${it.removePrefix("/var/minis/")}") })
    private fun image(id: String = "session_A", path: String = "workspace/a.png"): File =
        File(temp.root, "minis-sessions/$id/$path").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1)) }

    @Test fun resolvesOnlyOwningSessionWhenSameLinuxPathExistsElsewhere() {
        val a = image()
        val b = image("session_B")
        b.writeBytes(byteArrayOf(2))
        assertEquals(a.canonicalFile, scope().input("/var/minis/workspace/a.png").second)
        rejects { scope(resolver = { b }).input("/var/minis/workspace/a.png") }
    }

    @Test fun missingSessionResolutionNeverFallsBackToGlobalFile() {
        image("session_B")
        var calls = 0
        rejects { scope(resolver = { calls++; null }).input("/var/minis/workspace/a.png") }
        assertEquals(1, calls)
    }

    @Test fun allFourPrivateMountsAreAllowed() {
        for (mount in listOf("workspace", "attachments", "offloads", "browser")) {
            val expected = image(path = "$mount/a.png")
            assertEquals(expected.canonicalFile, scope().input("/var/minis/$mount/a.png").second)
        }
    }

    @Test fun percentDecodedUnicodeSpacesAndLiteralPlusArePreserved() {
        val expected = image(path = "attachments/图 +.png")
        assertEquals(expected.canonicalFile, scope().input("minis://attachments/%E5%9B%BE%20+.png").second)
    }

    @Test fun traversalForeignRootsMalformedUrlsAndUnscopedPathsAreRejected() {
        val forbidden = listOf("/etc/passwd", "/var/minis/shared/a.png", "/var/minis/memory/a.png",
            "/var/minis/workspace/../attachments/a.png", "/var/minis/workspace/./a.png",
            "/var/minis/workspace//a.png", "/var/minis/workspace", "/var/minis/workspace/",
            "workspace/a.png", "https://example.org/a.png", "file:///tmp/a.png",
            "minis://workspace/%2e%2e/attachments/a.png", "minis://workspace/%2Fetc/passwd",
            "minis://workspace/a.png?secret=1", "minis://workspace/a.png#fragment",
            "minis://workspace/%00a.png", "minis://workspace/%5ca.png",
            "/var/minis/workspace/a\u0000.png", "/var/minis/workspace/a\\b.png")
        forbidden.forEach { raw -> rejects { scope().linuxPath(raw) } }
    }

    @Test fun sessionIdsCannotEscapeHostSessionDirectory() {
        for (id in listOf("", ".", "..", "../session_B", "/tmp/evil", "a/b", "a\\b", "a".repeat(129)))
            rejects { scope(id) }
    }

    @Test fun canonicalPrefixSiblingIsNotInsideSession() {
        val b = image("session_A_evil")
        rejects { scope(resolver = { b }).input("/var/minis/workspace/a.png") }
    }

    @Test fun inputFileAndDirectorySymlinksAreRejectedEvenInsideSameSession() {
        val original = image(path = "attachments/a.png")
        val workspace = File(temp.root, "minis-sessions/session_A/workspace").apply { mkdirs() }
        Files.createSymbolicLink(File(workspace, "link.png").toPath(), original.toPath())
        rejects { scope().input("/var/minis/workspace/link.png") }
        Files.createSymbolicLink(File(workspace, "linked").toPath(), original.parentFile!!.toPath())
        rejects { scope().input("/var/minis/workspace/linked/a.png") }
    }

    @Test fun sessionRootSymlinkToOtherSessionIsRejected() {
        image("session_B")
        Files.createSymbolicLink(File(temp.root, "minis-sessions/session_A").toPath(),
            File(temp.root, "minis-sessions/session_B").toPath())
        rejects { scope().input("/var/minis/workspace/a.png") }
    }

    @Test fun artifactsAlwaysUseSessionWorkspaceAndRejectSymlinkDirectory() {
        val dir = scope().artifactDirectory()
        assertEquals(File(temp.root, "minis-sessions/session_A/workspace/vision-artifacts").canonicalFile, dir)
        dir.delete()
        val other = File(temp.root, "elsewhere").apply { mkdirs() }
        Files.createSymbolicLink(dir.toPath(), other.toPath())
        rejects { scope().artifactDirectory() }
    }

    @Test fun artifactCountAndByteQuotaPreventUnboundedAccumulation() {
        val dir = scope().artifactDirectory()
        repeat(256) { File(dir, "$it.json").writeText("{}") }
        rejects { scope().artifactDirectory() }
        dir.listFiles()!!.forEach { it.delete() }
        java.io.RandomAccessFile(File(dir, "large.png"), "rw").use { it.setLength(128L * 1024 * 1024) }
        rejects { scope().artifactDirectory() }
    }

    @Test fun applicationRootAliasIsAllowedButSessionSymlinksAreNot() {
        val real = temp.newFolder("real-files")
        val alias = File(temp.root, "files-alias")
        Files.createSymbolicLink(alias.toPath(), real.toPath())
        val expected = File(real, "minis-sessions/session_A/workspace/a.png").apply {
            parentFile!!.mkdirs(); writeBytes(byteArrayOf(1))
        }
        val scoped = VisionPathScope(alias, "session_A") { File(alias, "minis-sessions/session_A/${it.removePrefix("/var/minis/")}") }
        assertEquals(expected.canonicalFile, scoped.input("/var/minis/workspace/a.png").second)
        assertTrue(scoped.artifactDirectory().isDirectory)
    }

    @Test fun emptyDirectoriesMissingAndOversizedFilesRejected() {
        val file = image()
        file.writeBytes(byteArrayOf())
        rejects { scope().input("/var/minis/workspace/a.png") }
        file.delete()
        rejects { scope().input("/var/minis/workspace/a.png") }
        file.mkdirs()
        rejects { scope().input("/var/minis/workspace/a.png") }
        file.delete()
        java.io.RandomAccessFile(file, "rw").use { it.setLength(VisionImageCore.MAX_FILE_BYTES + 1) }
        rejects { scope().input("/var/minis/workspace/a.png") }
    }
}
