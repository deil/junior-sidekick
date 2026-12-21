# Issues

## Slack thread replies cannot steer a turn started by a root mention

When a user mentions Sidekick in a channel root message at timestamp `T`, the [queue](../../core/src/main/kotlin/com/github/uncomplexco/sidekick/application/chat/IncomingMessageQueue.kt) assigns the mention a `Single` batch key. A reply in its thread gets a `Thread` key, even though [turn admission](../../core/src/main/kotlin/com/github/uncomplexco/sidekick/application/turn/TurnAdmission.kt) resolves both to the same session `(channelId, T)`. The running turn drains only its own key, so it misses the reply at its next steering point. The queue can start a second consumer for the same session.

Regression case: pause the root turn before a steering point, enqueue a reply in its thread, then let the turn drain its inbox. The original turn should consume the reply without a second handler starting. Separate root mentions in the same channel should still have independent queues.
