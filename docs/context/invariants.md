---
type: Domain
---

# Orchestrator session invariants

Scope: Slack and Discord ingress through `Inbox`, `TurnCoordinator`, and the `SidekickAgent` boundary. See [turn flow](turn-flow.md) for the full sequence and [terminology](terminology.md) for the domain model.

## 1. At most one active turn per session

- **Guarantee:** Zero is valid. From batch dispatch until the handler exits, including delivery, persistence, and cleanup, the same session UID cannot start another turn. Different UIDs can run independently. This is a process-local guarantee for the chat Inbox.
- **Why:** One turn owns the session's active work and outcome at a time without blocking unrelated sessions.
- **How:** `Inbox.consume` awaits `runBatch` before taking another batch for that UID. The handler runs outside the Inbox mutex.

## 3. Going idle is atomic with respect to enqueue

- **Guarantee:** An enqueue racing the consumer's final empty drain either reaches that consumer or starts a new one. An empty steering drain leaves the consumer in place.
- **Why:** If enqueue saw an owner that had already decided to exit, the new message could sit untouched until another arrival.
- **How:** `consume` drains and removes the owner on empty under the same mutex as `enqueue`. Its exit cleanup removes only its own registration, so it cannot evict a replacement.

## 6. One logical agent belongs to one session

- **Guarantee:** The logical agent and session are one-to-one. A session may run many turns over time. Each `SidekickAgent` instance runs one turn.
- **Why:** History and continuity follow the session even when no turn is running.
- **How:** `SessionManager` loads and saves by `ConversationId`. `KoogAgentTurnExecutor` constructs a fresh `SidekickAgent` for each execution, using the session's UID and a separate `turnId` for the work.

## 8. A session has at most one chat UI

- **Guarantee:** A chat session has one chat; a headless session can have none. A source subscription routes input and does not itself define another UI. A non-chat source can be shared across sessions without adding a chat.
- **Why:** The chat is the user-facing view of session history. Input routes can change independently of that history and UI.
- **How:** Normal chat admission derives a canonical chat identity. `subscriptions` stores `(source_type, source_key, session_id)` separately. Its partial unique index enforces one session per chat source; the one-UI-per-session rule is a domain/admission rule, not a reverse uniqueness constraint in SQLite.

## 10. Every Slack chat is a thread, including a DM

- **Guarantee:** A root mention or root DM uses its own `ts` as the session thread; replies use `thread_ts`. Each root DM is independent. Legacy channel-wide DM history is left in place and is not loaded by new roots.
- **Why:** A root and its replies share continuity while another root in the same Slack channel can start independent work.
- **How:** Admission and `TurnFactory.interactive` use the thread root or the message ID. For example, root `(D123, ts=M1, thread_ts=null)` and reply `(D123, ts=M2, thread_ts=M1)` use UID `D123:M1` and source `slack:Thread` / `D123:M1`. Generic DM handlers take roots; the Slack Assistant path takes threaded DMs. See [Slack thread identifiers](interfaces/slack/slack.md#thread-identifiers).

## 14. Projectless sessions are outside normal chat dispatch

- **Guarantee:** `Session.projectId` is nullable for isolated non-chat execution, such as headless task sessions. Waking a projectless session does not dispatch its queued input. Scheduled automations are project-linked but use a fresh headless session for each run.
- **Why:** Neither isolated work nor scheduled output should inherit a live chat's history or steering.
- **How:** Inbox needs a Project to select a chat adapter. `RunAutomationUsecase` creates a new session and sets up [standalone delivery to the owning channel](tools/automations.md#scheduled-execution) before calling `TurnCoordinator.runAutomation`, without chat subscription, participation, or Inbox steering/Stop.

## 17. The session's project determines its chat platform

- **Guarantee:** The platform is independent of the incoming event type. Turns on a platform share its adapter for history and tools. Per-turn lifecycle and delivery state belong to the turn.
- **Why:** Subscriptions determine which events reach the session. They cannot select a different UI or change another turn's progress state.
- **How:** `Inbox.consume` resolves UID → `Session.projectId` → `Project.adapter` → `ChatPlatformAdapterFactory.find` once per consumer. `TurnFactory.interactive` creates a fresh `OutputChannel` from the project's platform and the first valid event in each batch.

## 19. Each pending row can be consumed only once, in enqueue order

- **Guarantee:** Within a session, a row can enter an initial batch, enter steering, or be discarded by Stop. It cannot appear in two drains. Ordering follows insertion, regardless of source timestamps.
- **Why:** Reading the same message again could cause a second response. Source timestamps can disagree with local arrival order.
- **How:** `SqliteInboxRepository.drain` uses transactional `DELETE … RETURNING` scoped to `session_id` and sorts by row ID. The deletion commits before handling, so successful execution is not guaranteed.

## 30. Slack controls the native Stop button

- **Guarantee:** Sidekick reports activity. Slack controls button visibility and sends the `agent_session_stopped` event when subscribed.
- **Why:** The button can appear or disappear independently of local execution. Its visibility cannot establish whether a turn is running.
- **How:** `SlackTurnLifecycle.progress` sets and renews `processing` for the thread via `agents.sessions.setStatus`. Ending activity cancels renewal and requests `active`.
