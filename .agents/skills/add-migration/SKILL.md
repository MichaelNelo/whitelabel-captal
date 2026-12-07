---
name: add-migration
description: Use when adding a new Flyway migration to evolve the rqlite schema. Triggers on "add migration", "new migration", "alter table", "schema change", "migración db", "nueva columna".
version: 2.1.0
---

# Add a Flyway migration

## When to use

Any persisted change to the schema (new column, new table, index, soft-delete flag), the
portal's tables and the backoffice's own (`mcp_tokens`, `mcp_deploy_runs`) alike — one set of
migrations under `platform/resources/db/migration`, one history. Migrations run via
`platform.schema.Migrate` when the API process starts, before it builds its layers, on every location task
that boots on the `captal-api` image, and via `McpMigrate` when the backoffice starts — there is no
separate provisioning task.

## Steps

### 1. Version it by the date and time it is written

The version is the current UTC date and time, `YYYYMMDDHHMMSS`, with no dots:

```bash
date -u +%Y%m%d%H%M%S
```

Two written in the same second take consecutive seconds. Never reuse or reorder an existing version:
the version orders every migration the way it was written, which is the order its dependencies
hold in.

### 2. Create the file

`platform/resources/db/migration/V<YYYYMMDDHHMMSS>__<descriptive_name>.sql`. Naming: snake_case,
present-tense verb (`add_`, `rename_`, `drop_`). Example: `V20261205143012__add_locale_to_users.sql`.

### 3. Write the SQL

```sql
-- Brief explanation of WHY, not WHAT.
-- E.g. "Per-user preferred locale persisted so the SPA can pre-select the dropdown
-- on next visit without depending on browser Accept-Language."
ALTER TABLE users ADD COLUMN locale TEXT NOT NULL DEFAULT 'es';
CREATE INDEX idx_users_locale ON users(locale);
```

#### Rqlite/SQLite caveats

- **`ALTER TABLE`** only supports a subset: `ADD COLUMN`, `RENAME COLUMN`, `RENAME TO`, `DROP COLUMN` (SQLite 3.35+). For type changes / multi-column reshuffles, do the **create-temp + copy + drop + rename** dance.
- **`NOT NULL` requires a `DEFAULT`** for `ADD COLUMN` (legacy rows need a value).
- **Foreign keys** are declared but rqlite doesn't enforce them by default — don't rely on FK cascades.
- **No transactional DDL** in SQLite — if a migration fails mid-way the partial change persists. Keep migrations atomic in intent.
- **A statement with a `;` inside it — a trigger's `BEGIN … END` — cannot be a script.** The rqlite
  driver cuts a plain statement at every `;` outside quotes and comments, so rqlite gets the
  trigger in pieces and answers `incomplete input`. Write that migration as a class instead,
  `platform/src/db/migration/V<YYYYMMDDHHMMSS>__<name>.scala`, extending Flyway's
  `BaseJavaMigration`: it sends the statement through a `PreparedStatement`, which the driver
  sends whole, and returns the statement's CRC32 from `getChecksum` so an edit is refused as one to a
  script is. `V20261207055706__add_playbacks_current_file_check` is the example.

### 4. Add the corresponding row field

If you added a column, update the `*Row` case class in `platform/src/whitelabel/captal/platform/rows.scala`. Keep the field order matching column order in `CREATE TABLE` to make Quill happy. Use `Option[T]` for nullable columns, `T` for `NOT NULL DEFAULT ...`.

### 5. Update writers / queries

There is no `EntityWriter` or `ProvisionService` — content is written by the event handlers of
`core`'s commands, which the MCP backoffice's tools run; no tool writes a table:

- **The persistence handler that owns this table**: if an operator needs to write the new column,
  carry it in the command and its event (`/add-command`), and write it in the handler's
  `insertValue`/`update` in `platform/src/whitelabel/captal/platform/eventhandlers/` (e.g.
  `VideoPersistenceHandler` for `advertiser_videos`, `LocationPersistenceHandler` for `locations`).
  It runs inside the transaction, so it checks no row count — see `docs/database.adoc`'s
  write-verification rule.
- **Queries**: if the backoffice reads it, surface it in the query's output in `core` and its
  implementation in `platform/src/whitelabel/captal/platform/queries/`.
- **Repositories**: if the column is read on the guest-facing hot path, surface it in the relevant
  `platform/repositories/*RepositoryQuill.scala` query.

### 6. Test

Add a row in `api/test/src/whitelabel/captal/api/TestFixtures.scala` that exercises the new column (insert + read back). Run `mill api.test` — `TestFixtures.migrate` runs Flyway on the test rqlite container so a broken migration fails the suite immediately.

### 7. Deploy

The migration is baked into the `captal-api` image's own classpath — there's no separate
provisioning image to rebuild. Follow skill `bump-api-version`: commit it as a `feat:` or `fix:` so
the API's version moves, and release with `mill ci.run`, which moves every location onto it.
Every location task that starts on the new image runs `Migrate` as part of its own boot; it's
idempotent, so a location still on the old image and one already moved over both end up correct.

The backoffice runs it too: `McpMigrate` applies the same set, from the same `platform` scripts, so
a backoffice released with this migration has the column whether or not a location's API started
first.

## Verification

After the first location moves to the new image:
- `aws logs tail /ecs/captal-<slug> --since 5m` — look for a Flyway "Successfully applied N
  migration(s)" line naming your new version; a location that boots later on the same image logs 0.
- Query the schema directly: `curl -G "$RQLITE_URL/db/query" --data-urlencode "q=PRAGMA table_info(<table>)"`.

## Anti-patterns

- ❌ Editing or renaming an already-applied migration — Flyway tracks checksums and refuses to run. Add a new one, versioned now, `V<YYYYMMDDHHMMSS>__fix_*.sql`, instead.
- ❌ Renumbering existing migrations.
- ❌ Removing columns without a deprecation period — running APIs (still on the old image) may write NULL or fail to insert.
