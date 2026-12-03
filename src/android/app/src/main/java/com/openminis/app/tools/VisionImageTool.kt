package com.openminis.app.tools

import android.content.Context
import android.graphics.Bitmap
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.sandbox.PRootKernel
import com.openminis.app.tools.vision.VisionBitmapIO
import com.openminis.app.tools.vision.VisionImageCore as Core
import com.openminis.app.tools.vision.VisionPathScope
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock

/** Native local-only tools. Intentionally does not invoke read_image or a Vision Group. */
object VisionImageTool {
    val names: Set<String> = setOf("vision_crop", "vision_pixel_diff")
    private val operationLock = ReentrantLock()

    fun definitions(): List<AgentToolDefinition> {
        fun param(type: String, description: String) = AgentToolParam(type, description)
        val title = param("string", "Concise user-facing description of this operation")
        return listOf(
            AgentToolDefinition("vision_crop",
                "Crop a local image using ORIGINAL stored raster pixel coordinates (not display/EXIF coordinates). " +
                    "No network/model. Writes a PNG and coordinate-mapping JSON to this session's workspace/vision-artifacts. " +
                    "Only session workspace/attachments/browser/offloads paths or minis:// URLs. Max 4 million decoded/output pixels, edge 8192, input 16 MiB.",
                linkedMapOf(
                    "path" to param("string", "Input image in this session"),
                    "x" to param("integer", "Left edge in original pixels, >= 0"),
                    "y" to param("integer", "Top edge in original pixels, >= 0"),
                    "width" to param("integer", "Crop width in original pixels, > 0"),
                    "height" to param("integer", "Crop height in original pixels, > 0"),
                    "zoom" to param("number", "Output scale 0.125..8, default 1; output dimensions rounded to nearest pixel"),
                    "tool_title" to title,
                ), listOf("path", "x", "y", "width", "height")),
            AgentToolDefinition("vision_pixel_diff",
                "Compare two equal-sized local original rasters, without resize or model/network. " +
                    "A pixel differs when maximum absolute RGBA channel delta is greater than threshold. " +
                    "Writes red-on-black PNG heatmap and JSON with ratio and worst grid regions to session workspace/vision-artifacts. " +
                    "EXIF orientation is not applied. Max 4 million pixels/image, edge 8192, input 16 MiB/image.",
                linkedMapOf(
                    "path_a" to param("string", "First image in session workspace/attachments/browser/offloads"),
                    "path_b" to param("string", "Second image in the same session"),
                    "threshold" to param("integer", "Inclusive channel tolerance 0..255, default 0"),
                    "grid" to param("integer", "Grid divisions per axis 1..16, default 8"),
                    "top_regions" to param("integer", "Maximum changed grid regions reported 1..32, default 8"),
                    "tool_title" to title,
                ), listOf("path_a", "path_b")),
        )
    }

