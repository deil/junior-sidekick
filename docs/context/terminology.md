# Project Terminology

Project-level glossary for `sidekick` terms that should be used consistently in code, docs, and product discussions.

## Conversation model

| Term | Definition | Aliases to avoid |
|------|-----------|-----------------|
| **Sidekick** | The AI-backed assistant that users interact with through a chat platform. | Bot, agent, assistant |
| **Chat** | The external messaging platform where users interact with Sidekick. Slack is the current chat implementation; future implementations may use other chat platforms while preserving the same Sidekick-facing concepts. | Slack, channel, conversation |
| **Project context** | Resolved project-wide tags and instructions, carried as one snapshot for an execution. Project workspaces currently map to chat channels. | Channel context |
| **Session** | An ongoing interaction with Sidekick through a chat platform. A session contains messages and turns; in Slack, it may map to a DM, thread, or channel conversation depending on context. | Chat, thread, channel |
| **Event source** | The place an event comes from. A chat thread is an event source, a new reply in it is an event, and a subscription links the thread to a session. | |
| **Subscription** | A link between an event source and a session. For example, a subscription routes passive messages from a chat thread to the session. Removing the link preserves the session and its history. A new invitation, such as mentioning Sidekick in the same thread, can restore the link. | |
| **Turn** | One admitted batch of user messages, any input consumed through steering during execution, and the Sidekick work performed in response. A batch can contain one message. A turn is scoped within a session and ends when Sidekick replies, declines to reply, or completes another requested action. | Thread, session, request |

## Automations

| Term | Definition | Aliases to avoid |
|------|-----------|-----------------|
| **Automation** | Project-owned instructions and a trigger that start an isolated Sidekick run and post its result to the owning channel. Scheduled triggers are currently supported. | Scheduled job, cron, routine |
| **Automation run** | One firing of an automation. Each run uses a fresh Session and does not inherit history from earlier runs. | Scheduled run, job, execution |
