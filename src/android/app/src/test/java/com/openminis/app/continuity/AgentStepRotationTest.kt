// SPDX-License-Identifier: GPL-3.0-only
// Modified 2026-12-02.
package com.openminis.app.continuity

import org.junit.Assert.*
import org.junit.Test

class AgentStepRotationTest {
    private val safe = RotationBoundary(runningTurn = false, lastTurnOutcome = ResponseOutcome.COMPLETED)
    private fun enabled(threshold: Int = 90) =
        AgentStepRotation.configure(AgentStepRotationState(), true, threshold)
    private fun next(state: AgentStepRotationState, outcome: ResponseOutcome = ResponseOutcome.COMPLETED): AgentStepRotationState {
        val allocated = AgentStepRotation.allocateResponseSequence(state)
        return AgentStepRotation.record(allocated, ModelResponseCompletion("response-${allocated.latestResponseSequence}", allocated.latestResponseSequence, outcome))
    }
    private fun pending() = next(enabled(1))

    @Test fun `defaults are opt out with threshold 90 and conservative readiness`() {
        val state = AgentStepRotationState()
        assertFalse(state.enabled)
        assertEquals(90, state.threshold)
        assertEquals(0L, state.completedResponses)
        assertEquals(0L, state.latestResponseSequence)
        assertFalse(state.pending)
        assertEquals(SuccessorPhase.NONE, state.successorPhase)
        assertFalse(AgentStepRotation.isReady(state, safe))
        assertFalse(AgentStepRotation.isReady(pending(), RotationBoundary()))
    }

    @Test fun `opt in baseline excludes history and already allocated in flight response`() {
        var state = AgentStepRotationState()
        repeat(5) { state = next(state) }
        state = AgentStepRotation.allocateResponseSequence(state) // invocation 6 started while disabled
        state = AgentStepRotation.configure(state, true)
        assertEquals(6L, state.baselineSequence)
        state = AgentStepRotation.record(state, ModelResponseCompletion("response-6", 6, ResponseOutcome.COMPLETED))
        assertEquals(0L, state.completedResponses)
        assertEquals(1L, next(state).completedResponses)
    }

    @Test fun `response 89 is not pending response 90 is pending without interrupting`() {
        var state = enabled()
        repeat(89) { state = next(state) }
        assertEquals(89L, state.completedResponses)
        assertFalse(state.pending)
        state = next(state)
        assertEquals(90L, state.completedResponses)
        assertTrue(state.pending)
        assertEquals(SuccessorPhase.NONE, state.successorPhase)
        assertFalse(AgentStepRotation.isReady(state, safe.copy(runningTurn = true)))
        assertTrue(AgentStepRotation.isReady(state, safe))
        assertEquals(91L, next(state).completedResponses) // never stop an active turn
    }

    @Test fun `one response with many tools and terminal text response each count once`() {
        var state = enabled()
        state = AgentStepRotation.allocateResponseSequence(state)
        val toolBearingResponse = ModelResponseCompletion("tools-a-b-c", 1, ResponseOutcome.COMPLETED)
        repeat(4) { state = AgentStepRotation.record(state, toolBearingResponse) }
        assertEquals(1L, state.completedResponses)
        state = next(state) // no tool event needed: terminal text is still a model response
        assertEquals(2L, state.completedResponses)
    }

    @Test fun `failed cancelled and incomplete responses never count`() {
        var state = enabled()
        listOf(ResponseOutcome.FAILED, ResponseOutcome.CANCELLED, ResponseOutcome.INCOMPLETE).forEach {
            state = next(state, it)
        }
        assertEquals(0L, state.completedResponses)
        assertFalse(state.pending)
        assertEquals(1L, next(state).completedResponses)
    }

    @Test fun `dedupe rejects same id even with newer ordinal and is bounded with replay watermark`() {
        var state = enabled(1000)
        repeat(300) { state = next(state) }
        assertEquals(300L, state.completedResponses)
        assertEquals(AgentStepRotationState.DEDUPE_CAPACITY, state.recentEventIds.size)
        assertFalse("response-1" in state.recentEventIds)
        assertEquals(state, AgentStepRotation.record(state, ModelResponseCompletion("response-1", 1, ResponseOutcome.COMPLETED)))
        state = AgentStepRotation.allocateResponseSequence(state)
        assertEquals(state, AgentStepRotation.record(state, ModelResponseCompletion("response-300", 301, ResponseOutcome.COMPLETED)))
        assertEquals(state, AgentStepRotation.record(state, ModelResponseCompletion("different-id", 300, ResponseOutcome.COMPLETED)))
    }