    /** Run on the agent's I/O dispatcher, with the actual owning (non-null) session. */
    fun execute(name: String, argsJson: String, sessionId: String, context: Context): ToolExecutionResult {
        var title = name
        var acquired = false
        val bitmaps = mutableListOf<Bitmap>()
        val artifacts = mutableListOf<File>()
        var completed = false
        return try {
            require(name in names) { "Unknown local vision tool" }
            require(argsJson.length <= 16_384) { "Arguments exceed 16 KiB" }
            val args = JSONObject(argsJson)
            if (args.has("tool_title")) title = string(args, "tool_title").take(200)
            val allowed = if (name == "vision_crop") setOf("path", "x", "y", "width", "height", "zoom", "tool_title")
                else setOf("path_a", "path_b", "threshold", "grid", "top_regions", "tool_title")
            require(args.keys().asSequence().all { it in allowed }) { "Unknown argument" }
            acquired = operationLock.tryLock()
            check(acquired) { "Local vision tools are busy; retry after the current operation finishes" }
            val scope = VisionPathScope(context.filesDir, sessionId) { path ->
                PRootKernel.resolveSessionHostPath(sessionId, path, context)
            }
            val deadline = System.nanoTime() + 30_000_000_000L
            fun checkpoint() {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Local vision operation cancelled")
                check(System.nanoTime() < deadline) { "Local vision operation exceeded 30 seconds" }
            }
            fun decode(path: String): Pair<String, Bitmap> {
                checkpoint()
                val (linux, host) = scope.input(path)
                return linux to VisionBitmapIO.decode(host, scope).also { bitmaps.add(it) }
            }
            val metadata: JSONObject
            val image: Bitmap
            if (name == "vision_crop") {
                val region = Core.Region(integer(args, "x"), integer(args, "y"), integer(args, "width"), integer(args, "height"))
                val zoom = if (args.has("zoom")) number(args, "zoom") else 1.0
                val (path, source) = decode(string(args, "path"))
                val crop = Core.crop(Core.size(source.width, source.height), region, zoom)
                val cut = Bitmap.createBitmap(source, region.x, region.y, region.width, region.height).also { bitmaps.add(it) }
                image = if (cut.width == crop.output.width && cut.height == crop.output.height) cut
                    else Bitmap.createScaledBitmap(cut, crop.output.width, crop.output.height, true).also { bitmaps.add(it) }
                metadata = JSONObject().put("tool", name).put("source", path)
                    .put("original", sizeJson(source.width, source.height)).put("region", regionJson(region))
                    .put("output", sizeJson(image.width, image.height)).put("requested_zoom", zoom)
                    .put("mapping", JSONObject()
                        .put("coordinate_space", "original_stored_raster_edges_no_exif_rotation")
                        .put("origin_x", region.x).put("origin_y", region.y)
                        .put("scale_x", crop.scaleX).put("scale_y", crop.scaleY)
                        .put("edge_formula", "original_x = origin_x + output_x * scale_x; original_y = origin_y + output_y * scale_y")
                        .put("pixel_center_formula", "original_x = origin_x + (output_x + 0.5) * scale_x; original_y = origin_y + (output_y + 0.5) * scale_y"))
            } else {
                val threshold = integer(args, "threshold", 0)
                val grid = integer(args, "grid", 8)
                val top = integer(args, "top_regions", 8)
                require(threshold in 0..255 && grid in 1..Core.MAX_GRID && top in 1..Core.MAX_REGIONS) { "Invalid threshold, grid or top_regions" }
                val (pathA, a) = decode(string(args, "path_a"))
                val (pathB, b) = decode(string(args, "path_b"))
                require(a.width == b.width && a.height == b.height) { "Pixel diff requires equal original image dimensions; no resizing is performed" }
                image = Bitmap.createBitmap(a.width, a.height, Bitmap.Config.ARGB_8888).also { bitmaps.add(it) }
                val diff = Core.diff(Core.size(a.width, a.height), Core.size(b.width, b.height), threshold, grid, top,
                    { y, row -> a.getPixels(row, 0, a.width, 0, y, a.width, 1) },
                    { y, row -> b.getPixels(row, 0, b.width, 0, y, b.width, 1) },
                    { y, row -> image.setPixels(row, 0, image.width, 0, y, image.width, 1) }, ::checkpoint)
                metadata = JSONObject().put("tool", name).put("path_a", pathA).put("path_b", pathB)
                    .put("original", sizeJson(a.width, a.height)).put("threshold", threshold)
                    .put("channels", "RGBA; decoded unpremultiplied 8-bit sRGB values; alpha included")
                    .put("coordinate_space", "original_stored_raster_edges_no_exif_rotation")
                    .put("changed_pixels", diff.changed).put("total_pixels", diff.pixels)
                    .put("diff_ratio", diff.ratio).put("max_channel_delta", diff.maxDelta)
                    .put("grid", grid).put("worst_regions", JSONArray().apply {
                        diff.worst.forEach { cell -> put(regionJson(cell.region).put("changed_pixels", cell.changed)
                            .put("total_pixels", cell.pixels).put("diff_ratio", cell.ratio).put("max_channel_delta", cell.maxDelta)) }
                    }).put("heatmap", "opaque black if unchanged; red intensity = max RGBA channel delta if changed")
            }
            checkpoint()
            val dir = scope.artifactDirectory()
            val stem = name + "_" + UUID.randomUUID().toString()
            val png = File(dir, "$stem.png")
            val json = File(dir, "$stem.json")
            val linuxPrefix = "/var/minis/workspace/vision-artifacts/$stem"
            metadata.put("image_path", "$linuxPrefix.png").put("metadata_path", "$linuxPrefix.json")
                .put("image_url", "minis://workspace/vision-artifacts/$stem.png")
            VisionBitmapIO.png(image, png, scope)
            artifacts.add(png)
            checkpoint()
            val text = metadata.toString(2)
            VisionBitmapIO.write(json, scope, 64 * 1024) { it.write(text.toByteArray(Charsets.UTF_8)) }
            artifacts.add(json)
            checkpoint()
            completed = true
            ToolExecutionResult(text, true, toolTitle = title, imageFilePath = png.absolutePath,
                imageLinuxPath = "$linuxPrefix.png", imageMimeType = "image/png")
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (_: OutOfMemoryError) {
            ToolExecutionResult("Local vision resource limit exceeded; use a smaller image.", false, toolTitle = title)
        } catch (e: Exception) {
            // Never expose Android host paths (including other session IDs) in errors.
            val message = if (e is IllegalArgumentException || e is IllegalStateException)
                e.message?.takeIf { !it.contains('/') && !it.contains('\\') } ?: "Invalid local vision input or artifact scope"
            else "Local image operation failed; check that the session file is readable and storage has space"
            ToolExecutionResult("Error: $message", false, toolTitle = title)
        } finally {
            bitmaps.distinct().forEach { if (!it.isRecycled) it.recycle() }
            if (!completed) artifacts.forEach { it.delete() }
            if (acquired) operationLock.unlock()
        }
    }

    private fun string(args: JSONObject, key: String): String {
        val value = args.opt(key)
        require(value is String && value.isNotBlank()) { "$key must be a nonblank string" }
        return value
    }

    private fun number(args: JSONObject, key: String): Double {
        val value = args.opt(key)
        require(value is Number && value.toDouble().isFinite()) { "$key must be a finite number" }
        return value.toDouble()
    }

    private fun integer(args: JSONObject, key: String, default: Int? = null): Int {
        if (!args.has(key) && default != null) return default
        val value = number(args, key)
        require(value >= Int.MIN_VALUE.toDouble() && value <= Int.MAX_VALUE.toDouble() && value % 1.0 == 0.0) {
            "$key must be a 32-bit integer"
        }
        return value.toInt()
    }

    private fun sizeJson(width: Int, height: Int) = JSONObject().put("width", width).put("height", height)
    private fun regionJson(r: Core.Region) = JSONObject().put("x", r.x).put("y", r.y).put("width", r.width).put("height", r.height)
}
