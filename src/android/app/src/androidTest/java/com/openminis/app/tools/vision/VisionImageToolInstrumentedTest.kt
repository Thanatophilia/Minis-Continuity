package com.openminis.app.tools.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openminis.app.tools.VisionImageTool
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Actual Android BitmapFactory/PNG pipeline. No model, shell boot or network. */
@RunWith(AndroidJUnit4::class)
class VisionImageToolInstrumentedTest {
    private lateinit var context: Context
    private lateinit var session: String
    private lateinit var root: File

    @Before fun setup() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        session = "vision_test_" + UUID.randomUUID().toString()
        root = File(context.filesDir, "minis-sessions/$session").apply { mkdirs() }
    }
    @After fun cleanup() { root.deleteRecursively() }

    private fun png(name: String, w: Int, h: Int, pixels: IntArray): File {
        val file = File(root, "workspace/$name").apply { parentFile!!.mkdirs() }
        val image = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        try { file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { image.recycle() }
        return file
    }
    private fun run(name: String, args: JSONObject) = VisionImageTool.execute(name, args.toString(), session, context)
    private fun crop(path: String = "/var/minis/workspace/a.png") = JSONObject()
        .put("path", path).put("x", 1).put("y", 1).put("width", 2).put("height", 2)

    @Test fun cropPreservesOriginalPixelsAndReturnsPathsNotImageBytes() {
        val pixels = IntArray(16) { 0xff000000.toInt() or (it * 0x010101) }
        png("a.png", 4, 4, pixels)
        val result = run("vision_crop", crop())
        assertTrue(result.output, result.success)
        assertNull(result.imageData)
        assertEquals("image/png", result.imageMimeType)
        val data = JSONObject(result.output)
        assertEquals(1, data.getJSONObject("mapping").getInt("origin_x"))
        assertEquals(1.0, data.getJSONObject("mapping").getDouble("scale_x"), 0.0)
        assertTrue(File(result.imageFilePath!!).canonicalPath.startsWith(File(root, "workspace/vision-artifacts").canonicalPath + "/"))
        val image = BitmapFactory.decodeFile(result.imageFilePath)
        try {
            assertEquals(2, image.width)
            assertEquals(pixels[5], image.getPixel(0, 0))
            assertEquals(pixels[10], image.getPixel(1, 1))
        } finally { image.recycle() }
        val json = File(root, data.getString("metadata_path").removePrefix("/var/minis/"))
        assertEquals(data.toString(), JSONObject(json.readText()).toString())
        val second = run("vision_crop", crop())
        assertTrue(second.success)
        assertNotEquals(result.imageFilePath, second.imageFilePath)
    }

    @Test fun pixelDiffProducesExactRatioAndHeatmap() {
        val a = IntArray(4) { 0xff000000.toInt() }
        val b = a.copyOf().apply { this[3] = 0xffff0000.toInt() }
        png("a.png", 2, 2, a)
        png("b.png", 2, 2, b)
        val result = run("vision_pixel_diff", JSONObject().put("path_a", "/var/minis/workspace/a.png")
            .put("path_b", "/var/minis/workspace/b.png").put("grid", 2))
        assertTrue(result.output, result.success)
        assertNull(result.imageData)
        val data = JSONObject(result.output)
        assertEquals(1, data.getInt("changed_pixels"))
        assertEquals(0.25, data.getDouble("diff_ratio"), 0.0)
        assertEquals(1, data.getJSONArray("worst_regions").getJSONObject(0).getInt("x"))
        val heat = BitmapFactory.decodeFile(result.imageFilePath)
        try {
            assertEquals(0xffff0000.toInt(), heat.getPixel(1, 1))
            assertEquals(0xff000000.toInt(), heat.getPixel(0, 0))
        } finally { heat.recycle() }
    }

    @Test fun invalidArgumentsUnequalSizesAndCorruptFilesProduceNoArtifacts() {
        png("a.png", 4, 4, IntArray(16))
        png("b.png", 1, 1, IntArray(1))
        val bad = listOf(crop().put("width", 0), crop().put("x", Int.MAX_VALUE),
            crop().put("x", 1.2), crop().put("zoom", "2"), crop().put("zoom", 9),
            crop().put("unknown", true), crop().put("height", JSONObject.NULL),
            crop("/var/minis/workspace/../workspace/a.png"))
        bad.forEach { assertFalse(run("vision_crop", it).success) }
        assertFalse(run("vision_pixel_diff", JSONObject().put("path_a", "/var/minis/workspace/a.png")
            .put("path_b", "/var/minis/workspace/b.png")).success)
        File(root, "workspace/bad.png").writeText("not an image")
        assertFalse(run("vision_crop", crop("/var/minis/workspace/bad.png")).success)
        assertFalse(File(root, "workspace/vision-artifacts").exists())
    }

    @Test fun interruptedOperationPropagatesWithoutArtifacts() {
        png("a.png", 4, 4, IntArray(16))
        Thread.currentThread().interrupt()
        try {
            run("vision_crop", crop())
            fail("Interrupt swallowed")
        } catch (_: InterruptedException) {
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
        assertFalse(File(root, "workspace/vision-artifacts").exists())
    }

    @Test fun exclusiveArtifactWriteNeverClobbersExistingFile() {
        val scope = VisionPathScope(context.filesDir, session) { File(root, it.removePrefix("/var/minis/")) }
        val file = File(scope.artifactDirectory(), "existing.json").apply { writeText("keep") }
        try {
            VisionBitmapIO.write(file, scope, 100) { it.write("replace".toByteArray()) }
            fail("Exclusive create ignored")
        } catch (_: android.system.ErrnoException) { }
        assertEquals("keep", file.readText())
    }

    @Test fun boundedWriterRemovesPartialOutput() {
        val scope = VisionPathScope(context.filesDir, session) { File(root, it.removePrefix("/var/minis/")) }
        val dir = scope.artifactDirectory()
        val file = File(dir, "bounded.json")
        try {
            VisionBitmapIO.write(file, scope, 2) { it.write(ByteArray(3)) }
            fail("Byte cap ignored")
        } catch (_: IllegalArgumentException) { }
        assertFalse(file.exists())
    }
}