    @Test fun `every unsafe boundary defers pending without changing it`() {
        val state = pending()
        val blocked = listOf(
            safe.copy(runningTurn = true), safe.copy(activeTools = 1),
            safe.copy(queuedAcceptedPrompts = 1), safe.copy(userAsk = true),
            safe.copy(pendingBackgroundSubagents = 1),
            safe.copy(lastTurnOutcome = ResponseOutcome.FAILED),
            safe.copy(lastTurnOutcome = ResponseOutcome.CANCELLED),
            safe.copy(lastTurnOutcome = ResponseOutcome.INCOMPLETE),
        )
        blocked.forEach { boundary ->
            assertFalse(AgentStepRotation.isReady(state, boundary))
            assertEquals(PreparedRotation(state, null), AgentStepRotation.prepare("source", state, boundary))
        }
        assertTrue(AgentStepRotation.isReady(state, safe))
    }

    @Test fun `prepare is deterministic and failure leaves pending until actual confirmation`() {
        val original = pending()
        val prepared = AgentStepRotation.prepare("source", original, safe)
        assertNotNull(prepared.claim)
        assertTrue(prepared.state.pending)
        assertEquals(SuccessorPhase.PREPARED, prepared.state.successorPhase)
        assertEquals(prepared, AgentStepRotation.prepare("source", prepared.state, safe))
        assertEquals(prepared.claim, AgentStepRotation.prepare("source", original, safe).claim)
        assertNotEquals(prepared.claim, AgentStepRotation.prepare("other", original, safe).claim)
        val created = AgentStepRotation.markSuccessorCreated(prepared.state, prepared.claim!!.successorSessionId)
        assertEquals(SuccessorPhase.CREATED, created.successorPhase)
        assertFalse(created.pending)
        assertEquals(created, AgentStepRotation.markSuccessorCreated(created, prepared.claim.successorSessionId))
        assertNull(AgentStepRotation.prepare("source", created, safe).claim)
        assertEquals(1L, next(created).completedResponses)
        assertEquals(1L, original.completedResponses) // immutable original
    }

    @Test fun `disable preserves pending claim and reenabling excludes disabled work`() {
        val prepared = AgentStepRotation.prepare("source", pending(), safe).state
        var state = AgentStepRotation.configure(prepared, false)
        assertTrue(state.pending)
        assertNull(AgentStepRotation.prepare("source", state, safe).claim)
        repeat(3) { state = next(state) }
        state = AgentStepRotation.configure(state, true)
        assertEquals(4L, state.baselineSequence)
        assertEquals(1L, state.completedResponses)
        assertEquals(prepared.successorId, AgentStepRotation.prepare("source", state, safe).claim!!.successorSessionId)
    }

    @Test fun `threshold changes never clear pending and lower threshold can request rotation`() {
        var state = enabled()
        repeat(3) { state = next(state) }
        state = AgentStepRotation.configure(state, true, 3)
        assertTrue(state.pending)
        assertTrue(AgentStepRotation.configure(state, true, 500).pending)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `unallocated ordinal is rejected`() {
        AgentStepRotation.record(enabled(), ModelResponseCompletion("not-allocated", 1, ResponseOutcome.COMPLETED))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `wrong successor cannot complete a claim`() {
        AgentStepRotation.markSuccessorCreated(AgentStepRotation.prepare("source", pending(), safe).state, "wrong")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `nonpositive threshold rejected`() { AgentStepRotation.configure(AgentStepRotationState(), true, 0) }

    @Test(expected = IllegalArgumentException::class)
    fun `negative boundary counts rejected`() { safe.copy(activeTools = -1) }

    @Test(expected = ArithmeticException::class)
    fun `allocation overflow fails rather than reusing an ordinal`() {
        AgentStepRotation.allocateResponseSequence(AgentStepRotationState(latestResponseSequence = Long.MAX_VALUE))
    }
}
