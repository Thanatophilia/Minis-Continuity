// SPDX-License-Identifier: GPL-3.0-only
// Modified 2026-12-02.
package com.openminis.app.continuity

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.IdentityHashMap

class RotationPersistenceException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * Single-process, read-modify-commit repository for the entire session map. All instances share a
 * lock and re-read before updating; no cached map can overwrite another session's newer state.
 * Use off the main thread: synchronous commit is deliberate (persist claim BEFORE external work).
 * SharedPreferences is NOT a multi-process store. Use one application process for this API.
 * Corrupt/unknown-version state fails closed and is never silently erased or reset to defaults.
 */
class SharedPreferencesAgentStepRotationRepository(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
    )

    fun snapshot(): Map<String, AgentStepRotationState> = synchronized(lock) { readLocked().toMap() }

    fun state(sessionId: String): AgentStepRotationState = synchronized(lock) {
        require(sessionId.isNotBlank())
        readLocked()[sessionId] ?: AgentStepRotationState()
    }

    /** Allocate and durably commit BEFORE starting each new invocation, including while disabled. */
    fun allocateResponseSequence(sessionId: String): Long =
        update(sessionId, AgentStepRotation::allocateResponseSequence).latestResponseSequence

    /** Enabling captures the durable latest allocation, excluding all pre-opt-in in-flight work. */
    fun configure(
        sessionId: String,
        enabled: Boolean,
        threshold: Int? = null,
    ): AgentStepRotationState = update(sessionId) { old ->
        AgentStepRotation.configure(old, enabled, threshold ?: old.threshold)
    }

    fun recordResponse(sessionId: String, response: ModelResponseCompletion): AgentStepRotationState =
        update(sessionId) { AgentStepRotation.record(it, response) }

    /**
     * Returns a claim only AFTER a successful durable commit. A retry may return the SAME claim,
     * not a new reservation or proof of exclusive execution. The session creator must upsert by
     * claim.successorSessionId (including after a crash between actual creation and confirmation).
     * Recheck live boundary at the execution site; this store cannot lock the chat/tool scheduler.
     */
    fun prepareSuccessor(sessionId: String, boundary: RotationBoundary): SuccessorClaim? = synchronized(lock) {
        require(sessionId.isNotBlank())
        val sessions = readLocked()
        val old = sessions[sessionId] ?: AgentStepRotationState()
        val prepared = AgentStepRotation.prepare(sessionId, old, boundary)
        if (prepared.state != old) {
            sessions[sessionId] = prepared.state
            writeLocked(sessions)
        }
        prepared.claim
    }

    /**
     * Confirmation requires a session-store existence check, not a create-attempt result. Pass an
     * authoritative lookup that verifies the successor's identity AND source relationship. A false
     * result or exception leaves pending/PREPARED unchanged. Never call this on a duplicate-create
     * exception alone. The callback must not mutate this repository or acquire a reverse lock.
     */
    fun confirmSuccessorCreated(
        claim: SuccessorClaim,
        successorExists: (SuccessorClaim) -> Boolean,
    ): AgentStepRotationState = synchronized(lock) {
        require(claim.sourceSessionId.isNotBlank())
        val sessions = readLocked()
        val old = sessions[claim.sourceSessionId] ?: AgentStepRotationState()
        require(old.successorPhase != SuccessorPhase.NONE && old.successorId == claim.successorSessionId)
        if (old.successorPhase == SuccessorPhase.CREATED) return@synchronized old
        if (!successorExists(claim)) return@synchronized old
        val next = AgentStepRotation.markSuccessorCreated(old, claim.successorSessionId)
        sessions[claim.sourceSessionId] = next
        writeLocked(sessions)
        next
    }

    private fun update(
        sessionId: String,
        transition: (AgentStepRotationState) -> AgentStepRotationState,
    ): AgentStepRotationState = synchronized(lock) {
        require(sessionId.isNotBlank())
        val sessions = readLocked()
        val old = sessions[sessionId] ?: AgentStepRotationState()
        val next = transition(old)
        if (next != old) {
            sessions[sessionId] = next
            writeLocked(sessions)
        }
        next
    }

    private fun readLocked(): MutableMap<String, AgentStepRotationState> {
        checkHealthyLocked()
        try {
            val raw = preferences.getString(STATE_KEY, null) ?: return linkedMapOf()
            val root = JSONObject(raw)
            require(root.getInt("version") == SCHEMA_VERSION) { "Unsupported rotation schema" }
            val jsonSessions = root.getJSONObject("sessions")
            return linkedMapOf<String, AgentStepRotationState>().apply {
                val keys = jsonSessions.keys()
                while (keys.hasNext()) {
                    val id = keys.next()
                    require(id.isNotBlank())
                    val value = jsonSessions.getJSONObject(id)
                    val ids = value.getJSONArray("recentEventIds")
                    put(id, AgentStepRotationState(
                        enabled = value.getBoolean("enabled"),
                        threshold = value.getInt("threshold"),
                        latestResponseSequence = value.getLong("latestResponseSequence"),
                        baselineSequence = value.getLong("baselineSequence"),
                        lastCountedSequence = value.getLong("lastCountedSequence"),
                        completedResponses = value.getLong("completedResponses"),
                        recentEventIds = List(ids.length()) { ids.getString(it) },
                        pending = value.getBoolean("pending"),
                        successorPhase = SuccessorPhase.valueOf(value.getString("successorPhase")),
                        successorId = if (value.isNull("successorId")) null else value.getString("successorId"),
                    ))
                }
            }
        } catch (e: Exception) {
            throw RotationPersistenceException("Cannot read rotation state; refusing to reset it", e)
        }
    }

    private fun writeLocked(sessions: Map<String, AgentStepRotationState>) {
        checkHealthyLocked()
        val entries = JSONObject()
        sessions.toSortedMap().forEach { (id, state) ->
            entries.put(id, JSONObject().apply {
                put("enabled", state.enabled)
                put("threshold", state.threshold)
                put("latestResponseSequence", state.latestResponseSequence)
                put("baselineSequence", state.baselineSequence)
                put("lastCountedSequence", state.lastCountedSequence)
                put("completedResponses", state.completedResponses)
                put("recentEventIds", JSONArray(state.recentEventIds))
                put("pending", state.pending)
                put("successorPhase", state.successorPhase.name)
                put("successorId", state.successorId ?: JSONObject.NULL)
            })
        }
        val raw = JSONObject().put("version", SCHEMA_VERSION).put("sessions", entries).toString()
        try {
            if (!preferences.edit().putString(STATE_KEY, raw).commit()) {
                throw RotationPersistenceException("Rotation state commit failed")
            }
        } catch (e: Exception) {
            // Android may update its memory cache even when commit fails. Do not expose that cache
            // as durable state via THIS OR ANOTHER repository wrapping this same preferences object.
            failedStores.add(preferences)
            throw RotationPersistenceException("Rotation persistence failed; restart required before retry", e)
        }
    }

    private fun checkHealthyLocked() {
        if (preferences in failedStores) {
            throw RotationPersistenceException("Rotation store has an unconfirmed write; restart required")
        }
    }

    companion object {
        const val PREFERENCES_NAME = "agent_step_rotation"
        const val STATE_KEY = "session_map"
        private const val SCHEMA_VERSION = 1
        private val lock = Any()
        private val failedStores: MutableSet<SharedPreferences> =
            Collections.newSetFromMap(IdentityHashMap<SharedPreferences, Boolean>())
    }
}
