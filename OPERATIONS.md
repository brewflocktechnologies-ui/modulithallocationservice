# Chat allocation engine: operations guide

Runbook, failure recovery, reconciliation and configuration reference for the `chatallocation` module (spec section 12
flags, section 13 durability, section 18 AC-15). `RUNNING.md` explains how to start and stop the application; this file is
what an operator needs once it is running. Every SQL statement below is executed by `RunbookSqlTests`, so it matches the
schema.

## 1. How a request gets its mode

The mode of an allocate request is resolved **once**, after the conversation is locked, and recorded on the decision row
(`mode`, `mode_reason`) and in the decision log. The first rule that matches wins:

| # | Rule | Result | `reason` | Who changes it, and how |
| --- | --- | --- | --- | --- |
| 1 | Kill switch off (`engine.enabled=false`) | LEGACY | `KILL_SWITCH` | operator, SQL on `allocation_system_flag` |
| 2 | Tenant allowlist is not empty and the tenant is not on it | LEGACY | `TENANT_NOT_ALLOWLISTED` | operator, SQL |
| 3 | The inbox has an `engine_mode` | that mode | `INBOX_MODE` | tenant admin, API-8 `INBOX` scope |
| 4 | The tenant has an `engine_mode` | that mode | `TENANT_MODE` | tenant admin, API-8 `TENANT` scope |
| 5 | The tenant has `rolloutPercent` above 0 | NEW for that share of conversations, otherwise LEGACY | `ROLLOUT_PERCENT`, `ROLLOUT_EXCLUDED`, `INBOX_NOT_ALLOWLISTED` | tenant admin, API-8 |
| 6 | System mode (`engine.mode`) | that mode | `SYSTEM_MODE` | operator, SQL (else the property) |

LEGACY and SHADOW never assign: allocate answers `409 engine-disabled`. SHADOW also writes a decision row with what the
engine would have chosen. Status, preview, release and reassign work in every mode, and so do active assignments.

Things that follow from the order and are easy to trip over:

- **A mode set on an inbox or tenant makes the rollout percentage irrelevant** (rules 3 and 4 come first), and an inbox
  with its own mode is not restricted by `rolloutAllowlisted`, which only limits the percentage rollout.
- **`rolloutPercent: 0` is "no rollout configured"**: the system mode decides, which is NEW by default. It does not switch
  the engine off. To stop the engine for a tenant use `engineMode` LEGACY or SHADOW; for everyone use the kill switch.
- **The inbox mode beats the tenant mode.** When you put a tenant back to NEW, also clear any inbox that still carries
  SHADOW or LEGACY (an inbox policy that leaves `engineMode` out clears it).
- A conversation that already has an active assignment is answered `409 already-assigned` before any mode is looked at,
  and a retry with the same `Idempotency-Key` replays the stored answer whatever the mode is now.

## 2. Runbook

### 2.1 Emergency stop (kill switch)

```sql
-- stop the engine for every tenant; name yourself first if you want the audit to say who
SET allocation.actor = 'alice';
INSERT INTO allocation_system_flag (flag_key, flag_value) VALUES ('engine.enabled', 'false')
ON CONFLICT (flag_key) DO UPDATE SET flag_value = 'false', updated_at = now();
```

- Every running instance notices within `allocation.engine.version-poll-interval` (2 s by default; measured 0.5 to 1 s on
  two instances). No restart, no redeploy. The cache TTL (30 s) is not what bounds it.
- Allocate answers `409 engine-disabled` with `reason KILL_SWITCH`. A request already in flight finishes under the mode it
  started with. Status, preview, release and reassign keep working.
- **The queue dispatcher leaves waiting rows alone** while the switch is on, even when capacity is freed.
- Lift it: `DELETE FROM allocation_system_flag WHERE flag_key = 'engine.enabled';` (or set it to `'true'`). Waiting
  conversations are assigned within seconds (measured 2 to 4 s).
- Conversations that people assigned by hand while it was off are adopted when the engine resumes (section 3).
- The change is in the audit (section 4) with your name, or the database user when you did not set one.

### 2.2 Roll a tenant out

1. **Shadow first.** `PUT /api/v1/admin/allocation/policies/TENANT/<tenantId>` with `{"engineMode":"SHADOW", ...}` (keep the
   other settings, the PUT replaces the policy). The engine records its choice for every allocate and assigns nobody.
2. **Compare** with what the people did (only conversations that already had an assignee can be compared):

   ```sql
   SELECT count(*) FILTER (WHERE selected_agent_id = legacy_agent_id) AS agreed, count(*) AS compared
     FROM allocation_decision
    WHERE tenant_id = 1 AND mode = 'SHADOW' AND legacy_agent_id IS NOT NULL
      AND created_at > now() - interval '24 hours';
   ```

   The same figure is the gauge `allocation_shadow_agreement_ratio` (all tenants, last 24 h).
3. **Go live**: `engineMode` NEW, or start with `rolloutPercent` (and `rolloutAllowlisted` on chosen inboxes). Moving to
   NEW, or starting a rollout, adopts the conversations that were assigned by hand (section 3); the answer says how many
   (`importedConversations`).
