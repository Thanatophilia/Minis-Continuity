/* SPDX-License-Identifier: GPL-3.0-only */
// Modified 2026-12-02. Facade only: all durable policy and dedupe belongs to continuity/.
package com.openminis.app.ui.chat

import android.content.Context
import com.openminis.app.continuity.AgentStepRotationState
import com.openminis.app.continuity.ModelResponseCompletion
import com.openminis.app.continuity.SharedPreferencesAgentStepRotationRepository

internal class NativeContinuityCounter(context: Context, private val sessionId: String) {
    private val repository = SharedPreferencesAgentStepRotationRepository(context)
    fun state(): AgentStepRotationState = repository.state(sessionId)
    fun allocateSequence(): Long = repository.allocateResponseSequence(sessionId)
    fun configure(enabled: Boolean): AgentStepRotationState = repository.configure(sessionId, enabled)
    fun record(response: ModelResponseCompletion): AgentStepRotationState = repository.recordResponse(sessionId, response)
}
