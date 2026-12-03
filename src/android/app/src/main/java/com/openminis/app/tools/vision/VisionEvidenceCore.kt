package com.openminis.app.tools.vision

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.LinkedHashMap
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

/** Pure policy/math/cache helpers shared by Android evidence tools and JVM tests. */
internal object VisionEvidenceCore {
    const val MAX_CHUNKS = 4
    const val TILE_TARGET_HEIGHT = 1200
    const val TILE_OVERLAP = 96
    const val MAX_OUTPUT_CHARS = 128 * 1024

    data class Rect(val x: Int, val y: Int, val width: Int, val height: Int) {
        val right: Long get() = x.toLong() + width
        val bottom: Long get() = y.toLong() + height
    }

    data class Box(val left: Double, val top: Double, val right: Double, val bottom: Double)

    /** Half-open original-raster regions. Returns the bounded leading tiles and whether truncation occurred. */
    fun verticalTiles(width: Int, height: Int, crop: Rect, maxPixels: Long, maxEdge: Int = 2048,
                      targetHeight: Int = TILE_TARGET_HEIGHT, overlap: Int = TILE_OVERLAP,
                      maxChunks: Int = MAX_CHUNKS): Pair<List<Rect>, Boolean> {
        require(width > 0 && height > 0 && maxPixels > 0 && maxEdge > 0 && targetHeight > 0)
        require(crop.x >= 0 && crop.y >= 0 && crop.width > 0 && crop.height > 0 && crop.right <= width && crop.bottom <= height)
        require(overlap >= 0 && maxChunks > 0)
        val maxTileHeight = min(targetHeight, min(maxEdge, (maxPixels / crop.width.coerceAtMost(maxEdge)).toInt().coerceAtLeast(1)))
        val tileWidth = min(crop.width, maxEdge)
        // If the source is wider than the input edge, preserve the whole width by downscaling it at encode time.
        val allowedHeight = min(targetHeight, min(maxEdge, (maxPixels / tileWidth).toInt().coerceAtLeast(1)))
        val tileHeight = min(maxTileHeight, allowedHeight).coerceAtLeast(1)
        val step = (tileHeight - min(overlap, tileHeight - 1)).coerceAtLeast(1)
        val out = mutableListOf<Rect>()
        var y = crop.y
        while (y < crop.bottom && out.size < maxChunks) {
            val h = min(tileHeight.toLong(), crop.bottom - y).toInt()
            out.add(Rect(crop.x, y, crop.width, h))
            if (y.toLong() + h >= crop.bottom) break
            y += step
        }
        val complete = out.lastOrNull()?.let { it.bottom >= crop.bottom } ?: false
        return out to !complete
    }

    /** Map validated model-image edge coordinates to original stored-raster coordinates. */
    fun mapBox(box: Box, modelWidth: Int, modelHeight: Int, originalRegion: Rect): Box {
        require(modelWidth > 0 && modelHeight > 0 && originalRegion.width > 0 && originalRegion.height > 0)
        require(box.left.isFinite() && box.top.isFinite() && box.right.isFinite() && box.bottom.isFinite())
        require(box.left >= 0 && box.top >= 0 && box.right <= modelWidth && box.bottom <= modelHeight &&
            box.right > box.left && box.bottom > box.top) { "Bounding box is outside the supplied image or empty" }
        val sx = originalRegion.width.toDouble() / modelWidth
        val sy = originalRegion.height.toDouble() / modelHeight
        return Box(originalRegion.x + box.left * sx, originalRegion.y + box.top * sy,
            originalRegion.x + box.right * sx, originalRegion.y + box.bottom * sy)
    }

    fun normalizedBox(box: Box, modelWidth: Int, modelHeight: Int): Box {
        require(modelWidth > 0 && modelHeight > 0)
        require(box.left.isFinite() && box.top.isFinite() && box.right.isFinite() && box.bottom.isFinite())
        require(box.left in 0.0..1.0 && box.top in 0.0..1.0 && box.right in 0.0..1.0 && box.bottom in 0.0..1.0 &&
            box.right > box.left && box.bottom > box.top) { "Normalized bounding box must be ordered within [0,1]" }
        return Box(box.left * modelWidth, box.top * modelHeight, box.right * modelWidth, box.bottom * modelHeight)
    }

    fun sha256(vararg parts: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEach { part -> digest.update(ByteBuffer.allocate(4).putInt(part.size).array()); digest.update(part) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun cacheKey(sessionId: String, contentDigest: String, question: String, tool: String,
                 cropAndOptions: String, backendFingerprint: String): String = sha256(
        sessionId.toByteArray(Charsets.UTF_8), contentDigest.toByteArray(Charsets.UTF_8),
        question.toByteArray(Charsets.UTF_8), tool.toByteArray(Charsets.UTF_8),
        cropAndOptions.toByteArray(Charsets.UTF_8), backendFingerprint.toByteArray(Charsets.UTF_8),
    )
}

/** Bounded, TTL-based, process-local LRU. Keys are already session-scoped hashes. */
internal class VisionEvidenceCache(
    private val maxEntries: Int = 64,
    private val maxBytes: Int = 2 * 1024 * 1024,
    private val ttlNanos: Long = 5L * 60 * 1_000_000_000,
    private val now: () -> Long = System::nanoTime,
) {
    private data class Entry(val session: String, val value: String, val bytes: Int, val expiresAt: Long)
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private var bytes = 0

    init { require(maxEntries > 0 && maxBytes > 0 && ttlNanos > 0) }

    fun get(sessionId: String, key: String): String? = synchronized(lock) {
        val entry = entries[key] ?: return@synchronized null
        if (entry.session != sessionId || now() >= entry.expiresAt) {
            entries.remove(key)
            bytes -= entry.bytes
            return@synchronized null
        }
        entry.value
    }

    /** Only callers with a validated complete result should insert. Oversize results are ignored. */
    fun putSuccess(sessionId: String, key: String, value: String) = synchronized(lock) {
        val size = value.toByteArray(Charsets.UTF_8).size
        if (size > maxBytes) return@synchronized
        entries.remove(key)?.let { bytes -= it.bytes }
        while (entries.size >= maxEntries || bytes + size > maxBytes) {
            val eldest = entries.entries.iterator()
            if (!eldest.hasNext()) break
            val old = eldest.next().value
            eldest.remove()
            bytes -= old.bytes
        }
        entries[key] = Entry(sessionId, value, size, now() + ttlNanos)
        bytes += size
    }

    fun clearSession(sessionId: String) = synchronized(lock) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next().value
            if (entry.session == sessionId) { bytes -= entry.bytes; it.remove() }
        }
    }

    internal fun stats(): Pair<Int, Int> = synchronized(lock) { entries.size to bytes }
}