4. **Back out**: `engineMode` LEGACY. Active assignments stay valid, new allocations are refused, the queue pauses and its
   rows wait until the tenant returns to NEW.

### 2.3 Restrict or stage the whole system

```sql
INSERT INTO allocation_system_flag (flag_key, flag_value) VALUES ('engine.tenant-allowlist', '12,57')
ON CONFLICT (flag_key) DO UPDATE SET flag_value = '12,57', updated_at = now();   -- only these tenants may use the engine
INSERT INTO allocation_system_flag (flag_key, flag_value) VALUES ('engine.mode', 'SHADOW')
ON CONFLICT (flag_key) DO UPDATE SET flag_value = 'SHADOW', updated_at = now();  -- default for tenants without a mode
```

An empty allowlist row (`''`) means no restriction and overrides a non-empty property. A row always beats the matching
property; deleting the row brings the property back. The database refuses an invalid value (`engine.mode` other than
LEGACY, SHADOW, NEW; `engine.enabled` other than `true`, `false`; a non-numeric allowlist).

Current state:

```sql
SELECT flag_key, flag_value, updated_at FROM allocation_system_flag ORDER BY flag_key;
```

### 2.4 Tune a tenant

Strategy, capacity, queue and skill routing are `PUT /api/v1/admin/allocation/policies/<TENANT|TEAM|INBOX>/<id>`;
a personal limit for one agent is `PUT /api/v1/admin/allocation/agents/<agentId>/capacity[?inboxId=<id>]`. Both take effect
on the next request. A strategy that is switched off by `allocation.strategies.enabled` is accepted in a policy and falls
back to BALANCED at run time; the decision records `strategy_requested` and `strategy_used` and the counter
`allocation_strategy_fallback_total` goes up. A per-request `strategyOverride` naming such a strategy falls back the same
way, and one that does not exist at all is refused with 400.

## 3. Cutover: adopting chats that were assigned by hand (FLAG-3)

The engine counts an agent's chats in `allocation_agent_state`, from its own `allocation_assignment` rows. A conversation
that someone assigned by hand (an assignee on `chat_conversation`, no assignment row) is invisible to it, so before a
tenant is served in NEW those conversations are **adopted**: an ACTIVE assignment with strategy `LEGACY_IMPORT` is written
for each open conversation that has an assignee, and the counters are aligned. It is one step per tenant, protected by a
per-tenant lock, and repeating it finds nothing left to do.

It happens when:

| What changed | When the adoption runs |
| --- | --- |
| A tenant or inbox policy is moved to NEW through API-8 | inside that call; the answer carries `importedConversations` |
| A tenant policy starts a percentage rollout (from 0 or none to above 0) | inside that call |
| The **system** mode, the **kill switch** or the **tenant allowlist** is changed by SQL | on each tenant's first allocate (or first queue row served) after the instance noticed the change, before the allocation transaction starts; once per tenant per change |

The adoption covers the whole tenant, not only the inbox that moved, because an agent's counter is global across inboxes.
It does not run at start-up and not for chats assigned by hand while the tenant stays in NEW: those become visible at the
next change above. Check what is still unadopted:

```sql
SELECT count(*) FROM chat_conversation c
 WHERE c.tenant_id = 1 AND c.assignee_agent_id IS NOT NULL AND c.status IN ('OPEN', 'PENDING', 'IN_PROGRESS')
   AND NOT EXISTS (SELECT 1 FROM allocation_assignment a
                    WHERE a.tenant_id = c.tenant_id AND a.conversation_id = c.id AND a.status = 'ACTIVE');
```

## 4. Audit

| Table | Holds | Actor |
| --- | --- | --- |
| `allocation_audit` | every assignment, queueing, release, reassignment, queue cancel, fail and retry | `actor_type` API or QUEUE, `actor_id` the caller (empty for the dispatcher) |
| `allocation_flag_audit` | every change of a policy, an agent capacity override and a **system-wide flag** | `actor_type` API (through API-8/9, `actor_id` from `X-Actor-Id` or the token) or SQL (`actor_id` is `allocation.actor` if the session set it, else the database user) |

Both are append-only (a trigger refuses UPDATE and DELETE). System flag rows have `scope_type = 'SYSTEM'` and no tenant, so
no tenant ever sees them. They are written by a trigger on `allocation_system_flag`, so any way of changing the table is
recorded, including `psql` and migrations.

```sql
-- who changed the system flags, newest first
SELECT changed_at, flag_key, old_value, new_value, actor_id
  FROM allocation_flag_audit WHERE scope_type = 'SYSTEM' ORDER BY id DESC LIMIT 20;
```

The application connects as the owner of the tables, so an operator with SQL access could still drop the trigger; a
separate application role without that right is a deployment step that is not done here (see `specs/allocation-security-review.md`).

## 5. Failure recovery

