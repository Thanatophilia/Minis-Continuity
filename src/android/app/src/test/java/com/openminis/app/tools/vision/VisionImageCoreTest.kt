package com.openminis.app.tools.vision

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class VisionImageCoreTest {
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Expected rejection") } catch (_: IllegalArgumentException) { }
    }

    @Test fun originalCoordinateEdgesAndPixelCenters() {
        val crop = VisionImageCore.crop(VisionImageCore.Size(600, 400), VisionImageCore.Region(100, 50, 200, 100), 2.0)
        assertEquals(VisionImageCore.Size(400, 200), crop.output)
        assertEquals(100.0 to 50.0, crop.originalEdge(0.0, 0.0))
        assertEquals(300.0 to 150.0, crop.originalEdge(400.0, 200.0))
        assertEquals(100.25 to 50.25, crop.originalCenter(0.0, 0.0))
    }

    @Test fun roundedZoomMappingUsesActualDimensionsNotRequestedZoom() {
        val crop = VisionImageCore.crop(VisionImageCore.Size(10, 10), VisionImageCore.Region(2, 3, 3, 5), 0.5)
        assertEquals(VisionImageCore.Size(2, 3), crop.output)
        assertEquals(5.0 to 8.0, crop.originalEdge(2.0, 3.0))
        assertEquals(1.5, crop.scaleX, 0.0)
        assertEquals(5.0 / 3, crop.scaleY, 0.0)
    }

    @Test fun onePixelAtLastOriginalCoordinateIsAllowed() {
        val crop = VisionImageCore.crop(VisionImageCore.Size(10, 10), VisionImageCore.Region(9, 9, 1, 1), 0.125)
        assertEquals(VisionImageCore.Size(1, 1), crop.output)
        assertEquals(10.0 to 10.0, crop.originalEdge(1.0, 1.0))
    }

    @Test fun rejectsOutsideNegativeEmptyAndOverflowRectangles() {
        listOf(VisionImageCore.Region(-1, 0, 1, 1), VisionImageCore.Region(0, -1, 1, 1),
            VisionImageCore.Region(0, 0, 0, 1), VisionImageCore.Region(0, 0, 1, -1),
            VisionImageCore.Region(9, 9, 2, 1), VisionImageCore.Region(Int.MAX_VALUE, 0, Int.MAX_VALUE, 1)).forEach {
            rejects { VisionImageCore.crop(VisionImageCore.Size(10, 10), it, 1.0) }
        }
    }

    @Test fun resourceAndZoomLimitsAreCheckedBeforeAllocation() {
        rejects { VisionImageCore.size(8193, 1) }
        rejects { VisionImageCore.size(0, 1) }
        rejects { VisionImageCore.size(2001, 2000) }
        rejects { VisionImageCore.size(Int.MAX_VALUE, Int.MAX_VALUE) }
        assertEquals(VisionImageCore.Size(2000, 2000), VisionImageCore.size(2000, 2000))
        for (zoom in listOf(Double.NaN, Double.POSITIVE_INFINITY, 0.0, 0.1249, 8.0001)) {
            rejects { VisionImageCore.crop(VisionImageCore.Size(10, 10), VisionImageCore.Region(0, 0, 1, 1), zoom) }
        }
        rejects { VisionImageCore.crop(VisionImageCore.Size(1000, 1000), VisionImageCore.Region(0, 0, 1000, 1000), 8.0) }
    }

    private fun diff(w: Int, h: Int, a: IntArray, b: IntArray, threshold: Int = 0, grid: Int = 8, top: Int = 8): Pair<VisionImageCore.Diff, IntArray> {
        val heat = IntArray(w * h)
        val size = VisionImageCore.Size(w, h)
        return VisionImageCore.diff(size, size, threshold, grid, top,
            { y, row -> a.copyInto(row, 0, y * w, (y + 1) * w) },
            { y, row -> b.copyInto(row, 0, y * w, (y + 1) * w) },
            { y, row -> row.copyInto(heat, y * w) }) to heat
    }

    @Test fun identicalImagesHaveNoRegionsAndBlackHeatmap() {
        val a = intArrayOf(0, 0xffabcdef.toInt(), -1)
        val (result, heat) = diff(3, 1, a, a)
        assertEquals(0L, result.changed)
        assertEquals(0.0, result.ratio, 0.0)
        assertTrue(result.worst.isEmpty())
        assertArrayEquals(IntArray(3) { 0xff000000.toInt() }, heat)
    }

    @Test fun channelToleranceIsInclusiveAndAlphaParticipates() {
        val a = intArrayOf(0xff000000.toInt(), 0xff000000.toInt(), 0xff000000.toInt())
        val b = intArrayOf(0xff0a0000.toInt(), 0xff00000b.toInt(), 0xee000000.toInt())
        val (result, heat) = diff(3, 1, a, b, threshold = 10)
        assertEquals(2L, result.changed)
        assertEquals(17, result.maxDelta)
        assertEquals(2.0 / 3.0, result.ratio, 0.0)
        assertEquals(0xff000000.toInt(), heat[0])
        assertEquals(0xff0b0000.toInt(), heat[1])
        assertEquals(0xff110000.toInt(), heat[2])
        assertEquals(0L, diff(3, 1, a, b, threshold = 255).first.changed)
    }

    @Test fun gridUnevenEdgesDescribeExactlyTheCountedPixels() {
        val w = 11
        val h = 7
        val a = IntArray(w * h)
        val b = IntArray(w * h) { 0x01000000 }
        val result = diff(w, h, a, b, grid = 3, top = 32).first
        assertEquals(9, result.worst.size)
        assertEquals((w * h).toLong(), result.worst.sumOf { it.pixels })
        result.worst.forEach {
            assertEquals((it.region.width * it.region.height).toLong(), it.pixels)
            assertEquals(it.pixels, it.changed)
            assertEquals(1.0, it.ratio, 0.0)
        }
    }

    @Test fun gridSmallerThanRequestedHasNoEmptyCellsAndDeterministicTieOrder() {
        val result = diff(2, 2, IntArray(4), IntArray(4) { 1 }, grid = 16, top = 3).first
        assertEquals(listOf(0 to 0, 1 to 0, 0 to 1), result.worst.map { it.region.x to it.region.y })
    }

    @Test fun worstGridRanksByRatioThenChangedCount() {
        val a = IntArray(15)
        val b = IntArray(15)
        b[0] = 255
        b[1] = 255
        b[2] = 255
        b[3] = 255
        val result = diff(5, 3, a, b, grid = 2).first
        assertEquals(VisionImageCore.Region(0, 0, 2, 1), result.worst.first().region)
        assertEquals(1.0, result.worst.first().ratio, 0.0)
    }

    @Test fun rejectsUnequalSizesAndInvalidDiffOptionsBeforeCallbacks() {
        val callback: (Int, IntArray) -> Unit = { _, _ -> fail("No raster callback expected") }
        rejects { VisionImageCore.diff(VisionImageCore.Size(1, 1), VisionImageCore.Size(1, 2), 0, 1, 1, callback, callback, callback) }
        for ((threshold, grid, top) in listOf(Triple(-1, 1, 1), Triple(256, 1, 1), Triple(0, 0, 1), Triple(0, 17, 1), Triple(0, 1, 0), Triple(0, 1, 33))) {
            rejects { VisionImageCore.diff(VisionImageCore.Size(1, 1), VisionImageCore.Size(1, 1), threshold, grid, top, callback, callback, callback) }
        }
    }

    @Test fun randomizedDiffMatchesIndependentReference() {
        val random = Random(42)
        repeat(100) {
            val w = random.nextInt(1, 23)
            val h = random.nextInt(1, 19)
            val a = IntArray(w * h) { random.nextInt() }
            val b = IntArray(w * h) { random.nextInt() }
            val threshold = random.nextInt(256)
            fun delta(i: Int) = listOf(0, 8, 16, 24).maxOf { shift ->
                kotlin.math.abs(((a[i] ushr shift) and 255) - ((b[i] ushr shift) and 255))
            }
            val result = diff(w, h, a, b, threshold, random.nextInt(1, 17), 32).first
            assertEquals(a.indices.count { delta(it) > threshold }.toLong(), result.changed)
            assertEquals(a.indices.maxOf { delta(it) }, result.maxDelta)
            result.worst.forEach { cell ->
                var changed = 0L
                for (y in cell.region.y until cell.region.y + cell.region.height)
                    for (x in cell.region.x until cell.region.x + cell.region.width)
                        if (delta(y * w + x) > threshold) changed++
                assertEquals(changed, cell.changed)
            }
        }
    }

    @Test fun diffHonorsCancellationCheckpoint() {
        try {
            VisionImageCore.diff(VisionImageCore.Size(1, 1), VisionImageCore.Size(1, 1), 0, 1, 1,
                { _, _ -> fail("Cancelled before read") }, { _, _ -> }, { _, _ -> }, { throw InterruptedException() })
            fail("Cancellation not propagated")
        } catch (_: InterruptedException) { }
    }
}
