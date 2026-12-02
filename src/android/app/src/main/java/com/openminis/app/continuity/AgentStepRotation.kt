// SPDX-License-Identifier: GPL-3.0-only
// Modified 2026-12-02.
package com.openminis.app.continuity

import java.util.UUID

/** A response is ONE model invocation, not a user turn or a tool invocation. */
enum class ResponseOutcome { COMPLETED, FAILED, CANCELLED, INCOMPLETE }
enum class SuccessorPhase { NONE, PREPARED, CREATED }

/**
 * Stable id and monotonically increasing, session-local ordinal of the original MODEL RESPONSE.
 * Allocate the ordinal when the invocation starts; never allocate another on replay/retry delivery.
 * Deliver completions in ordinal order. Gaps (failed responses) are allowed. An old/out-of-order
 * ordinal is ignored, including after its id falls out of the bounded dedupe window.
 * COMPLETED includes a terminal text-only response and a response containing any number of tools.
 * A truncated/failed/cancelled stream must NOT be reported as COMPLETED.
 */
data class ModelResponseCompletion(
    val eventId: String,
    val sequence: Long,
    val outcome: ResponseOutcome,
) {
    init { require(eventId.isNotBlank()); require(sequence > 0) }
}

/** Conservative defaults: callers must positively establish a completed, idle boundary. */
data class RotationBoundary(
    val runningTurn: Boolean = true,
    val activeTools: Int = 0,
    val queuedAcceptedPrompts: Int = 0,
    val userAsk: Boolean = false,
    val pendingBackgroundSubagents: Int = 0,
    val lastTurnOutcome: ResponseOutcome = ResponseOutcome.INCOMPLETE,
) {
    init {
        require(activeTools >= 0 && queuedAcceptedPrompts >= 0 && pendingBackgroundSubagents >= 0)
    }
    val isSafe: Boolean get() = !runningTurn && activeTools == 0 && queuedAcceptedPrompts == 0 &&
        !userAsk && pendingBackgroundSubagents == 0 && lastTurnOutcome == ResponseOutcome.COMPLETED
}

/** Contains ids/counters only: never conversation text, credentials or successor contents. */
data class AgentStepRotationState(
    val enabled: Boolean = false,
    val threshold: Int = DEFAULT_THRESHOLD,
    val latestResponseSequence: Long = 0,
    val baselineSequence: Long = 0,
    val lastCountedSequence: Long = 0,
    val completedResponses: Long = 0,
    val recentEventIds: List<String> = emptyList(),
    val pending: Boolean = false,
    val successorPhase: SuccessorPhase = SuccessorPhase.NONE,
    val successorId: String? = null,
) {
    init {
        require(threshold > 0)
        require(baselineSequence >= 0 && lastCountedSequence >= baselineSequence)
        require(latestResponseSequence >= lastCountedSequence)
        require(completedResponses >= 0)
        require(recentEventIds.size <= DEDUPE_CAPACITY)
        require(recentEventIds.all { it.isNotBlank() } && recentEventIds.distinct().size == recentEventIds.size)
        require((successorPhase == SuccessorPhase.NONE) == (successorId == null))
        require(successorId == null || successorId.isNotBlank())
        require(successorPhase != SuccessorPhase.PREPARED || pending)
        require(successorPhase != SuccessorPhase.CREATED || !pending)
    }

    companion object {
        const val DEFAULT_THRESHOLD = 90
        const val DEDUPE_CAPACITY = 256
    }
}

data class SuccessorClaim(val sourceSessionId: String, val successorSessionId: String)
data class PreparedRotation(val state: AgentStepRotationState, val claim: SuccessorClaim?)

/** Pure deterministic transitions. No timers, UI, scheduling, session deletion or creation. */
object AgentStepRotation {
    /** Allocate before each new model invocation, even while rotation is disabled. */
    fun allocateResponseSequence(state: AgentStepRotationState): AgentStepRotationState =
        state.copy(latestResponseSequence = Math.addExact(state.latestResponseSequence, 1L))

    /**
     * Every disabled -> enabled transition captures the latest allocated model-response ordinal,
     * including in-flight invocations. Historical and pre-opt-in in-flight responses are excluded.
     * Disabling pauses counting, preserving previously earned progress, pending and prepared claims.
     * Re-enabling captures a fresh baseline; it never backfills the disabled interval.
     */
    fun configure(
        state: AgentStepRotationState,
        enabled: Boolean,
        threshold: Int = state.threshold,
    ): AgentStepRotationState {
        require(threshold > 0)
        val activating = enabled && !state.enabled
        val baseline = if (activating) state.latestResponseSequence else state.baselineSequence
        return state.copy(
            enabled = enabled,
            threshold = threshold,
            baselineSequence = baseline,
            lastCountedSequence = maxOf(state.lastCountedSequence, baseline),
            pending = state.pending || (enabled && state.successorPhase != SuccessorPhase.CREATED &&
                state.completedResponses >= threshold),
        )
    }

    fun record(
        state: AgentStepRotationState,
        response: ModelResponseCompletion,
    ): AgentStepRotationState {
        require(response.sequence <= state.latestResponseSequence) { "Allocate response sequence before invocation" }
        if (!state.enabled || state.successorPhase == SuccessorPhase.CREATED ||
            response.outcome != ResponseOutcome.COMPLETED ||
            response.sequence <= state.lastCountedSequence || response.eventId in state.recentEventIds
        ) return state
        val count = Math.addExact(state.completedResponses, 1L)
        return state.copy(
            lastCountedSequence = response.sequence,
            completedResponses = count,
            recentEventIds = (state.recentEventIds + response.eventId)
                .takeLast(AgentStepRotationState.DEDUPE_CAPACITY),
            pending = state.pending || count >= state.threshold,
        )
    }

    fun isReady(state: AgentStepRotationState, boundary: RotationBoundary): Boolean =
        state.enabled && state.pending && state.successorPhase != SuccessorPhase.CREATED && boundary.isSafe

    /** Repeated preparation returns the same claim, including after serialization/restart. */
    fun prepare(
        sessionId: String,
        state: AgentStepRotationState,
        boundary: RotationBoundary,
    ): PreparedRotation {
        require(sessionId.isNotBlank())
        if (!isReady(state, boundary)) return PreparedRotation(state, null)
        // One successor per original session. No clock/randomness and no content in the id.
        val id = state.successorId ?: UUID.nameUUIDFromBytes(
            "openminis:agent-model-response-rotation:v1:$sessionId".toByteArray(Charsets.UTF_8),
        ).toString()
        return PreparedRotation(
            state.copy(successorPhase = SuccessorPhase.PREPARED, successorId = id),
            SuccessorClaim(sessionId, id),
        )
    }

    /**
     * Call ONLY after the session store confirms the exact claimed successor actually exists.
     * A duplicate-create error is not confirmation; look up and verify the successor first.
     * Creation failure needs no transition: leave PREPARED and pending intact, then retry.
     * This changes rotation bookkeeping only and never modifies/deletes the original session.
     */
    fun markSuccessorCreated(state: AgentStepRotationState, successorSessionId: String): AgentStepRotationState {
        require(state.successorPhase != SuccessorPhase.NONE && state.successorId == successorSessionId)
        return state.copy(pending = false, successorPhase = SuccessorPhase.CREATED)
    }
}