| Situation | What happens | What you do |
| --- | --- | --- |
| Instance killed | Committed work stays; the queue claims it held are reclaimed after `allocation.queue.claim-timeout` (60 s); outstanding events are delivered again at start-up (`spring.modulith.events.republish-outstanding-events-on-restart=true`); the counters are reconciled once at start-up | start it again |
| Database restarted | requests in flight answer `503 allocation-unavailable` with `Retry-After`; nothing is half committed | clients retry with the same `Idempotency-Key`; check the counters (section 6) |
| Pool exhausted or a lock timeout survives its retries | `503` with `Retry-After`, never 500 | add capacity or lower the load; see `performance/allocation/README.md` |
| Uncertain commit (connection lost after COMMIT) | `503`; the server never allocates again by another path | the client retries with the same key; the server first looks for an active assignment |
| Conversations stuck `FAILED` in the queue | dead-lettered after `allocation.queue.max-attempts` | fix the cause, then `POST /api/v1/admin/allocation/queue/retry` (optionally `?inboxId=`) |

## 6. Reconciliation

`CounterReconciler` compares every agent's counter with the number of ACTIVE assignment rows at start-up and then every
`allocation.reconcile.interval` (5 minutes), corrects any difference and counts it in `allocation_counter_drift_total`,
which should stay at 0 (anything above is a bug and logs at ERROR). To look yourself:

```sql
SELECT s.tenant_id, s.agent_id, s.active_chat_count AS counter, count(a.id) AS active_rows
  FROM allocation_agent_state s
  LEFT JOIN allocation_assignment a
         ON a.tenant_id = s.tenant_id AND a.agent_id = s.agent_id AND a.status = 'ACTIVE'
 GROUP BY s.tenant_id, s.agent_id, s.active_chat_count
HAVING s.active_chat_count <> count(a.id);
```

An empty result is correct. Waiting rows by status for one tenant:

```sql
SELECT status, count(*) FROM allocation_queue WHERE tenant_id = 1 GROUP BY status;
```

## 7. Configuration reference

Properties live in `application.properties` and can be overridden from the environment or the command line. The spec
names some keys differently; the right-hand column says where.

| Property | Default | Meaning | Also settable by SQL / API | Spec name |
| --- | --- | --- | --- | --- |
| `allocation.engine.enabled` | `true` | kill switch | `engine.enabled` row | `allocation.engine.enabled` (spec default `false`) |
| `allocation.engine.mode` | `NEW` | system mode | `engine.mode` row; tenant and inbox policy | `allocation.engine.mode` (spec default `LEGACY`) |
| `allocation.engine.tenant-allowlist` | empty (no restriction) | tenants allowed to use the engine | `engine.tenant-allowlist` row | same |
| `allocation.engine.cache-ttl` | `30s` | how long resolved flags are cached per (tenant, inbox) | none | `allocation.config.cache-ttl` |
| `allocation.engine.version-poll-interval` | `PT2S` | how often an instance checks for a configuration change | none | (implementation detail of FLAG-5/6) |
| `allocation.strategy` | `BALANCED` | default strategy | policy `strategy` | same |
| `allocation.strategies.enabled` | all five | strategies that may be used; others fall back to BALANCED | none | same |
| `allocation.default.max-active-chats` | `3` | chat limit when no policy or override says otherwise | policy `maxActiveChats`, agent override | same |
| `allocation.agent-capacity.enabled` | `true` | honour per-agent overrides; `false` ignores them | none | same |
| `allocation.queue.enabled` | `true` | queue when nobody can take a chat | policy `queueEnabled` (inbox, tenant) | same |
| `allocation.queue.poll-interval`, `batch-size`, `max-attempts`, `max-depth`, `claim-timeout`, `order`, `reopen-priority`, `preferred-wait`, `position-cap` | `PT2S`, 20, 20, 10000, `60s`, `EARLIEST_CREATED`, 100, `30s`, 1000 | queue behaviour | none | section 8 |
| `allocation.queue.dispatcher-enabled` | `true` | `false` stops the dispatcher and its wake-ups | none | |
| `allocation.presence.max-age` | `60s` | a heartbeat older than this is `PRESENCE_STALE` | none | |
| `allocation.reconcile.interval` | `PT5M` | counter reconciliation | none | |
| `allocation.idempotency.ttl`, `in-progress-timeout` | `24h`, `30s` | idempotency records | none | |
| `allocation.db.max-retries`, `lock-timeout` | 3, `2s` | bounded database retries | none | |
| `allocation.scheduling.enabled` | `true` | every `@Scheduled` job of the module checks it | none | |
| `allocation.security.mode` | `HEADER` | `JWT` for anything exposed (secret in `ALLOCATION_SECURITY_JWT_SECRET`, at least 32 bytes) | none | |
| `allocation.rate-limit.enabled`, `allocate-per-second`, `preview-per-second` | `true`, 50, 5 | per-tenant limits, per instance | none | |
| `allocation.setup.enabled` | `true` | the development setup API under `/api/v1/setup` | none | |

Precedence of a flag: the SQL row (system flags only) beats the property; an inbox policy beats a tenant policy beats the
property, field by field.
