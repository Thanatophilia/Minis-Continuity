// SPDX-License-Identifier: GPL-3.0-only
// Modified 2026-12-02.
package com.openminis.app.continuity

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class SharedPreferencesAgentStepRotationRepositoryTest {
    private val safe = RotationBoundary(runningTurn = false, lastTurnOutcome = ResponseOutcome.COMPLETED)
    private fun repo(fake: RotationPreferencesFake) = SharedPreferencesAgentStepRotationRepository(fake.preferences)
    private fun complete(repository: SharedPreferencesAgentStepRotationRepository, id: String = "source"): ModelResponseCompletion {
        val sequence = repository.allocateResponseSequence(id)
        return ModelResponseCompletion("response-$sequence", sequence, ResponseOutcome.COMPLETED).also {
            repository.recordResponse(id, it)
        }
    }
    private fun pending(fake: RotationPreferencesFake): SharedPreferencesAgentStepRotationRepository = repo(fake).also {
        it.configure("source", true, threshold = 1)
        complete(it)
    }
    private fun expectPersistenceFailure(action: () -> Unit) {
        try { action(); fail("Expected persistence failure") } catch (_: RotationPersistenceException) { }
    }

    @Test fun `empty store is disabled and read does not write`() {
        val fake = RotationPreferencesFake()
        assertEquals(AgentStepRotationState(), repo(fake).state("source"))
        assertTrue(repo(fake).snapshot().isEmpty())
        assertEquals(0, fake.commits)
    }

    @Test fun `allocator persists while disabled and continues across restart`() {
        val fake = RotationPreferencesFake()
        val repository = repo(fake)
        assertEquals(1L, repository.allocateResponseSequence("source"))
        assertEquals(2L, repository.allocateResponseSequence("source"))
        assertFalse(repository.state("source").enabled)
        val restarted = repo(fake.restart())
        assertEquals(3L, restarted.allocateResponseSequence("source"))
        assertEquals(3L, restarted.state("source").latestResponseSequence)
        assertEquals(1L, restarted.allocateResponseSequence("other"))
    }

    @Test fun `enable baseline excludes durable pre opt in in flight allocation`() {
        val fake = RotationPreferencesFake()
        val repository = repo(fake)
        val historical = complete(repository)
        val inFlight = repository.allocateResponseSequence("source")
        val restarted = repo(fake.restart())
        assertEquals(inFlight, restarted.configure("source", true).baselineSequence)
        restarted.recordResponse("source", historical)
        restarted.recordResponse("source", ModelResponseCompletion("pre-opt-in", inFlight, ResponseOutcome.COMPLETED))
        assertEquals(0L, restarted.state("source").completedResponses)
        complete(restarted)
        assertEquals(1L, restarted.state("source").completedResponses)
    }

    @Test fun `threshold and bounded dedupe survive actual disk snapshot reload`() {
        val fake = RotationPreferencesFake()
        var repository = repo(fake)
        repository.configure("source", true)
        repeat(89) { complete(repository) }
        val restartFake = fake.restart()
        repository = repo(restartFake)
        assertFalse(repository.state("source").pending)
        val event = complete(repository)
        assertTrue(repository.state("source").pending)
        repository = repo(restartFake.restart())
        val persisted = repository.snapshot()["source"]!!
        assertEquals(90L, persisted.completedResponses)
        assertTrue(persisted.pending)
        assertEquals(persisted, repository.recordResponse("source", event))
    }

    @Test fun `completed event and its dedupe ids round trip across restart`() {
        val fake = RotationPreferencesFake()
        val repository = repo(fake)
        repository.configure("source", true)
        val event = complete(repository)
        val restarted = repo(fake.restart())
        val before = restarted.state("source")
        assertEquals(listOf(event.eventId), before.recentEventIds)
        assertEquals(before, restarted.recordResponse("source", event))
    }

    @Test fun `prepared claim is committed before caller gets it and reused after restart`() {
        val fake = RotationPreferencesFake()
        val repository = pending(fake)
        fake.beforeCommit = { assertEquals(SuccessorPhase.NONE, repo(fake.restart()).state("source").successorPhase) }
        val claim = repository.prepareSuccessor("source", safe)!!
        assertEquals(SuccessorPhase.PREPARED, repo(fake.restart()).state("source").successorPhase)
        fake.beforeCommit = null
        val restarted = repo(fake.restart())
        assertEquals(claim, restarted.prepareSuccessor("source", safe))
        assertTrue(restarted.state("source").pending)
        assertEquals(1L, restarted.state("source").completedResponses)
    }

    @Test fun `create failure duplicate and restart never clear pending without existence confirmation`() {
        val fake = RotationPreferencesFake()
        var repository = pending(fake)
        val claim = repository.prepareSuccessor("source", safe)!!
        assertTrue(repository.confirmSuccessorCreated(claim) { false }.pending)
        try {
            repository.confirmSuccessorCreated(claim) { throw IllegalStateException("duplicate-create is not existence") }
            fail("Expected simulated lookup failure")
        } catch (_: IllegalStateException) { }
        repository = repo(fake.restart())
        assertEquals(claim, repository.prepareSuccessor("source", safe))
        assertTrue(repository.state("source").pending)
        val created = repository.confirmSuccessorCreated(claim) { it == claim }
        assertEquals(SuccessorPhase.CREATED, created.successorPhase)
        assertFalse(created.pending)
        assertEquals(created, repository.confirmSuccessorCreated(claim) { error("already confirmed") })
        assertNull(repository.prepareSuccessor("source", safe))
        assertEquals(1L, repository.state("source").completedResponses)
        assertTrue(repository.snapshot().containsKey("source")) // old session bookkeeping retained
        assertFalse(repository.snapshot().containsKey(claim.successorSessionId))
    }

    @Test fun `crash after actual creation before bookkeeping retries same id and completes once`() {
        val fake = RotationPreferencesFake()
        val repository = pending(fake)
        val claim = repository.prepareSuccessor("source", safe)!!
        val actualSessions = mutableSetOf("source")
        actualSessions += claim.successorSessionId
        // Simulated process death BEFORE confirming. Existing successor is adopted, never duplicated.
        val restartFake = fake.restart()
        val restarted = repo(restartFake)
        val retry = restarted.prepareSuccessor("source", safe)!!
        assertEquals(claim, retry)
        actualSessions += retry.successorSessionId
        assertEquals(2, actualSessions.size)
        restarted.confirmSuccessorCreated(retry) { it.successorSessionId in actualSessions }
        val again = repo(restartFake.restart())
        assertEquals(SuccessorPhase.CREATED, again.state("source").successorPhase)
        assertFalse(again.state("source").pending)
        assertTrue("source" in actualSessions)
    }

    @Test fun `unsafe boundary cannot persist or issue a new claim`() {
        val fake = RotationPreferencesFake()
        val repository = pending(fake)
        val commits = fake.commits
        assertNull(repository.prepareSuccessor("source", safe.copy(userAsk = true)))
        assertNull(repository.prepareSuccessor("source", safe.copy(pendingBackgroundSubagents = 1)))
        assertEquals(commits, fake.commits)
        assertTrue(repository.state("source").pending)
    }

    @Test fun `different repository instances never overwrite other sessions`() {
        val fake = RotationPreferencesFake()
        val first = repo(fake)
        val second = repo(fake)
        first.configure("a", true, 2)
        second.configure("b", true, 5)
        complete(first, "a")
        complete(second, "b")
        assertEquals(setOf("a", "b"), first.snapshot().keys)
        assertEquals(1L, first.state("a").completedResponses)
        assertEquals(1L, first.state("b").completedResponses)
        assertEquals(2, first.state("a").threshold)
        assertEquals(5, first.state("b").threshold)
    }

    @Test fun `concurrent allocation is atomic and independent per session`() {
        val fake = RotationPreferencesFake()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val jobs = List(100) { Callable { repo(fake).allocateResponseSequence("same") } }
            val ordinals = pool.invokeAll(jobs).map { it.get() }.sorted()
            assertEquals((1L..100L).toList(), ordinals)
            assertEquals(100L, repo(fake.restart()).state("same").latestResponseSequence)
        } finally { pool.shutdownNow() }
    }

    @Test fun `bounded durable ids reject old replay after window eviction`() {
        val fake = RotationPreferencesFake()
        val repository = repo(fake)
        repository.configure("source", true, 999)
        repeat(270) { complete(repository) }
        val restarted = repo(fake.restart())
        val state = restarted.state("source")
        assertEquals(256, state.recentEventIds.size)
        assertEquals(state, restarted.recordResponse("source", ModelResponseCompletion("response-1", 1, ResponseOutcome.COMPLETED)))
    }

    @Test fun `failed claim commit returns no claim and all wrappers fail closed`() {
        val fake = RotationPreferencesFake()
        val repository = pending(fake)
        fake.failCommit = true
        expectPersistenceFailure { repository.prepareSuccessor("source", safe) }
        expectPersistenceFailure { repository.state("source") }
        expectPersistenceFailure { repo(fake).prepareSuccessor("source", safe) }
        // Memory may contain PREPARED, disk does not; only a new process may trust the disk again.
        val restarted = repo(fake.restart())
        assertEquals(SuccessorPhase.NONE, restarted.state("source").successorPhase)
        assertTrue(restarted.state("source").pending)
        assertNotNull(restarted.prepareSuccessor("source", safe))
    }

    @Test fun `failed allocation does not return an ordinal and restart does not invent one`() {
        val fake = RotationPreferencesFake()
        val repository = repo(fake)
        assertEquals(1L, repository.allocateResponseSequence("source"))
        fake.throwCommit = true
        expectPersistenceFailure { repository.allocateResponseSequence("source") }
        expectPersistenceFailure { repo(fake).allocateResponseSequence("source") }
        assertEquals(2L, repo(fake.restart()).allocateResponseSequence("source"))
    }

    @Test fun `failed completion commit leaves prepared pending on durable disk`() {
        val fake = RotationPreferencesFake()
        val repository = pending(fake)
        val claim = repository.prepareSuccessor("source", safe)!!
        fake.failCommit = true
        expectPersistenceFailure { repository.confirmSuccessorCreated(claim) { true } }
        val restarted = repo(fake.restart())
        assertTrue(restarted.state("source").pending)
        assertEquals(SuccessorPhase.PREPARED, restarted.state("source").successorPhase)
        assertEquals(claim, restarted.prepareSuccessor("source", safe))
    }

    @Test fun `corrupt and unsupported data fail closed and remain untouched`() {
        listOf("not json", "{\"version\":999,\"sessions\":{}}", "{\"version\":1,\"sessions\":{\"bad\":{}}}").forEach { raw ->
            val fake = RotationPreferencesFake(mapOf(SharedPreferencesAgentStepRotationRepository.STATE_KEY to raw))
            expectPersistenceFailure { repo(fake).state("source") }
            expectPersistenceFailure { repo(fake).configure("source", true) }
            assertEquals(raw, fake.disk[SharedPreferencesAgentStepRotationRepository.STATE_KEY])
            assertEquals(0, fake.commits)
        }
    }

    @Test fun `JSON uses only metadata and preserves session ids with JSON delimiters`() {
        val fake = RotationPreferencesFake()
        val repository = repo(fake)
        val id = "session-\"\\\n中文"
        repository.configure(id, true)
        complete(repository, id)
        val reloaded = repo(fake.restart())
        assertEquals(1L, reloaded.state(id).completedResponses)
        val root = JSONObject(fake.disk[SharedPreferencesAgentStepRotationRepository.STATE_KEY]!!)
        assertEquals(1, root.getInt("version"))
        assertEquals(setOf(id), reloaded.snapshot().keys)
        assertEquals(1L, root.getJSONObject("sessions").getJSONObject(id).getLong("latestResponseSequence"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `wrong claim cannot run successor lookup`() {
        val fake = RotationPreferencesFake()
        val repository = pending(fake)
        val claim = repository.prepareSuccessor("source", safe)!!
        repository.confirmSuccessorCreated(claim.copy(successorSessionId = "other")) { error("must not run") }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `blank source id rejected`() { repo(RotationPreferencesFake()).allocateResponseSequence(" ") }
}
