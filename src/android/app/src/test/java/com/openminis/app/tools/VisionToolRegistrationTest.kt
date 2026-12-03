package com.openminis.app.tools

import org.junit.Assert.*
import org.junit.Test

class VisionToolRegistrationTest {
    @Test fun localToolsDoNotRequireNativeVisionOrAGroup() {
        val names = AgentTools.makeAgentTools(supportsImageInput = false, visionGroupConfigured = false).map { it.name }
        assertTrue(names.containsAll(listOf("vision_crop", "vision_pixel_diff")))
        assertFalse(names.contains("vision_ground"))
        assertFalse(names.contains("vision_ocr"))
        assertFalse(names.contains("read_image"))
        assertEquals(names.distinct(), names)
    }

    @Test fun evidenceToolsRequireConfiguredGroupEvenForNativeMain() {
        val without = AgentTools.makeAgentTools(supportsImageInput = true, visionGroupConfigured = false).map { it.name }
        assertTrue(without.contains("read_image"))
        assertFalse(without.contains("vision_ground"))
        val with = AgentTools.makeAgentTools(supportsImageInput = false, visionGroupConfigured = true).map { it.name }
        assertTrue(with.containsAll(listOf("vision_ground", "vision_ocr", "vision_long_screenshot_ocr", "read_image")))
        assertEquals(with.distinct(), with)
    }

    @Test fun imageReadersWaitForPrecedingArtifactWriters() {
        val calls = listOf("shell_execute", "vision_crop", "vision_ground", "vision_pixel_diff", "read_image")
        assertEquals(listOf(0), BatchToolOrder.writersBefore(1, calls))
        assertEquals(listOf(0, 1), BatchToolOrder.writersBefore(2, calls))
        assertEquals(listOf(0, 1), BatchToolOrder.writersBefore(3, calls))
        assertEquals(listOf(0, 1, 3), BatchToolOrder.writersBefore(4, calls))
    }
}
