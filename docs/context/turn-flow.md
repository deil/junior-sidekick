---
type: Domain
---

# Turn Flow

Sidekick processing is easiest to reason about as durable `Session` state plus a series of `Turn`s.

A chat message can start a new session or continue an existing one. Each resolved session UID has one Inbox consumer. It drains that session's admitted input in enqueue order. Each batch triggers one turn: record all inputs, decide participation once, run Koog when needed, deliver one reply, and record the outcome for every input.

## Core model

`Session` is continuity:

- Persisted and loaded across turns.
- Identified by `ConversationId(channelId, threadId)`.
- Owns `ConversationState`: messages, compactions, intelligence level, and inflight metadata.
- Managed by `SessionManager`.
- Stored through the `ConversationStateStore` port.

`Turn` is work:

- Triggered by one or more admitted `ChatMessageEvent` values.
- Belongs to exactly one session.
- Starts after `ReceiveChatMessageUsecase.execute()` admits and enqueues the message.
- Has `TurnContext`: conversation id, turn id, `lastMessageId`, session files, prior session history, and compactions.
- Carries the session intelligence level for this turn: `normal` by default, or `ultrathink` after the conversation has opted in.
- Ends when Sidekick records one assistant reply for all batch messages or marks them skipped.

## Processing stages

```text
Slack event
  |
  v
Slack adapter
  |
  | converts Slack payloads into:
  | - ChatConversationId
  | - IncomingMessage
  |
  v
Ingress admission (ReceiveChatMessageUsecase)
  |
  | resolves target session, handles live unsubscribe,
  | discovers project, subscribes, records author, enqueues:
  | - Enqueued(conversationId)
  | - Unsubscribed
  | - Ignored
  | - ProjectDiscoveryFailed
  |
  v
Turn processing
  |
  +-- resolve project context
  |     |
  |     | configuration error: deliver failure response and finish with session history unchanged
  |     v
  |   ProjectContext snapshot
  |
  +-- explicit skill invocation preprocessing
  |     |
   |     | detect user-invocable skill request on each batch message
  |     | materialize SessionMessage.explicitSkillInvocation before persistence
  |     v
  |
   +-- SessionManager.recordIncomingMessages
  |     |
  |     | load or create ConversationState
  |     | seed Slack history if allowed and local state is empty
   |     | record all current batch messages
  |     | compact context if needed
  |     | save ConversationState
  |     v
  |   TurnContext
  |
   +-- TurnParticipation
  |     |
  |     | deterministic participation decision
   |     | selected ParticipationClassifier for ambiguous passive turns
  |     v
  |   TurnParticipationDecision
  |
  +-- Skip
  |     |
  |     v
   |   SessionManager.markMessagesSkipped
  |     |
  |     v
  |   turn complete
  |
  +-- Respond
        |
        v
       TurnCoordinator calls AgentTurnExecutor.execute
        |
        +-- success: Koog returns reply text
        |     |
        |     v
       ResponseDelivery.deliver
        |     |
        |     v
      SessionManager.recordAssistantReply
        |     |
        |     v
        |   turn complete
        |
        +-- agent/model failure:
              |
              v
            post temporary failure reply
              |
              v
             SessionManager.markMessagesSkipped(reason=AGENT_FAILURE)
              |
              v
      turn complete
```

This is not just a list of filters. It is staged conversion with stop points. Filters decide whether processing continues. Continuing stages translate data into the next stage's language.

## Stage responsibilities

### Slack adapter

The adapter owns Slack-specific work:

- Event acknowledgement.
- Deduplication by `channel + ts`.
- Ignoring Sidekick's own messages.
- Ignoring Slack `message.*` events whose mention is owned by `app_mention`.
- Mapping Slack payloads to `IncomingMessage` and `ChatConversationId`.

Application code should not need raw Slack payloads after this stage.

### Ingress admission

`ReceiveChatMessageUsecase` admits individual messages before queueing.

It returns:

- `Result.Enqueued(conversationId)`
- `Result.Unsubscribed`
- `Result.Ignored`
- `Result.ProjectDiscoveryFailed`

Admission selects the session, handles live explicit-mention unsubscribe commands immediately outside queued work, discovers or loads the channel's Project, subscribes invited sessions, and records each accepted message's author before enqueueing. A Slack root mention or root DM creates a session from the message id. A Slack thread message maps to the session for its thread root.

### Turn output

`application.turn.TurnFactory` takes a `ChatPlatform` key and a source event for interactive turns and reply-only delivery, or a destination for automation. `DefaultTurnFactory` in `interfaces` assembles lifecycle and delivery using Slack's `MethodsClient` or Discord's JDA. `ChatPlatformAdapterFactory` resolves the shared adapters for history and tools; `ChatPlatformAdapter` has no turn construction, lifecycle, or delivery methods.

The first valid event fixes the interactive reply and progress target, and the source channel for Discord history reads. Slack uses the event's thread root or message ID. Discord can use the sender ID to reopen a DM. Steering leaves the target and history scope in place. Lifecycle reactions use each event's original source, and file ingestion uses the session's workspace.

