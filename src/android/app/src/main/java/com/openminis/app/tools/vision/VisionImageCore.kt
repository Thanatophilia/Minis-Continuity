package com.openminis.app.tools.vision

import kotlin.math.abs
import kotlin.math.roundToInt

/** Local, deterministic raster operations; no Android, model or network dependencies. */
internal object VisionImageCore {
    const val MAX_PIXELS = 4_000_000L
    const val MAX_EDGE = 8192
    const val MAX_FILE_BYTES = 16L * 1024 * 1024
    const val MAX_OUTPUT_BYTES = 20L * 1024 * 1024
    const val MAX_GRID = 16
    const val MAX_REGIONS = 32

    data class Size(val width: Int, val height: Int)
    data class Region(val x: Int, val y: Int, val width: Int, val height: Int)
    data class Crop(val region: Region, val output: Size) {
        // Edge coordinates: (0,0) maps to the original crop's top-left edge.
        val scaleX: Double get() = region.width.toDouble() / output.width
        val scaleY: Double get() = region.height.toDouble() / output.height
        fun originalEdge(x: Double, y: Double): Pair<Double, Double> =
            Pair(region.x + x * scaleX, region.y + y * scaleY)
        fun originalCenter(x: Double, y: Double): Pair<Double, Double> =
            originalEdge(x + 0.5, y + 0.5)
    }

    fun size(width: Int, height: Int): Size {
        require(width in 1..MAX_EDGE && height in 1..MAX_EDGE) { "Image edges must be 1..$MAX_EDGE pixels" }
        require(width.toLong() * height <= MAX_PIXELS) { "Image exceeds $MAX_PIXELS decoded pixels" }
        return Size(width, height)
    }

    fun crop(original: Size, region: Region, zoom: Double): Crop {
        size(original.width, original.height)
        require(region.x >= 0 && region.y >= 0 && region.width > 0 && region.height > 0) { "Invalid crop rectangle" }
        require(region.x.toLong() + region.width <= original.width &&
            region.y.toLong() + region.height <= original.height) { "Crop is outside original pixel bounds" }
        require(zoom.isFinite() && zoom in 0.125..8.0) { "zoom must be finite and between 0.125 and 8" }
        val w = maxOf(1, (region.width * zoom).roundToInt())
        val h = maxOf(1, (region.height * zoom).roundToInt())
        return Crop(region, size(w, h))
    }

    data class GridRegion(val region: Region, val changed: Long, val pixels: Long, val maxDelta: Int) {
        val ratio: Double get() = changed.toDouble() / pixels
    }
    data class Diff(val changed: Long, val pixels: Long, val maxDelta: Int, val worst: List<GridRegion>) {
        val ratio: Double get() = changed.toDouble() / pixels
    }

    /** Alpha and unpremultiplied RGB, inclusive tolerance: delta > threshold is changed. */
    fun channelDelta(a: Int, b: Int): Int = maxOf(
        abs((a ushr 24) - (b ushr 24)),
        abs(((a ushr 16) and 255) - ((b ushr 16) and 255)),
        abs(((a ushr 8) and 255) - ((b ushr 8) and 255)),
        abs((a and 255) - (b and 255)),
    )

    /** O(width + grid^2) scratch space. Callbacks read/write a single raster row. */
    fun diff(
        first: Size, second: Size, threshold: Int, grid: Int, top: Int,
        readA: (Int, IntArray) -> Unit, readB: (Int, IntArray) -> Unit,
        heatRow: (Int, IntArray) -> Unit, checkpoint: () -> Unit = {},
    ): Diff {
        size(first.width, first.height)
        require(first == second) { "Pixel diff requires equal original image dimensions; no resizing is performed" }
        require(threshold in 0..255) { "threshold must be 0..255" }
        require(grid in 1..MAX_GRID) { "grid must be 1..$MAX_GRID" }
        require(top in 1..MAX_REGIONS) { "top_regions must be 1..$MAX_REGIONS" }
        val width = first.width
        val height = first.height
        val cols = minOf(grid, width)
        val rows = minOf(grid, height)
        val changed = LongArray(cols * rows)
        val totals = LongArray(cols * rows)
        val maxima = IntArray(cols * rows)
        val a = IntArray(width)
        val b = IntArray(width)
        val heat = IntArray(width)
        var count = 0L
        var maximum = 0
        for (y in 0 until height) {
            checkpoint()
            readA(y, a)
            readB(y, b)
            // Membership agrees with integer cell edges floor(index * size / cells).
            val gy = ((y + 1).toLong() * rows - 1).div(height).toInt()
            for (x in 0 until width) {
                val gx = ((x + 1).toLong() * cols - 1).div(width).toInt()
                val cell = gy * cols + gx
                val delta = channelDelta(a[x], b[x])
                totals[cell]++
                maxima[cell] = maxOf(maxima[cell], delta)
                maximum = maxOf(maximum, delta)
                if (delta > threshold) {
                    count++
                    changed[cell]++
                    heat[x] = (0xff000000L or (delta.toLong() shl 16)).toInt()
                } else heat[x] = 0xff000000.toInt()
            }
            heatRow(y, heat)
        }
        val regions = (0 until rows).flatMap { row ->
            (0 until cols).map { col ->
                val i = row * cols + col
                val x = col * width / cols
                val y = row * height / rows
                GridRegion(Region(x, y, (col + 1) * width / cols - x, (row + 1) * height / rows - y),
                    changed[i], totals[i], maxima[i])
            }
        }.filter { it.changed > 0 }.sortedWith(
            compareByDescending<GridRegion> { it.ratio }.thenByDescending { it.changed }
                .thenBy { it.region.y }.thenBy { it.region.x },
        ).take(top)
        return Diff(count, width.toLong() * height, maximum, regions)
    }
}
