/* SPDX-License-Identifier: GPL-3.0-only */
// Modified 2026-12-02. Exercises the native chat counter's safe, honest status.
package com.openminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeContinuityPolicyTest {
    @Test fun `clean text terminal reasons count`() {
        for (reason in listOf("stop", "end_turn", "stop_sequence")) {
            assertEquals(reason, true, NativeContinuityPolicy.completedResponse(reason, true, false))
        }
    }
    @Test fun `one tool response counts regardless of terminal provider dialect`() {
        for (reason in listOf("stop", "end_turn", "stop_sequence", "tool_use", "tool_calls", "function_call")) {
            assertEquals(reason, true, NativeContinuityPolicy.completedResponse(reason, false, true))
        }
    }
    @Test fun `tool terminal reason without tools is incomplete`() {
        for (reason in listOf("tool_use", "tool_calls", "function_call")) {
            assertEquals(reason, false, NativeContinuityPolicy.completedResponse(reason, true, false))
        }
    }
    @Test fun `empty response never counts`() {
        for (reason in listOf("stop", "end_turn", "stop_sequence", "tool_use", "tool_calls")) {
            assertEquals(reason, false, NativeContinuityPolicy.completedResponse(reason, false, false))
        }
    }
    @Test fun `refusal truncation missing or unknown terminal reasons fail closed`() {
        for (reason in listOf(null, "", "length", "max_tokens", "max_output_tokens", "refusal", "content_filter", "error", "cancelled", "pause_turn", "unknown")) {
            assertEquals(reason, false, NativeContinuityPolicy.completedResponse(reason, true, true))
        }
    }
    @Test fun `disabled is described as count off`() {
        assertEquals("90步计数已关闭 · 0/90", NativeContinuityPolicy.status(false, 0))
    }
    @Test fun `enabled is described as counting not auto handoff`() {
        assertEquals("90步计数已开启 · 14/90", NativeContinuityPolicy.status(true, 14))
    }
    @Test fun `threshold is honest about no successor yet`() {
        assertEquals("已达 90/90 · 待安全交接（尚未自动建会话）", NativeContinuityPolicy.status(true, 90))
    }
}
