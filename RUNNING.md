# Smart Parking System — How to Start and Run

Spring Boot 4.1 / Java 21 service backed by **PostgreSQL 17**. Vehicle entry and exit trigger events that allocate a slot, create a bill and send a notification.

There are two ways to run it. **Option A (everything in Docker)** is the simplest.

| | Option A — all in Docker | Option B — app on your machine, DB in Docker |
|---|---|---|
| Use when | You just want it running | You are developing / debugging code |
| Needs | Docker Desktop | Docker Desktop, JDK 21+, Maven 3.9+ |
| App URL | http://localhost:9191 | http://localhost:9191 |
| DB port on host | 5433 | 5433 |

> Do not run both at the same time — they both use port **9191**.

---

## Prerequisites

- **Docker Desktop** running (check with `docker version`).
- For Option B and for running tests: **JDK 21 or newer** (`java -version`) and **Maven** (`mvn -version`).
- Free ports: **9191** (app) and **5433** (PostgreSQL). If 9191 is taken, see [Troubleshooting](#troubleshooting).

Open a terminal in the project root (the folder containing `pom.xml` and `docker-compose.yml`).

---

## Option A — Run everything in Docker

### Start
```bash
docker compose up -d --build
```
This builds the app image (Maven build inside Docker, so the first run downloads dependencies and takes a few minutes), starts PostgreSQL, waits until it is healthy, then starts the app.

### Check it is up
```bash
docker compose ps                 # both containers should be "Up" (postgres "healthy")
docker compose logs -f app        # look for: Started ModulithAllocationServiceApplication
```
Press `Ctrl+C` to leave the log view; the containers keep running.

### Stop
```bash
docker compose down               # stop and remove containers, KEEP the database data
docker compose down -v            # stop and also DELETE the database data (fresh start)
```

### Rebuild after changing code
```bash
docker compose up -d --build
```

### Use a different host port for the app
```bash
APP_PORT=9300 docker compose up -d          # Git Bash / Linux / macOS
$env:APP_PORT=9300; docker compose up -d    # PowerShell
```

---

## Option B — App on your machine, database in Docker

### 1. Start only the database
```bash
docker compose up -d postgres
```

### 2. Run the app
```bash
mvn spring-boot:run
```
The Maven plugin already passes `-Duser.timezone=Asia/Kolkata` (see [Time zone](#time-zone)). If you start the app from an IDE instead, add that flag to the JVM options yourself.

### 3. Stop
Press `Ctrl+C` in the terminal running Maven, then optionally `docker compose down`.

---

## Try the API

| Action | Request |
|---|---|
| Vehicle enters | `POST /parking/entry?vehicleNumber=KA01AB1234` |
| Vehicle exits | `POST /parking/exit?vehicleNumber=KA01AB1234` |

```bash
curl -X POST "http://localhost:9191/parking/entry?vehicleNumber=KA01AB1234"
curl -X POST "http://localhost:9191/parking/exit?vehicleNumber=KA01AB1234"
```

Other URLs:
- Swagger UI: http://localhost:9191/swagger-ui.html
- BootUI developer console: http://localhost:9191/bootui

Behavior to know:
- Three slots (**A1, A2, B1**) are created automatically on first startup. A fourth vehicle gets an error ("No available slots!") until one exits.
- Billing is ₹50 per hour with a **₹20 minimum**.
- Exiting a vehicle that has no active entry returns HTTP 500.
- The app prints notification / allocation / billing messages to its console log.

---

## Try the chat allocation API

A separate feature (spec: `specs/Chat Allocation Engine — Specification.md`) that assigns customer conversations to agents without ever exceeding an agent's capacity (default 3 chats). Tenants, inboxes, agents, skills and conversations come from a development **setup API** (`/api/v1/setup`, step 1 below; switch it off with `allocation.setup.enabled=false`), or from SQL.

**Who is calling.** Two modes (`allocation.security.mode`):

- `HEADER` (the default, for your own machine): every call needs `X-Tenant-Id: <tenant id>`. Optional `X-Role` (`AGENT`, `SUPERVISOR`, `TENANT_ADMIN`, `SYSTEM`; **no header means `TENANT_ADMIN`**, so the examples below just work), `X-Agent-Id` (needed for `AGENT`) and `X-Actor-Id` (who to write in the audit). These headers are **not authenticated**: anyone who can reach the port can claim any tenant and role. The log says so at start-up.
- `JWT`: set `ALLOCATION_SECURITY_JWT_SECRET` (at least 32 characters) and `ALLOCATION_SECURITY_MODE=JWT`, then send `Authorization: Bearer <token>`. The token is an HS256 JWT with claims `tenant_id`, `role`, `agent_id` (for agents), `sub` (audit name) and `exp`. `X-Tenant-Id` is then ignored. Wrong, expired or missing token: `401`; not allowed for the role: `403`. What each role may do is the table in `specs/allocation-security-review.md`.

Allocation is limited to 50 requests per second per tenant (preview 5 per second) on each instance: beyond that you get `429` with `Retry-After` (`allocation.rate-limit.*`).

```bash
# 1a) Create the data over HTTP (SYSTEM creates the tenant; its X-Tenant-Id is ignored, use any number)
B=http://localhost:9191/api/v1/setup
curl -s -X POST $B/tenants -H 'X-Tenant-Id: 0' -H 'X-Role: SYSTEM' -H 'Content-Type: application/json' -d '{"name":"demo"}'        # note the id: T
curl -s -X POST $B/inboxes -H 'X-Tenant-Id: T' -H 'Content-Type: application/json' -d '{"name":"support"}'                          # inbox id: I
curl -s -X POST $B/agents  -H 'X-Tenant-Id: T' -H 'Content-Type: application/json' -d '{"name":"ana","presence":"ONLINE","inboxIds":[I]}'
curl -s -X POST $B/agents  -H 'X-Tenant-Id: T' -H 'Content-Type: application/json' -d '{"name":"bo","presence":"ONLINE","inboxIds":[I]}'
curl -s -X POST $B/conversations -H 'X-Tenant-Id: T' -H 'Content-Type: application/json' -d '{"inboxId":I}'                         # conversation id: C
# presence goes stale after 60 s: curl -X PUT $B/agents/AGENT/presence -H 'X-Tenant-Id: T' -H 'Content-Type: application/json' -d '{"status":"ONLINE"}'
# (the Bruno collection in bruno/chat-allocation runs all of this in folder '0 Setup' and keeps the ids)

# 1b) Or seed with SQL: a tenant, an inbox, two online agents and an open conversation
docker exec -i smartparking-postgres psql -U postgres -d smartparking <<'SQL'
INSERT INTO chat_tenant(name) VALUES ('demo');                         -- note the ids it prints/uses below
INSERT INTO chat_inbox(tenant_id, name) SELECT max(id), 'support' FROM chat_tenant;
INSERT INTO chat_agent(tenant_id, name) SELECT max(id), 'ana' FROM chat_tenant;
INSERT INTO chat_agent(tenant_id, name) SELECT max(id), 'bo'  FROM chat_tenant;
INSERT INTO chat_agent_inbox SELECT a.tenant_id, a.id, (SELECT max(id) FROM chat_inbox) FROM chat_agent a WHERE a.tenant_id = (SELECT max(id) FROM chat_tenant);
INSERT INTO chat_agent_presence SELECT tenant_id, id, 'ONLINE', now() FROM chat_agent WHERE tenant_id = (SELECT max(id) FROM chat_tenant);
INSERT INTO chat_conversation(tenant_id, inbox_id, status) SELECT max(id), (SELECT max(id) FROM chat_inbox), 'OPEN' FROM chat_tenant;
SELECT (SELECT max(id) FROM chat_tenant) AS tenant, (SELECT max(id) FROM chat_conversation) AS conversation, (SELECT string_agg(id::text, ',') FROM chat_agent WHERE tenant_id = (SELECT max(id) FROM chat_tenant)) AS agents;
SQL

# 2) Call the API (replace T, C and the agent ids with the values printed above)
B=http://localhost:9191/api/v1
KEY=$(python -c "import uuid; print(uuid.uuid4())")     # any new UUID; PowerShell: [guid]::NewGuid()
curl -i -X POST "$B/conversations/C/assignment" -H "X-Tenant-Id: T" -H "Idempotency-Key: $KEY"   # allocate (key is required)
curl    "$B/conversations/C/assignment" -H "X-Tenant-Id: T"                                              # status + history
curl    "$B/conversations/C/assignment/candidates" -H "X-Tenant-Id: T"                                   # preview, changes nothing
curl -X PUT "$B/conversations/C/assignment" -H "X-Tenant-Id: T" -H "Content-Type: application/json" -d '{"targetAgentId": 2}'
curl -X DELETE "$B/conversations/C/assignment" -H "X-Tenant-Id: T" -H "Content-Type: application/json" -d '{"reason":"RESOLVED"}'
curl    "$B/agents/1/allocation-capacity" -H "X-Tenant-Id: T"
```

Things to know:
- Repeating a request with the **same `Idempotency-Key`** returns the original response with `Idempotent-Replay: true`; the same key with a different request returns 422.
- Errors are RFC 9457 `application/problem+json` (`type` is `urn:chatallocation:problem:<name>`): 409 `already-assigned` / `no-capacity` / `no-eligible-agent` / `target-at-capacity` / `agent-not-eligible`, 404 `conversation-not-found` / `agent-not-found`, 422 `conversation-not-allocatable` / `idempotency-key-reused`, 400 `validation-error`, 503 `allocation-unavailable`.
- **When every agent is full the conversation is queued**: the answer is `202` with `"state":"QUEUED"` and its place in line, and it is assigned automatically (oldest first) as soon as capacity frees up, normally within about a second of a release. Check progress with `GET .../assignment` (`ASSIGNED`, `QUEUED` with `queue.position`, or `FAILED`).
- A conversation that cannot be served after `allocation.queue.max-attempts` (default 20) tries becomes `FAILED`. Return those to the queue with `POST /api/v1/admin/allocation/queue/retry` (optional `?inboxId=`; add an `Idempotency-Key` to make it retry-safe). A tenant can hold at most `allocation.queue.max-depth` (10,000) waiting conversations, after which new ones get `503 queue-full`.
- **Rollout controls.** The engine is on for every tenant by default. To restrict or stage it:
  - Per tenant or inbox, over HTTP: `PUT /api/v1/admin/allocation/policies/TENANT/<tenantId>` (or `INBOX/<id>`, `TEAM/<id>`) with a JSON body such as `{"engineMode":"SHADOW"}` (modes: `LEGACY`, `SHADOW`, `NEW`) or `{"rolloutPercent":25}` (tenant only; add `"rolloutAllowlisted":true` on chosen inboxes to limit the rollout to them). The PUT **replaces** the whole policy at that scope, so include the other settings you want to keep (`maxActiveChats`, `strategy`, `queueEnabled`). Add `X-Actor-Id: <name>` to have the change attributed in the audit. Moving a scope to `NEW` also adopts conversations that were assigned by hand.
  - Runbook, cutover rules, audit queries and the full configuration reference are in [OPERATIONS.md](OPERATIONS.md).
  - **Emergency kill switch**, for the whole system, by SQL (there is deliberately no HTTP endpoint for system-wide flags, since this app has no authentication): `INSERT INTO allocation_system_flag(flag_key, flag_value) VALUES ('engine.enabled','false') ON CONFLICT (flag_key) DO UPDATE SET flag_value='false';` Every instance notices within a couple of seconds (it polls a configuration version, `allocation.engine.version-poll-interval`). Undo with `DELETE FROM allocation_system_flag WHERE flag_key='engine.enabled';`. The same table also takes `engine.mode` (`LEGACY`/`SHADOW`/`NEW`) and `engine.tenant-allowlist` (comma-separated tenant ids; empty = everyone).
  - While a request is not in `NEW` mode, allocate answers `409 engine-disabled` (the body says which mode and why) and assigns nobody; existing assignments can still be released, reassigned and read.
  - Per-agent ceilings: `PUT /api/v1/admin/allocation/agents/<agentId>/capacity[?inboxId=<id>]` with `{"maxActiveChats":5}`; `GET` and `DELETE` on the same path.
  - `GET .../assignment` now includes `lastDecision`: why the conversation was or was not assigned (mode, outcome, rejected agents and reasons).
- **Monitoring.**
  - Metrics for Prometheus: `GET /actuator/prometheus` (also `/actuator/health`). Look for `allocation_requests_total`, `allocation_failed_total{result=...}`, `allocation_duration_seconds`, `allocation_db_transaction_duration_seconds`, `allocation_queue_depth`, `allocation_active_chats`, `allocation_retry_total`, `allocation_queue_failed_total` and **`allocation_counter_drift_total` (anything above zero is a bug and also logs at ERROR)**. No metric ever carries a tenant, agent or conversation id.
  - Every decision writes one JSON line on logger `chatallocation.decision` with `decisionId`, `tenantId`, `conversationId`, `agentId`, `mode`, `strategy`, `result`, `candidatesEvaluated`, `attempts`, `durationMs`, `correlationId` (from `X-Correlation-Id`) and a hash of the Idempotency-Key. Never message content.
  - Every assignment, queueing, release, reassignment and queue cancel / fail / retry is recorded in the table `allocation_audit`, and `allocation_flag_audit` records configuration changes. Both refuse updates and deletes.
  - Domain events (`ConversationAssigned`, `ConversationQueued`, `AssignmentReleased`, `ConversationReassigned`) are published after commit through the Spring Modulith registry (table `event_publication`); a delivery that failed is retried when the application restarts.
- **Load testing.** `performance/allocation/` measures the engine under load with k6, entirely in Docker: `./run.sh smoke`, `./run.sh baseline`, `./run.sh multi-instance` (up to 4 instances on one database), `./run.sh race` and more. Each run writes a report with latency percentiles, outcome counts, the database correctness assertions, CPU use during the load and the most expensive SQL statements; the exit code says whether it passed. See `performance/allocation/README.md` and `performance/allocation/query-plans-1m.md` (query plans on one million assignments).
- To switch the queue off for a tenant or inbox, insert an `allocation_policy` row with `queue_enabled = false` (then a full inbox answers 409 `no-capacity` again).
- Capacity, strategy, queue and skill-routing settings are changed with `PUT /api/v1/admin/allocation/policies/<TENANT|TEAM|INBOX>/<id>` (tenant admin; `strategy` is `BALANCED`, `ROUND_ROBIN`, `LEAST_LOADED`, `SKILL_BASED` or `WEIGHTED_ROUND_ROBIN`, `skillRoutingEnabled` turns skill routing on) and `.../agents/<id>/capacity`.
- **Optional body of the allocate call** (all fields optional): `{"strategyOverride":"ROUND_ROBIN","priority":5,"preferredAgentId":3}`. `strategyOverride` needs a supervisor or the system, `priority` (0-1000) is the place in the queue if nobody is free, `preferredAgentId` is tried first.
- **Skills.** With skill routing on for the inbox, a conversation listed in `chat_conversation_skill` goes only to agents who hold **every** skill it needs (`chat_agent_skill`, level 1-10); the others show up as `SKILL_MISMATCH` in the preview. `SKILL_BASED` prefers the agent with the highest total level. These tables are stand-ins: fill them with SQL until a skills module exists. An agent listed in `allocation_routing_exclusion` for an inbox never gets its conversations (`EXCLUDED_BY_RULE`).
- **Snooze and reopen.** `POST /api/v1/conversations/C/assignment/snooze` frees the agent's slot and marks the conversation `PARKED` (the status shows `preferredAgentId`). `POST .../assignment/reopen` hands it back to that agent, or, if they are full, puts it at the head of the queue and holds it for them for 30 seconds (`allocation.queue.preferred-wait`) before anyone may take it. `allocation.queue.order=LONGEST_WAITING` orders the queue by the customer's last message (`chat_conversation.last_customer_message_at`) instead of the conversation age.

---

## Database

| Setting | Value |
|---|---|
| Engine | PostgreSQL 17 (container `smartparking-postgres`) |
| Database | `smartparking` (schema `public`) |
| Host / port (from your machine) | `localhost` / `5433` |
| User / password | `postgres` / `123456789` (local development only) |
| Inside Docker network | `postgres:5432` (used by the app container) |

Tables are created automatically by Hibernate (`ddl-auto=update`):

| Table | Filled by | Content |
|---|---|---|
| `parkingentry` | entry / exit | One row per visit: entry time, exit time, `active` flag |
| `slot` | startup seed + allocation | Slots A1, A2, B1 and whether each is free |
| `billingrecord` | exit | One bill per exit |
| `event_publication` | Spring Modulith | Event tracking (empty while all listeners are synchronous) |
| `chat_*`, `allocation_*`, `flyway_schema_history` | Flyway (chat allocation engine) | Stand-in tenants/agents/conversations plus assignments and agent counters; see `specs/` |

Inspect the data:
```bash
docker exec -it smartparking-postgres psql -U postgres -d smartparking
```
Then, for example: `select * from parkingentry;` · `select * from slot order by id;` · `select * from billingrecord;` · `\q` to quit.

Or connect with pgAdmin / DBeaver using the host, port, database and credentials above.

The data lives in the Docker volume `pgdata`, so it survives `docker compose down` and restarts. Only `docker compose down -v` deletes it.

---

## Tests, coverage and Sonar

```bash
mvn test        # 223 tests. Parking tests use in-memory H2; the chat-allocation tests start PostgreSQL 17
                # with Testcontainers, so Docker Desktop must be running
mvn verify      # tests + JaCoCo coverage gate (fails below 95% line/branch coverage)
```

Sonar analysis (SonarQube must be running on port 9000):
```bash
docker start sonarqube
mvn verify sonar:sonar -Dsonar.host.url=http://localhost:9000 -Dsonar.token=<YOUR_SONAR_TOKEN>
```
Wait for http://localhost:9000/api/system/status to report `"status":"UP"` before running the analysis, otherwise the scan fails with "Failed to connect to localhost:9000". Results: http://localhost:9000/dashboard?id=smartparking-system

---

## Troubleshooting

**`ports are not available: ... 0.0.0.0:9191 ... Only one usage of each socket address`**
Something else is already on port 9191, usually an earlier `mvn spring-boot:run` that was not stopped. Find and stop it:
```powershell
netstat -ano | findstr :9191
taskkill /PID <pid> /F
```
Or sidestep it with `APP_PORT=9300 docker compose up -d`.

**PostgreSQL port 5432 already in use**
A native PostgreSQL service on Windows may own 5432. That is why this project maps the container to **5433**. Do not change the mapping to 5432 unless you stop that service.

**`FATAL: invalid value for parameter "TimeZone": "Asia/Calcutta"`**
See [Time zone](#time-zone).

**`No available slots!`**
All three slots are in use. Exit a vehicle, or reset with `docker compose down -v` followed by `docker compose up -d`.

**Reset everything to a clean state**
```bash
docker compose down -v
docker compose up -d --build
```

**App container exits right after starting**
`docker compose logs app` shows the reason. It usually means the database was not reachable; confirm `docker compose ps` shows `smartparking-postgres` as healthy.

### Time zone
Windows reports the legacy zone id `Asia/Calcutta`, which the PostgreSQL image rejects when the app connects. The fix is the JVM flag `-Duser.timezone=Asia/Kolkata` (the same zone, current name). It is already applied in the Dockerfile and in the Maven plugin configuration in `pom.xml`; add it manually only when launching from an IDE.

---

## Files involved

| File | Purpose |
|---|---|
| `Dockerfile` | Two-stage build: Maven builds the jar, a slim Java 21 runtime runs it |
| `docker-compose.yml` | `postgres` and `app` services, `pgdata` volume, `APP_PORT` override |
| `.dockerignore` | Keeps `target/`, `specs/`, etc. out of the image build |
| `src/main/resources/application.properties` | Datasource for Option B (`localhost:5433`); the app container overrides it with `SPRING_DATASOURCE_*` environment variables |
| `src/test/resources/application-test.properties` | Switches the parking tests to in-memory H2 and disables Flyway for them |
| `src/main/resources/db/migration/chatallocation/` | Flyway migrations for the chat allocation engine (applied automatically on startup) |

## Security note
`bootui.enabled=ON` in `application.properties` keeps the BootUI developer console (`/bootui`) on everywhere. It records every SQL statement, and in a load test it cost roughly a sixth of the throughput. Fine on your own machine; set `BOOTUI_ENABLED=OFF` (or delete the line) anywhere else.

The allocation API runs in `HEADER` mode by default, which trusts the caller; switch to `JWT` before exposing it (see "Try the chat allocation API"). `/actuator/prometheus`, Swagger UI and BootUI have no authentication. The database password and the Sonar token are currently stored in plain text in `docker-compose.yml` and `application.properties`. That is acceptable for a local demo only. Before sharing or deploying, move them to environment variables or a secrets store, and regenerate the Sonar token.
