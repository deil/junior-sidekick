# Conversation Management

Implementation snapshot of how Sidekick is triggered, how conversation history is maintained, and the invariants that keep Slack delivery from turning into duplicated context soup.

## Trigger model

Sidekick is triggered from Slack through three user-visible paths:

- App mentions in channels or threads.
- Channel/thread messages delivered through Slack `message.*` events.
- Direct Slack assistant/DM messages.

Slack can deliver more than one event for the same user message. A channel mention may arrive as both `app_mention` and `message.channels`. Sidekick treats Slack `channel + ts` as the message identity and deduplicates before dispatching to use cases.

App mentions are always explicit turns. Sidekick ignores its own plain message events and leaves channel mentions to the `app_mention` path. A DM can contain a Sidekick mention and still arrive as an assistant message.

Slack ingress submits the original channel and nullable thread ID with the normalized message to `ReceiveChatMessageUsecase.execute(Command)`. Admission, project discovery, subscription changes, immediate live unsubscribe, and author recording happen before enqueueing. The queue groups admitted events by the resolved session UID (`ConversationId.lockKey()`). A Slack root mention or DM and replies to that root share a consumer and can be part of the same turn. The first input sets each turn's reply destination; without a [Stop](turn-flow.md#stop), remaining input after the last steering drain forms the next turn.

Pending messages retain their SQLite batch keys and serialization. A legacy key becomes drainable when an admitted event matches it and the consumer resolves the Project's chat adapter. If that adapter is missing, pending rows remain in SQLite. The queue reconstructs each event's original channel and thread from that key, and drains across keys in SQLite row ID order. Startup does not replay pending rows.

## Session subscription

Sessions are subscribed when admitted via explicit mention or assistant message. A deterministic unsubscribe command is recognized only on an explicit mention (`EXPLICIT_MENTION`) on that same live incoming message and is handled immediately at ingress outside queued work. It removes any existing subscription link and always delivers `Unsubscribed. Mention me to resume`, without creating a project, recording the author, enqueueing, writing turn history, or touching turn lifecycle. Passive and assistant messages with command-like text follow normal flow and never unsubscribe; unsubscribed passive messages are ignored silently. Earlier accepted work completes normally.

The unsubscribe command patterns are deterministic:

- `unsubscribe`
- `stop (replying|responding|participating|watching)`
- `(mute|leave) this thread`
- `don't (reply|participate|watch)`

