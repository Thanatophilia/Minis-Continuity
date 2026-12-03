package com.openminis.app.tools.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure policy/cache tests for the production evidence helper. */
class VisionEvidenceCoreJvmTest {
    @Test
    fun longImageTilesHaveOverlapAndReportTruncation() {
        val (tiles, truncated) = VisionEvidenceCore.verticalTiles(
            width = 1000, height = 8000,
            crop = VisionEvidenceCore.Rect(0, 0, 1000, 8000),
            maxPixels = 2_000_000,
        )
        assertEquals(4, tiles.size)
        assertTrue(truncated)
        assertEquals(1200, tiles.first().height)
        assertEquals(96, tiles[0].bottom - tiles[1].y)
        assertEquals(tiles[1].bottom - tiles[2].y, 96)

        val (complete, incomplete) = VisionEvidenceCore.verticalTiles(
            width = 100, height = 200,
            crop = VisionEvidenceCore.Rect(0, 0, 100, 200),
            maxPixels = 20_000,
        )
        assertEquals(listOf(VisionEvidenceCore.Rect(0, 0, 100, 200)), complete)
        assertFalse(incomplete)
    }

    @Test
    fun modelBoxesMapFromImageSpaceIntoOriginalRegion() {
        val mapped = VisionEvidenceCore.mapBox(
            VisionEvidenceCore.Box(20.0, 10.0, 80.0, 40.0),
            modelWidth = 100, modelHeight = 50,
            originalRegion = VisionEvidenceCore.Rect(300, 700, 500, 250),
        )
        assertEquals(VisionEvidenceCore.Box(400.0, 750.0, 700.0, 900.0), mapped)
        val normalized = VisionEvidenceCore.normalizedBox(
            VisionEvidenceCore.Box(0.1, 0.2, 0.8, 0.9), 200, 100,
        )
        assertEquals(VisionEvidenceCore.Box(20.0, 20.0, 160.0, 90.0), normalized)
    }

    @Test
    fun invalidBoxesAndTilesFailClosed() {
        fun rejected(block: () -> Unit) {
            try {
                block()
                throw AssertionError("expected input to be rejected")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
        rejected { VisionEvidenceCore.mapBox(VisionEvidenceCore.Box(-1.0, 0.0, 1.0, 1.0), 10, 10, VisionEvidenceCore.Rect(0, 0, 10, 10)) }
        rejected { VisionEvidenceCore.normalizedBox(VisionEvidenceCore.Box(0.8, 0.1, 0.2, 0.9), 100, 100) }
        rejected { VisionEvidenceCore.verticalTiles(100, 100, VisionEvidenceCore.Rect(90, 0, 20, 10), 1000) }
    }

    @Test
    fun cacheKeySeparatesSessionContentQuestionOptionsAndBackend() {
        val base = VisionEvidenceCore.cacheKey("s1", "digest", "where is button", "ground", "full", "provider:model")
        assertEquals(base, VisionEvidenceCore.cacheKey("s1", "digest", "where is button", "ground", "full", "provider:model"))
        assertNotEquals(base, VisionEvidenceCore.cacheKey("s2", "digest", "where is button", "ground", "full", "provider:model"))
        assertNotEquals(base, VisionEvidenceCore.cacheKey("s1", "different", "where is button", "ground", "full", "provider:model"))
        assertNotEquals(base, VisionEvidenceCore.cacheKey("s1", "digest", "other", "ground", "full", "provider:model"))
        assertNotEquals(base, VisionEvidenceCore.cacheKey("s1", "digest", "where is button", "ground", "full", "other:model"))
    }

    @Test
    fun cacheIsSessionBoundTtlBoundAndEvictsLeastRecentlyUsed() {
        var now = 10L
        val cache = VisionEvidenceCache(maxEntries = 2, maxBytes = 32, ttlNanos = 100) { now }
        cache.putSuccess("A", "a", "answer-a")
        cache.putSuccess("A", "b", "answer-b")
        assertEquals("answer-a", cache.get("A", "a")) // promote a
        cache.putSuccess("A", "c", "answer-c")
        assertNull(cache.get("A", "b"))
        val crossSession = VisionEvidenceCache(ttlNanos = 100) { now }
        crossSession.putSuccess("A", "a", "answer-a")
        assertNull(crossSession.get("B", "a"))
        assertEquals("answer-a", cache.get("A", "a"))
        now = 110L
        assertNull(cache.get("A", "a"))
        cache.putSuccess("A", "oversize", "x".repeat(33))
        assertNull(cache.get("A", "oversize"))
    }

    @Test
    fun clearSessionRemovesOnlyThatSessionsEntries() {
        val cache = VisionEvidenceCache()
        cache.putSuccess("A", "same", "one")
        cache.putSuccess("B", "other", "two")
        cache.clearSession("A")
        assertNull(cache.get("A", "same"))
        assertEquals("two", cache.get("B", "other"))
        assertEquals(1, cache.stats().first)
    }
}