### Session recording

The coordinator resolves [project context](project-context.md) before message preparation,
compaction, recording, and participation. Recording receives the resolved snapshot.

Explicit skill invocation preprocessing runs on each live batch message before session recording and stores the result on `SessionMessage.explicitSkillInvocation`. Seeded history is not preprocessed for skill invocation. The five-file limit applies separately to each live message.

`SessionManager.recordIncomingMessages` is the persistence boundary after preprocessing.

The coordinator compacts prior context once. Recording locks the session, loads or creates `ConversationState`, optionally seeds Slack history, upserts every batch message and its files, and saves once. It returns a `RecordedTurn` containing the ordered messages and one `TurnContext`, with all current input IDs excluded from prior history.

Seeded messages are context. The batch is current turn input, in enqueue order. `lastMessageId` still identifies the latest input by message timestamp, and persisted session history remains chronological.

### Turn participation

`TurnParticipation` decides whether Sidekick should respond during an admitted turn. It returns `Respond` or `Skip`.

An attachment-only message is not empty. File-only DMs can trigger a response; passive thread messages still follow the usual participation rules.

Any explicit mention in the batch responds. Other deterministic checks apply per message:

- Explicit mentions reply.
- Empty messages skip.
- Messages directed at another Slack user skip.
- Acknowledgments skip.
- Passive non-private turns without assistant history skip.

Private assistant messages do not require prior assistant history. They are allowed to proceed even when the session has no assistant messages yet.

Any deterministic `Respond` makes the batch respond; all deterministic skips make it skip. Otherwise, `ParticipationClassifier` receives every batch message and author with shared prior history, and makes one model call.

Based on `agent.participation.provider`, Sidekick picks up one of the following:
- `LlmParticipationClassifier`: `llm` (default).
- `JevParticipationClassifier`: `jev`.

### Agent turn

`TurnCoordinator` calls `AgentTurnExecutor.execute(turn, output, inbox)` once per responding chat turn or automation run. A skipped turn creates no agent. The production implementation, `KoogAgentTurnExecutor`, constructs a fresh `SidekickAgent` with the turn context, `AgentInbox`, and `OutputChannel`. The output holds the shared adapter, delivery, and lifecycle for this execution.

`agent.run(turn.input)` starts execution with the batch that triggered the turn. `RecordedTurn.input` contains only inputs consumed by this turn and grows as `AgentInbox` supplies steering. Earlier messages live in `turn.context.conversation.history`.

Each batch message becomes a separate Koog user message with its author, attachments, and skill invocation. All are appended before one model request. Shared context appears only in the first user message. A single-author batch includes requester metadata there; multi-author batches omit it and use a null MCP execution identity. One agent run processes the full batch.

### Steering during execution