Unsubscribing preserves the [session's identity and history](terminology.md#conversation-model). Unsubscribed sessions drop passive thread messages in `ReceiveChatMessageUsecase.execute()` before they are enqueued. Explicit mentions are still admitted and resubscribe the same session unless the mention is itself an unsubscribe command.

```text
Slack event
  |
  +-- app_mention --------------------> trigger=EXPLICIT_MENTION
  |
  +-- channel message mentions Sidekick -> ignored here; app_mention owns it
  |
  +-- message.*, bot's own message ----> ignored
  |
  +-- message.*, channel/thread -------> trigger=PASSIVE_MESSAGE
  |
  +-- DM root or Assistant thread -----> trigger=ASSISTANT_MESSAGE
  |
  +-- ReceiveChatMessageUsecase -------> Enqueued, Unsubscribed, Ignored, or ProjectDiscoveryFailed
```

## Session identity

Thread-scoped Slack events map to the Slack thread session:

```text
ConversationId(channelId, threadTs)
```

Root channel mentions and root DMs start a new Sidekick session keyed by the root message itself:

```text
ConversationId(channelId, messageTs)
```

A root event has no `thread_ts`; Sidekick's reply creates the Slack thread. A thread event can have existing human history, so Sidekick can bootstrap local state from Slack. Each root DM (text or file, with or without a mention) gets its own session. Replies in that thread continue the same session. Legacy channel-wide DM sessions (`D…:`) and their history stay where they are; new roots do not load that history.

```text
Root channel mention
  Slack:  channel=C123, ts=M1, thread_ts=null
  State:  ConversationId(C123, M1)
  Reply:  posted with thread_ts=M1

Thread message or thread mention
  Slack:  channel=C123, ts=M2, thread_ts=T1
  State:  ConversationId(C123, T1)
  Reply:  posted with thread_ts=T1

Root direct message
  Slack:  channel=D123, ts=M3, thread_ts=null
  State:  ConversationId(D123, M3)
  Reply:  posted to D123 with thread_ts=M3

Reply in that DM thread
  Slack:  channel=D123, ts=M4, thread_ts=M3
  State:  ConversationId(D123, M3)
  Reply:  posted to D123 with thread_ts=M3
```

## History ownership

Sidekick's persisted session state is the source of continuity after a session exists locally. Slack thread history is only bootstrap material.

The seeding rule is:

```text
Seed from Slack only when the incoming batch allows seeding, local session history is empty, and the incoming conversation is thread-scoped.
```

`TurnCoordinator` allows seeding for thread invitations and assistant messages. `SessionManager` calls the history loader only when local history is empty. The Slack loader fetches history only when the incoming Slack event supplied a `thread_ts`, so a root DM never fetches Slack history.

This keeps the model stable:

- Re-fetching Slack on every turn.
- Replaying old Slack messages into local state repeatedly.
- Treating Slack as the long-term source of truth after Sidekick has started managing the session.

```text
Incoming message
  |
  +-- ReceiveChatMessageUsecase
        |
        +-- Ignored / Unsubscribed / ProjectDiscoveryFailed --> stop
        |
        +-- Enqueued --> TurnCoordinator
                           |
                           +-- seedHistory=false ----------> use local history only
                           |
                           +-- seedHistory=true -----------> SessionManager checks local state
                                                             |
                                                             +-- has messages ------------> use local history
                                                             |
                                                             +-- empty + thread-scoped ---> load Slack thread history once
                                                                                             |
                                                                                             +-- convert to SessionMessage
                                                                                             +-- persist as local history
```

## Seeding behavior

Seeding covers two cases:

- Local session state is missing or empty.
- Humans were already talking in a Slack thread before mentioning Sidekick.

When seeding runs, Slack thread replies are loaded, the current triggering message is excluded, messages are sorted by Slack timestamp, converted into `SessionMessage`, and inserted before the current message is upserted.

The live batch is recorded through the normal turn path, replacing any seeded copies with matching IDs. Every current batch message is excluded from prior history in the turn context. Seeded messages become context; live batch messages become current turn input.

## Project discovery

At ingress in `ReceiveChatMessageUsecase`, Sidekick looks up the channel's Project in SQLite for accepted messages. An existing row is authoritative even if the session has no history. If the row is absent, Sidekick asks the chat adapter for channel details and registers the Project before subscribing a session or enqueueing.

If discovery fails, the message is not enqueued and no session or subscription is created. Another incoming message can retry. Legacy history and workspace directories do not register Projects.

## Persisted history

Session state is stored under the configured agent state directory, not the workspace. The important files are:

- `messages.jsonl` for persisted session messages.
- `runtime.json` for conversation usage statistics and the optional active turn with its latest Koog checkpoint. Reads fall back to legacy `stats.json` when `runtime.json` does not exist; writes always use `runtime.json`.

Incoming user messages and assistant replies are both persisted. Assistant replies are normalized before storage: leading/trailing whitespace is trimmed, whitespace runs collapse to one space, and text is capped at 3200 characters.

`SessionManager` stores live session messages directly. It does not compact session history.

## Gotchas

Root channel mentions and root DMs do not seed Slack history. The root message starts the Sidekick session.

Thread app mentions, direct-message thread messages, and assistant thread messages seed if local history is empty. Passive channel thread messages do not seed; they only continue an existing local Sidekick session.

Channel message events never invite Sidekick. They may only continue an already-known thread session. If local state is gone, a passive thread message is ignored until Sidekick is mentioned again.

Slack event identity is `channel + ts`, not message text. Text parsing is not a reliable deduplication strategy.

The Slack history loader excludes its originating event using `currentTs`. `SessionManager.recordIncomingMessages` also excludes every batch message ID from prior turn history, preventing duplicate transcript and current input.

Seeded human messages may have weaker author data than live incoming messages depending on what the Slack history loader resolves. Prompt rendering must tolerate missing authors.

## Key files

- [ReceiveChatMessageUsecase.kt](../../interfaces/src/main/kotlin/com/github/uncomplexco/sidekick/usecases/ReceiveChatMessageUsecase.kt) – Ingress admission, project discovery, subscription/unsubscribe handling, author recording, and queueing.
