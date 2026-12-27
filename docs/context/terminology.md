# Project Terminology

Project-level glossary for `sidekick` terms that should be used consistently in code, docs, and product discussions.

## Conversation model

| Term | Definition | Aliases to avoid |
|------|-----------|-----------------|
| **Sidekick** | The AI-backed assistant that works in sessions. | Bot, agent, assistant |
| **Chat** | The user interface for a session that reflects its history. A session has at most one chat: exactly one for a chat session; a headless session can run without one. In [Slack](interfaces/slack/slack.md#thread-identifiers) the chat is one thread, including for a root DM. A [Discord DM](interfaces/discord/discord.md#reply-routing) uses the DM channel itself. | Chat platform, session |
| **Project context** | Resolved project-wide tags and instructions, carried as one snapshot for an execution. Project workspaces currently map to chat channels. | Channel context |
| **Session** | The durable identity and history for work with Sidekick. A session contains messages and turns and can run with a chat or headlessly. | Chat, thread, channel |
| **Event source** | The place an event comes from. A chat thread is an event source, a new reply in it is an event, and a subscription links the thread to a session. | |
| **Subscription** | A link that routes events from a source to a session, such as passive replies from its chat. Independent non-chat subscriptions add no chat UI. Unsubscribing preserves session identity and history. A new invitation, such as mentioning Sidekick in the same thread, can restore the link. | |
| **Turn** | One admitted batch of user messages, any input consumed through steering during execution, and the Sidekick work performed in response. A batch can contain one message. A turn belongs to one session and can end with a reply, a skip, a completed action, or an interruption. | Thread, session, request |
| **Steering** | Taking new input into the [running turn](turn-flow.md#steering-during-execution) at a checkpoint without starting another turn. | |
| **Stop** | A request to interrupt current work so the user can redirect Sidekick. A turn is stopped when a checkpoint honors the request. See the [cutoff for pending and fresh input](turn-flow.md#stop). | Unsubscribe |

## Automations

| Term | Definition | Aliases to avoid |
|------|-----------|-----------------|
| **Automation** | Project-owned instructions and a trigger. When the automation fires, Sidekick runs the instructions and posts the result to the owning channel. Scheduled triggers are currently supported. | Scheduled job, cron, routine |
| **Automation run** | One firing of an automation. The run is the fresh, headless session for that firing. It inherits no history from earlier runs. | Scheduled run, job, execution |

SQLite uses separate primary keys (`automation_runs.id` and `sessions.id`). The unique foreign key `automation_runs.session_id` references `sessions.id`. The session UID (`sessions.uid`) is `<project.uid>:automation_<automation.uid>_<claim_epoch_ms>`, where `claim_epoch_ms` is `automation.lastRunAt.toEpochMilli()`.
