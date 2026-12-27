# Automations

Automations are project-owned instructions executed by a trigger. Scheduled triggers are implemented; other trigger objects can be stored but are not dispatched.

## Model

An `Automation` contains:

- `id`: globally unique SQLite-generated integer primary key.
- `projectId`: owning project's integer primary key (`projects.id`). Project UIDs and Chat channel identifiers are lookup and delivery values, not relational references.
- `uid`: stable project-local management number, starting at 1 and never reused.
- Required `name`, optional `description`, and required `instructions`.
- `trigger`: a freeform JSON object with a required string `type`.
- `enabled`, defaulting to `true`.
- Optional `lastRunAt`, recording when a run was claimed, not when it completed.
- Required `createdAt` and `updatedAt` UTC timestamps.

An `AutomationRun` carries one claimed automation and its owning project. Each run starts a fresh Session; automation identity creates no continuity between runs.

Names are unique within a project, including paused automations. The application stores a lowercase `name_key` to enforce the same uniqueness in SQLite. A project may have at most five enabled automations, regardless of trigger type.

## Triggers

Scheduled triggers have this shape:

```json
{
  "type": "scheduled",
  "timezone": "Europe/London",
  "schedule": "0 9 * * 1-5"
}
```

The schedule uses five-field cron (`minute hour day-of-month month day-of-week`) and a separate IANA timezone. Seconds are not accepted. The scheduler supplies zero seconds to Spring's cron parser. The application normalizes scheduled fields and preserves additional trigger fields.

Cron is evaluated in the stored timezone, without conversion to a persisted UTC schedule. Nonexistent local times during daylight-saving transitions are skipped. Repeated local times receive normal scheduler behavior, subject to the cooldown.

Unknown trigger types remain persisted but are ignored by the scheduled dispatcher. Updating a trigger replaces the entire object.

## Management

Users manage automations through conversation in the owning project. Mutations require an explicit request directed at Sidekick; this is a conversational rule, not a tool-level authorization check. Current channel invocation rules apply; there is no creator-specific ownership or cross-project management.

The orchestrator exposes these tools on Slack-backed turns, including automation turns:

- `automations__create`: `name`, optional `description`, `instructions`, `trigger`, optional `enabled`.
- `automations__list`: all enabled and paused automations, with active count and limit.
- `automations__update`: project-local `uid` plus changed fields. An empty description clears it; `enabled` pauses or resumes.
- `automations__delete`: permanently deletes the automation identified by project-local `uid`.

Global `id`, local `uid`, timestamps, and `last_run_at` cannot be changed by users. There are no separate manual-run, get, pause, or resume tools. Subagents do not receive automation-management tools.

## Persistence

**SQLite is the source of truth.** Spring JDBC repositories own SQL and row mapping; repository ports live in `ports/`, and models and services in `application/core/`.

`automations` stores the model, with JSON `trigger`, a global `id` primary key, a required integer `project_id` referencing `projects.id`, and unique `(project_id, uid)` and `(project_id, name_key)` pairs.

`automation_projects` uses `project_id` referencing `projects.id` as its primary key and stores the project's last allocated local UID. Creating an automation allocates its UID and inserts the automation in the same transaction. The first successful creation starts the sequence at 1. Deleting all automations preserves the sequence. Listing and scheduler scans do not initialize it.

The scheduler reads projects with automations in SQLite. Scheduled dispatch uses the Project's external channel identifier; session storage uses its UID. Filesystem jobs are ignored.

## Scheduled execution

Scheduled dispatch is enabled only for Slack. The scheduler checks the current minute once per minute; missed occurrences are not replayed. Loading during a matching minute can make an automation eligible in that minute.

A scheduled automation is eligible when enabled, its cron matches the current minute, its previous claim predates that occurrence, and its cooldown has elapsed. Cooldown uses minute-truncated timestamps and is fixed at one hour. Long runs may overlap once the cooldown permits another run.

Claims persist `last_run_at` and `updated_at` before dispatch. Project-local locking and SQLite transactions serialize claims and management operations within the application. This is not a multi-instance coordination protocol.

**Claimed occurrences are consumed even if dispatch or execution fails.** There are no automatic retries or durable execution queue; a process crash after claiming can lose that occurrence.

Each firing creates a unique session (`automation_<uid>_<claim-timestamp>` within the project). `RunAutomationUsecase` resolves project context, prepares the automation message including explicit skill invocation, records the headless turn, and calls `TurnCoordinator.executeAgentTurn(turn, output, turnStartedAt)` directly. This bypasses inbound-message admission and participation classification and uses the shared agent execution and completion path.

Runs receive normal system instructions, configured model behavior, project context, and tools including skills, subagents, MCP, and bash when configured. They do not inherit earlier runs' messages, compactions, settings, attachments, or work files.

Automated turns are headless: `Todo` updates stay in memory and the turn publishes no chat progress. `TurnFactory.automation` pairs the run lifecycle with standalone delivery using `run.project.adapter` and the channel in `run.project.externalRefId`. Final answers and normal turn failures post as root channel messages.

`RunAutomationUsecase` creates the run lifecycle. It records the start before setting up output and calling the coordinator, and records the finish in cleanup even if setup or execution fails or is cancelled. Conversation history belongs to each run's isolated session.

Automated runs follow normal turn limits and session behavior. There is no run-status API. Scheduled runs skip the channel metadata refresh used for incoming messages.

## Runtime flow

```text
conversation -> AutomationTools -> AutomationService
             -> AutomationsRepository

minute tick -> AutomationService.claimDueRuns
            -> persisted claim
            -> RunAutomationUsecase -> fresh Session -> agent Turn -> root reply
```

`core` owns models, services, ports, and SQLite adapters. `tools` owns management tools and registration. `interfaces` owns the Spring scheduler, run use case, Slack dispatch gate, and native delivery.