After a complete tool batch, the strategy takes pending input through `AgentInbox`, appends all tool results followed by new user messages, and requests the next model response. An empty drain leaves the session consumer in place. Initial model requests and final-text responses do not drain input; without a [Stop](#stop), messages arriving after the final drain remain for the next turn.

`TurnCoordinator` checks `inbox.stopRequested(sessionUid)` at the agent's checkpoints and takes steering input through `inbox.drain(sessionUid)`. It decodes `chat:Message` items on both paths. A nonempty steering batch produces an updated `RecordedTurn`.

For each steering message, the coordinator prepares files and skill invocation, records the message through `SessionManager.appendIncomingMessages` under the existing turn ID, and adds processing reactions. Steering bypasses participation classification, including deterministic checks; subscription-command semantics are not separately implemented for steering.

The requester identity and MCP connections remain those of the initial batch. New user prompts omit shared context and requester metadata. Tools keep the same `TurnContext` instance, with its live `lastMessageId` and `sessionFiles` refreshed before the next model request. Successful reply recording and agent-failure outcomes include every consumed input, and lifecycle reactions cover them all. Usage is still counted once per completed turn.

The OpenRouter client is wrapped with Koog `RetryingLLMClient` using `RetryConfig.PRODUCTION`, so transient provider failures such as 429s and temporary unavailability are retried before the turn sees an error. If execution still fails, `TurnCoordinator` posts one compact temporary-failure reply and marks all batch messages skipped with `AGENT_FAILURE`; it does not record an assistant reply in session history.

Session intelligence level is per conversation and defaults to `normal`. The `enableTokenmaxxin` system tool switches the current conversation between `normal` and `ultrathink`; the selected intelligence level applies when future turns initialize Koog.

### Session Inbox

The Inbox passes `List<InboxItem>` to the turn handler for the initial batch and returns the same type from `drain(sessionUid)` for steering. Each item carries a type tag and JSON payload. Production ingress submits only `chat:Message` items by session UID, with a serialized `ChatMessageEvent` that preserves the original nullable thread ID; turns still process only chat messages.

`TurnCoordinator` decodes each item independently. It logs a warning and skips unsupported event types and malformed chat payloads. Valid messages retain their enqueue order, and the first valid message sets the destination. If none remain, an incoming batch starts no turn and a steering drain leaves the running turn unchanged.

`enqueue` persists before waking the session; `wake` also handles input already in storage. Constructing the Inbox does not replay pending input.

The Inbox looks up the session by UID, its Project by numeric ID, and the Project's shared chat adapter before draining for a turn. Pending items stay in storage if it cannot resolve an adapter. Each session has at most one consumer and at most one active turn handler. `requestStop` does nothing if no consumer is registered. It discards pending items for a registered consumer, including before its first dispatch, and rejects further input while a stopped handler finishes.

### Stop

**Stop interrupts current work so the user can redirect Sidekick.** The click and transport ACK mean only that a stop was requested. Stop does not wake an idle session or change its subscriptions. See [Slack's Stop UI and event](interfaces/slack/slack.md#agent-sessions-and-stop).

**Stop is the highest-priority control request at cooperative steering checkpoints.** Sidekick checks before starting a tool batch and at the post-batch steering checkpoint. An already-running batch finishes. If a checkpoint stops the turn, Koog records an interruption error result for each requested tool in that batch, adds no synthetic user or assistant text, and makes no further model request. Final text can win and be delivered normally if the model returns it without reaching another checkpoint.

**Ignore all pending session input, including messages and other events.** The cutoff uses local handling: when Sidekick handles Stop, ignore everything already waiting and all new input handled before the active handler exits. Click time and the transport ACK do not set the cutoff, and delivery order is not guaranteed. Ignored input cannot steer, restart, or become a later turn; if retained in history, it counts as skipped and is never actionable. The Inbox deletes the session's pending entries and rejects new input for that session during this window. Only fresh input handled after handler exit is eligible under normal admission rules.

**Confirm after cleanup.** If the turn stops, mark consumed inputs (the initial batch and any steering already taken into the turn) skipped with `USER_STOPPED` and record usage. Remove processing reactions and end activity, then deliver the distinct Stop confirmation (`STOP_ACK`). Recording the delivered confirmation in session history keeps stopped inputs from being picked up as pending skipped messages on the next turn.

Example: A tool batch is running when a reply queues. Sidekick handles Stop, then receives a correction before cleanup finishes. The batch finishes, but neither message is used. A fresh correction handled after the confirmation and handler exit can start a turn.

### Response delivery and completion

`ResponseDelivery` sends final replies, runtime-failure notifications, and confirmations, and returns the chat message id/timestamp for delivered replies. `TurnLifecycle` handles activity and progress. Ingress sends the unsubscribe confirmation using `TurnFactory.replyDelivery` alone.

After participation returns `Respond`, lifecycle reactions add `eyes` to every batch message. Successful delivery and persistence replace them with completion reactions. Agent or delivery failure removes processing reactions without adding completion reactions. Ignored and skipped batches do not receive processing reactions.

`SessionManager.recordAssistantReply` marks all batch inputs replied, stores one assistant message, counts execution usage once, saves the session, and completes the turn.

When participation returns `Skip`, `SessionManager.markMessagesSkipped` records the reason on every input and completes the turn without calling Koog or delivering a response. Agent/model failures also mark every input skipped with `AGENT_FAILURE` and deliver one temporary-failure notification.

## Boundaries

A session is durable continuity. A turn is a single work unit.

The turn boundary starts when the session Inbox dispatches an admitted batch. It ends after one of:

- `SessionManager.recordAssistantReply`
- `SessionManager.markMessagesSkipped`
- `SessionManager.markMessagesSkipped` with an agent/model failure fallback reply
- [Stop cleanup and confirmation](#stop)
- an unhandled error before completion

`TurnContext` is not durable session state. It is the turn-local working set derived from session state for one run.

## Key files

- `interfaces/src/main/kotlin/com/github/uncomplexco/sidekick/adapters/slack/SlackAppFactory.kt` - Slack event intake and mapping.
- `interfaces/src/main/kotlin/com/github/uncomplexco/sidekick/usecases/ReceiveChatMessageUsecase.kt` - Ingress admission, project discovery, subscription/unsubscribe handling, author recording, and queueing.
- `core/src/main/kotlin/com/github/uncomplexco/sidekick/application/turn/TurnCoordinator.kt` - Turn orchestration and completion/failure handling.
- `core/src/main/kotlin/com/github/uncomplexco/sidekick/application/turn/TurnFactory.kt` - Turn output and reply-only delivery port.
- `core/src/main/kotlin/com/github/uncomplexco/sidekick/application/turn/TurnParticipation.kt` - Per-turn participation decision.
- `core/src/main/kotlin/com/github/uncomplexco/sidekick/application/conversation/SessionManager.kt` - Session state operations used during turns.
- `core/src/main/kotlin/com/github/uncomplexco/sidekick/application/conversation/Models.kt` - `ConversationId`, `ConversationState`, `SessionMessage`, compactions, inflight state.
- `core/src/main/kotlin/com/github/uncomplexco/sidekick/application/turn/TurnContext.kt` - Turn-local context.
- `core/src/main/kotlin/com/github/uncomplexco/sidekick/application/conversation/ConversationStateStore.kt` - Session persistence interface.
