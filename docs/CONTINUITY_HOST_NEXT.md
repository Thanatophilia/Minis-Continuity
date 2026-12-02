# Native continuity: next integration gates

Modified 2026-12-02. Engineering notes for the unofficial fork; not a claim of implemented behavior.

## Current boundary

The host can opt in to counting completed primary model responses. The counter only marks pending at 90; it never creates a session, generates a summary, or navigates. Helpers and compact/summary provider calls do not traverse its primary loop hooks. Scheduled prefilled tool actions are not model responses; subsequent real model invocations are counted normally.

Do not turn on automatic successor creation merely by observing `pending` or `!isStreaming`.

## Storage must be non-destructive and idempotent

- `ChatDao.insertSession` currently uses REPLACE. It is not insert-if-absent: session foreign keys cascade into messages and compact markers. Never use repeated REPLACE to implement deterministic successor creation.
- `ChatRepository.createSession` currently generates random IDs. Add a separate transactional, specified-ID creation path with durable source provenance and seed/ready verification, using IGNORE/ABORT rather than replacing an existing successor.
- Existing `parentSessionId` means hidden subagent ownership; do not repurpose it as continuity ancestry.
- Preserve modelId, modelBinding (including model-group binding), memoryEnabled, thinkingOverride, folderId and appropriate category. Reset lifecycle fields. Session-level skill/MCP overrides need copy semantics, not their existing rename/move APIs; these stores are separate databases.
- A claim in SharedPreferences is an identity, not an execution lock. Confirm CREATED only after verifying the actual claimed successor and its complete seed. Do not block on Room from inside the synchronous preference confirmation callback.

## Safe handoff needs admission reservation

Check the full completed-run boundary, not the individual response counter hook. Include run/setup/drain/cleanup, compaction, foregroundTools, accepted prompt queue, userAsk recovery/delivery, pending history patches, and subagent callback delivery.

Two known gaps must be closed before automatic rotation:

1. AgentJobRegistry publishes terminal state before dispatching the parent callback. A zero active-child count does not prove callback delivery is complete.
2. A resolved/consumed userAsk may still be delivering its answer and patching history.

Register delivery-in-flight before clearing pending status. Coordinate new prompt admission with a session generation/reservation. Recheck after asynchronous summarization; new accepted work invalidates the candidate rather than being abandoned or redirected silently.

## Summarization must not mutate the source

`runCompactNow` is not an awaitable, side-effect-free summary service. It writes source markers/UI state and resumes queues. Extract/reuse the bounded `generateCompactSummary*` implementation, including timeout/budget/fallback behavior, without compacting the source as a side effect.

Existing compact input truncates text/tool payloads; do not describe its output as lossless history. Keep the original history. A compact marker anchored to a source message cannot simply be moved to an empty successor: request context building expects that anchor to exist locally. Persist and explicitly load a successor continuity seed instead.

## Navigation belongs to the scaffold

`ChatViewModelStore.activeSessionId` alone does not prove the source chat is visible. ChatSplitScaffold owns selectedSessionId and detail navigation, while outer navigation may be showing Settings/Terminal. Use a main-thread compare-and-switch of canonical source ID, visible destination and selection generation at execution time. Creating a successor in the background must not steal focus.

## Required regression coverage

- Duplicate claims and crash after creation before preference confirmation do not replace existing messages or create another successor.
- Empty seed, provenance conflict, incomplete history read, summary failure and partial setting-copy never become CREATED.
- New prompts, queued tools, cancellation, compaction, deferred answers and pending callbacks block rotation during every delivery window.
- All effective model/session settings are inherited while the source remains unchanged.
- Switching away, backgrounding, draft aliases and tablet pane routing never trigger a stale navigation.

A full host compile and app/device tests are separate gates from isolated policy tests.
