/* SPDX-License-Identifier: GPL-3.0-only */
// Modified 2026-12-02. UI wording for the implemented counter-only stage.
package com.openminis.app.ui.chat

internal object NativeContinuityPolicy {
    const val LIMIT = 90

    /** Fail closed on unknown, missing, refused or truncated terminal reasons. */
    fun completedResponse(stopReason: String?, hasText: Boolean, hasTools: Boolean): Boolean =
        when (stopReason) {
            "stop", "end_turn", "stop_sequence" -> hasText || hasTools
            "tool_calls", "tool_use", "function_call" -> hasTools
            else -> false
        }

    fun status(enabled: Boolean, count: Long): String = when {
        !enabled -> "90步计数已关闭 · $count/90"
        count >= LIMIT -> "已达 $count/90 · 待安全交接（尚未自动建会话）"
        else -> "90步计数已开启 · $count/90"
    }
}
