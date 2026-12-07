---
name: add-event-handler
description: Use when adding a new domain event + handler in the event-sourcing pipeline (DB persistence, session updates, side effects). Triggers on "add event", "new event handler", "domain event", "event sourcing", "agregar evento".
version: 1.4.0
---

# Add a domain event + handler

## Event sourcing model

Commands produce **events** (in `core/`); events are processed by **two kinds of handlers** (in `platform/eventhandlers/`):

1. **Transactional** (`DbEventHandler`): run inside a single Quill transaction (`TransactionalEventHandler`). Pure functions of `(Event, SessionContext, Quill) → Task[Unit]`. Use for DB writes that must commit atomically with the rest of the chain.
2. **Post-commit** (`EventHandler[Task, Event]`): composed via `.andThen` **after** `TransactionalEventHandler` in `Flows.eventHandlerLayer`. Run only if the transaction committed. Use for external side-effects (HTTP calls, queue publishes) that should not roll back DB writes on failure. Example: `UnifiAccessHandler` (UniFi Integration v1 two-step lookup + `AUTHORIZE_GUEST_ACCESS`).

Each command's handler returns `Op[Event...]` which contains the events to dispatch. After the handler returns, `Flow.execute` runs the events through the registered chain of handlers.

## Steps

### 1. Add the event case

Pick the right enum based on aggregate:

- **User events** → `core/src/whitelabel/captal/core/user/Event.scala`
- **Survey events** → `core/src/whitelabel/captal/core/survey/Event.scala` (if it exists; otherwise sibling)
- **Video events** → `core/src/whitelabel/captal/core/video/Event.scala`
- **Cross-cutting** (session phase, etc.) → `core/src/whitelabel/captal/core/application/Event.scala`

```scala
// in user/Event.scala
enum UserEvent:
  case UserCreated(userId: user.Id, email: Email, createdAt: java.time.Instant)
  case UserLocaleChanged(userId: user.Id, locale: String, changedAt: java.time.Instant)  // NEW
```

The wrapper `Event` enum in `core/.../application/Event.scala` should expose your sub-enum via a `case User(e: UserEvent)` (or similar) if it doesn't already.

Traces show every event's fields (`docs/tracing.adoc`), through the schema `platform`'s
`traces/traceSchemas` derives for `Event`:

- A field that holds a guest's email, device MAC, fingerprint or session id, or a credential, gets
  `@sensitive(Sensitivity.<Kind>)` (`core/annotations`), unless its type is already marked in
  `traceSchemas` (`user.Email`, `user.SessionId`, `Secret`). A `Mac` is not: mark a device's on the
  field, leave an access point's.
- A field of an opaque type `traceSchemas` has no schema for fails `platform`'s compile
  (`DeriveSchema` cannot see through it): add a named `given` there, with `shownAs`.

### 2. Emit the event from a command handler

In the relevant command handler (`core/.../application/commands/<context>/<Name>.scala`), the `handle` method returns `Op[Result]` which carries events:

```scala
def handle(cmd: ChangeLocaleCommand): Op[Done] =
  Op.pure(Done).withEvents(
    UserEvent.UserLocaleChanged(cmd.userId, cmd.locale, Instant.now))
```

### 3. Create the handler

In `platform/src/whitelabel/captal/platform/eventhandlers/<context>/<Name>Handler.scala`, where
`<context>` is `portal` for a handler of the guest's chain (the API's) and `management` for one of
the backoffice's, as `core`'s commands are split. A handler both chains run sits at
`eventhandlers/` itself, beside `DbEventHandler`, which the two-clause `package` below makes visible:

```scala
package whitelabel.captal.platform.eventhandlers
package portal

import io.getquill.*
import whitelabel.captal.core.application.Event
import whitelabel.captal.core.user.UserEvent
import whitelabel.captal.platform.UserRow
import whitelabel.captal.platform.schema.{QuillSqlite, given}
import zio.*

object UserLocaleChangedHandler:
  def apply(): DbEventHandler[Event] = DbEventHandler.cases[Event]:
    case Event.User(UserEvent.UserLocaleChanged(uid, locale, _)) =>
      (quill: QuillSqlite) =>
        import quill.*
        run(query[UserRow].filter(_.id == lift(uid)).update(_.locale -> lift(locale))).unit
```

Build it from the cases it acts on, never as a bare `new DbEventHandler`: the factory is what lets
`handles` say which events concern it, and a trace leave it out when none do
(`docs/tracing.adoc`).

- `DbEventHandler.cases(pf)` — each matching event in turn, as above (`DevicePersistenceHandler`,
  `RecoveryHandler`).
- `DbEventHandler.collecting(pf)(write)` — `pf` selects the events and reads what you need of each;
  `write(selected, quill)` gets them all at once, and does not run when there are none. For one
  statement over all of them, or a decision from all of them together (`AnswerPersistenceHandler`,
  `SessionPhaseHandler`). Pass the partial function as a `private val` of its own —
  `collecting(answers): (answered, quill) =>` — not as a literal: `collecting { … }: (a, b) =>`
  parses as a lambda's parameters, and scalafmt strips the parentheses of `collecting({ … }):`
  back to that.

A post-commit handler uses `core`'s `EventHandler.cases[Task, Event]` and
`EventHandler.collecting[Task, Event, A]` the same way (`PlaybackHandler`, `UnifiAccessHandler`).

### 4. Register the handler in the chain

In `api/src/whitelabel/captal/api/Flows.scala`, find `eventHandlerLayer` and `.andThen` your new
handler. `Main.scala` holds no layer definitions — it is only the startup sequence
(resolve settings, start the scheduler, log, assemble, serve).

**Transactional (DB write)** — within the `dbHandler` chain:

```scala
val dbHandler = traces
  .dbEvents("EventLog")(EventLogHandler(ctx))
  .andThen(traces.dbEvents("AnswerPersistence")(AnswerPersistenceHandler(ctx)))
  .andThen(traces.dbEvents("UserPersistence")(UserPersistenceHandler(ctx)))
  .andThen(traces.dbEvents("UserLocaleChanged")(UserLocaleChangedHandler()))   // NEW (transactional)
  .andThen(traces.dbEvents("SessionPhase")(SessionPhaseHandler(ctx, ...)))
  ...
val transactional = TransactionalEventHandler(dbHandler, quill)
```

Each one through `traces.dbEvents(name)` (a post-commit one through `traces.events(name)`): its span
in a trace, named after it, with the events it acted on.

**Post-commit (external side-effect)** — after the transactional wrapper:

```scala
val transactional = TransactionalEventHandler(dbHandler, quill)
val unifiAccess = UnifiAccessHandler(currentLocation.unifi, ctx, sessionService, unifiClient, jobQueue)
val anotherPostCommit = MyExternalApiHandler(...)
transactional.andThen(unifiAccess).andThen(anotherPostCommit)
```

Order matters: the chain runs sequentially; if your handler depends on rows another handler creates, register after it. Post-commit handlers run **only if** the transaction committed; their failures DO NOT roll back.

**Also** add the same `.andThen` in `api/test/src/whitelabel/captal/api/TestLayers.scala` `eventHandlerLayer` — otherwise tests don't exercise your handler.

**A command the backoffice runs** has its chain in `mcp`, in the flow object that composes it
(`ContentFlows`, `VideoFlows`, …), not in `Flows.eventHandlerLayer`: the persistence handler, then
`EventLogHandler.forOperator(operators)`, in one `TransactionalEventHandler`, then any post-commit
handler. `VideoFlows.registerVideo` chains two persistence handlers, the video's before the
survey's, since the survey's row points at the video's.

Every event goes to `event_log` through `EventLogHandler`, whose match on a domain's events is
exhaustive: a new event is a compile warning until it has an entry there, or is left out on purpose
with a comment saying where its record is instead (as the playbacks are, recorded in
`video_playbacks`).

### 5. Update SessionContext if needed

If your handler needs to read or mutate the current session (e.g., set `userId` after `UserCreated`), update `SessionContext` accordingly and call `ctx.set(updatedSession)` at the end of `handle`. Pattern in `UserPersistenceHandler`'s own `ctx.set(sessionData.copy(userId = Some(resolvedUserId)))` call.

### 6. Test

Two layers of test:

- **Core test** (`core/test/.../<command>Spec.scala`): assert the command emits the expected events.
- **E2E test** (`api/test/.../suites/<X>Suite.scala`): exercise the HTTP endpoint and assert the DB side effect (row updated, etc.) using Quill queries via `TestHelpers`.

## Common gotchas

- **Forgetting `TestLayers` update**: tests pass locally but the new behavior is missing in prod because the handler chain in tests vs prod diverged. Always update both.
- **Reading from DB inside handler**: prefer reading from `SessionContext` if the value was already loaded. Each query inside the transaction adds rqlite roundtrip cost.
- **Order dependencies**: if handler A needs a row B created, register B's handler first. The chain runs left-to-right.
- **Non-idempotent updates**: a row update that depends on previous state must be guarded against re-application (events can be replayed in theory). For now we don't replay, but write idempotent SQL where natural.
- **No row count inside the transaction**: the rqlite driver defers every write to the commit and reports none of them affecting a row (`docs/database.adoc`). A transactional handler that checks `affected == 1` fails every time. What a count would catch is checked by the command, reading before it decides. A post-commit side effect that must happen only if a conditional write did reads the row back after the commit (`ReplacedFileDeletionHandler`).

## Anti-patterns

- ❌ Calling external APIs from a `DbEventHandler` — slow HTTP inside a DB transaction → connection-pool starvation. Move to a post-commit `EventHandler[Task, Event]` (pattern: `UnifiAccessHandler`).
- ❌ Throwing exceptions from a transactional `handle` — return a failing `Task` so the rollback happens cleanly. For post-commit handlers, catch with `.either` and log; never let a side-effect failure crash the request.
- ❌ Emitting an event without a corresponding handler — silent no-op, debugging nightmare.
- ❌ Post-commit handler that re-emits events expecting the chain to re-run — there's no replay; design idempotency at the side-effect level (e.g., the UniFi Integration v1 `AUTHORIZE_GUEST_ACCESS` action is idempotent by clientId for the same window).
