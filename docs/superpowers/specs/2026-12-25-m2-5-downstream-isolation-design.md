# M2.5 — Per-User Downstream Processes and Per-Session Downstream Sessions — Design

Status: draft for owner approval · Date: 2026-12-25 · Parent designs:
[`2026-12-20-agent-gateway-design.md`](2026-12-20-agent-gateway-design.md) (§5.2a, §5.3 step 3–4),
[`2026-12-20-m2-inbound-oauth-agent-registry-design.md`](2026-12-20-m2-inbound-oauth-agent-registry-design.md) (§2)

## 1. Intent and why

M2 made every request say which tenant, user and agent it comes from. Behind the gateway, though,
everyone still shares the same downstreams: one filesystem server process and one mock-CRM MCP
session serve every agent of every tenant (`DownstreamRegistry`; ADR-0003 "Known limitations").
Anything a downstream keeps in memory for one caller is therefore visible to the next, across
tenants. That shared state is the channel M2.5 closes.

M2.5 makes the gateway's isolation real below the identity layer:

- **Filesystem (stdio): one process per user** (owner decision, 2026-12-25: "they should get their
  own"), started the first time that user needs it, stopped when idle, with caps (owner decision:
  approach A). Each process sees only its tenant's workspace.
- **Mock CRM (Streamable HTTP): one downstream MCP session per agent session**, opened on first use
  and closed when the agent session ends. This is what parent spec §5.3 step 4 always asked for
  ("maps it to per-downstream sessions"; `DELETE /mcp` tears them down).

For the portfolio, M2.5 is the multi-tenancy proof a reviewer can watch: Alice (acme) and Carol
(globex) use the same agent through the same gateway and each sees only their own tenant's files.

## 2. Goals, non-goals, anti-goals

**Goals**
1. No downstream process or downstream MCP session is ever shared between two users, or between two
   tenants. (Exception: downstreams explicitly configured `isolation: shared`, §5.1, which compose
   does not use.)
2. stdio downstreams run one process per (tenant, user), started lazily, stopped after an idle
   timeout, bounded by a global cap and a per-tenant cap.
3. Each process is pointed at its tenant's own workspace through a `{tenant}` placeholder in the
   configured command.
4. HTTP downstreams get one MCP session per agent session, opened lazily and closed (HTTP `DELETE`
   with its `Mcp-Session-Id`) when the agent session ends by `DELETE /mcp`, idle expiry or sweep.
5. Tool lists and `notifications/tools/list_changed` follow the same boundaries: an agent sees the
   tools of its own instances, and a change on one user's instance is announced only to that user's
   agent sessions.
6. A two-tenant demo (`demo/m2-5-demo.sh`) and an ADR (0007) recording the model and its residual
   risks.

**Non-goals**
- Gateway policy on paths or tools (Cedar, M3). In M2.5, Carol asking for an acme path is refused by
  *her own* filesystem server, because her process was never given that directory.
- Minted downstream tokens and a CRM that partitions data by tenant (M4). The mock CRM keeps one
  global data set; per-session isolation is proven by tests, not by the demo.
- OS-level sandboxing of each process (separate Unix users, mount namespaces, containers). See §8.
- A kill switch that stops a revoked agent's processes (later milestone).
- Pre-warming, pooling or reusing processes between users (approach B, rejected).

**Anti-goals** (failure even if it technically works)
- Any path by which one user's request reaches another user's process or session: a cache keyed on
  less than (tenant, user), a fallback to a "default" instance, or an error path that retries on
  another instance.
- A tenant id or user value reaching a command line or path unvalidated.
- An unbounded number of processes or downstream sessions.
- Losing M1/M2 guarantees: fail-closed `tools/call`, handshake-before-traffic, refusal of
  server-initiated requests, per-call progress routing, session ownership checks.

## 3. Constraints

- Java 21, Spring Boot 4.2.1, virtual threads; the existing thin MCP layer (ADR-0001). No new
  runtime dependencies expected.
- `StdioDownstreamTransport`, `HttpDownstreamTransport` and `DownstreamClient` keep their security
  properties (see their class comments); M2.5 composes them, it does not weaken them.
- Tool names stay `<serverId>.<toolName>` (ADR-0004); policy in M3 keys on them, so they must not
  gain a tenant or user part.
- Public repo: no environment-specific paths or secrets; demo values only.
- Commit by path; tests with every feature; security reasoning in commits and the ADR.

## 4. Approaches

Owner picked **A** on 2026-12-25.

| | How | Trade-off |
|---|---|---|
| **A. Lazy per-user process (chosen)** | Start a user's process on first need, stop it after idle, cap the total and per tenant; over the cap ⇒ "downstream busy" | First call after an idle stop waits ~1–2 s for Node to start; simplest lifecycle |
| B. Pre-started pool per tenant | Lend a warm process to one user exclusively; kill and restart it when returned | No start-up wait, but lend/return/scrub logic is more to get right, and an un-scrubbed return would leak state between users |
| C. One process per agent session | As A, keyed by agent session | Strictest, but up to 10 sessions per user ⇒ many more Node processes, and nothing extra to see in the demo |

For HTTP downstreams there is one sensible way: a session per agent session, as parent spec §5.3
specifies. A per-user HTTP session was considered and dropped: the parent spec already ties
downstream sessions to agent sessions and their `DELETE`, and an HTTP session costs one round trip,
not a process.

## 5. Design

### 5.1 Configuration

Each `gateway.downstreams[*]` entry gains:

```yaml
gateway:
  downstreams:
    - id: fs
      transport: STDIO
      command: [mcp-server-filesystem, "/workspace/{tenant}"]
      isolation: per-user          # default for STDIO
      idle-timeout: 10m            # per-user only; default 10m
      max-instances: 20            # per-user only; default 20, across all tenants
      max-instances-per-tenant: 10 # per-user only; default 10
    - id: crm
      transport: HTTP
      url: http://mock-crm:8081/mcp
      isolation: per-session       # default for HTTP
```

- `isolation` ∈ `per-user` (STDIO only), `per-session` (HTTP only in M2.5), `shared` (either).
  Defaults: STDIO ⇒ `per-user`, HTTP ⇒ `per-session`. `shared` keeps today's behaviour, logs a WARN
  at startup naming the server ("shared across all principals"), and exists for tests and for
  downstreams that hold no caller state. Invalid combinations fail startup.
- `{tenant}` may appear in `command` elements and `env` values of a `per-user` server, and nowhere
  else. It is replaced by the caller's tenant id, which `IdentityProperties` already restricts to
  `^[a-z][a-z0-9-]{0,31}$` (path- and argv-safe). A `{tenant}` in a `shared` or HTTP entry, or any
  other `{...}` placeholder, fails startup. There is deliberately no `{user}` placeholder: user ids
  are IdP-issued strings the gateway does not control.
- A `per-user` server whose command and env contain no `{tenant}` starts, but logs a startup WARN
  ("per-user processes share one configuration across tenants") (my call: failing would break the
  fake-server test configs, and per-user processes still isolate process state).
- Caps must be positive and `max-instances-per-tenant ≤ max-instances`.

### 5.2 Per-user stdio instances

A new component (working name `UserProcessPool`, one per `per-user` server) owns the instances of
that server, keyed by **(tenantId, userSub)**.

- **Key choice (my call, owner to confirm):** keyed by user, not by user + agent, following the owner's
  words "each user gets their own". Alice's `coding-agent` and `support-agent` therefore share
  Alice's process. Isolation between two agents of one user is the gateway's job (session
  ownership now, Cedar in M3), not the process boundary's.
- **Start:** on the first `tools/list` or `tools/call` from that user that needs this server. The
  pool builds a `StdioDownstreamTransport` with the tenant-substituted command and a fresh
  `DownstreamClient`, connects it (handshake), and lists its tools. Concurrent first requests from
  the same user start exactly one instance (single-flight); the others wait for it, bounded by the
  server's `timeout`.
- **Caps:** before starting, the pool checks the global and per-tenant caps. Over a cap, nothing is
  started and the caller gets the existing "downstream unavailable" handling (§5.4) with message
  `Downstream at capacity`, and a WARN log with server and tenant (not the user id). An instance
  counts against the caps from the moment its start begins until it is fully stopped, including
  while it is restarting after a crash. No eviction of other users' instances (my call: eviction
  would let one user's traffic stop another user's work; refusing is simpler and fair; owner may override).
- **Idle stop:** an instance with no call in flight and no call for `idle-timeout` is closed (stdin
  closed, process destroyed, as `StdioDownstreamTransport.close()` does today) and removed. A
  periodic sweep (e.g. every 30 s) finds idle instances; a call in flight keeps an instance alive
  however long it runs. Removal and a concurrent new request for the same user must not race: the
  new request either gets the old instance (before it is marked stopping) or starts a fresh one,
  never a stopping one.
- **Start failure (my call):** if an instance's first start or handshake fails (e.g. a tenant with
  no `/workspace/<tenant>` directory), it is torn down at once, its cap slot is freed, and the call
  fails with `-32001`. The next call tries a fresh start, rate-limited per (server, tenant) to one
  attempt every few seconds so a broken tenant cannot spin up processes in a loop.
- **Crash after start:** `StdioDownstreamTransport` keeps its restart-with-backoff behaviour per
  instance, and `DownstreamClient` re-handshakes (on demand, as today; there is no per-instance
  background retry loop). While it is down, that user's calls fail with `-32001`. Failed calls do
  not reset the idle clock (my call), so an instance that never recovers is stopped at its idle
  timeout and its slot freed. One user's crashing process affects no one else.
- **Shutdown:** closing the gateway closes every instance.
- **Environment:** as today, the child environment is cleared and only configured `env` entries
  (after `{tenant}` substitution) are set: no credentials, no gateway environment.

### 5.3 Per-session HTTP downstream sessions

A second component (working name `SessionDownstreams`) maps each agent session id to its own
`DownstreamClient`s for `per-session` servers.

- **Open:** on the agent session's first `tools/list` or `tools/call` that needs the server: a new
  `HttpDownstreamTransport` (sharing the one `HttpClient`), a new `DownstreamClient`, handshake. The
  CRM gives it its own `Mcp-Session-Id`.
- **Close:** when the agent session ends, through SessionManager's single end path (terminate,
  expiry found by lookup, sweep), every downstream client of that session is closed; the HTTP
  transport sends `DELETE` with its session id, as `HttpDownstreamTransport.close()` does today.
  Closing must not block the agent's `DELETE /mcp` response on a slow downstream (close
  asynchronously, bounded).
- **Bound:** at most one client per (agent session, server), so the number of downstream sessions is
  bounded by the existing agent-session caps (10 per principal, 10 000 global). No new cap.
- **Outage back-off (my call):** a failed open records, per server, only the time of the failure
  (no session state). For the next 5 s, other sessions do not try to open that server: `tools/list`
  omits its tools and `tools/call` fails fast with `-32001`. This keeps a CRM outage from making
  every request wait out connect timeouts and from flooding the CRM with handshakes.
- **Loss:** if the CRM drops the session (HTTP 404), today's re-initialize behaviour applies to that
  agent session's client only.

### 5.4 Request routing

- `tools/list`: the result is the namespaced tools of every server the caller can use: `shared`
  servers from the existing catalog snapshot; `per-user` servers from the caller's instance (started
  if needed); `per-session` servers from the agent session's client (opened if needed). A server
  that is unavailable, over its cap, or fails to list contributes no tools, as today, and the other
  servers' tools are still returned.
- `tools/call`: resolve `<serverId>.<toolName>` as today, then pick the client for that server **for
  this caller**: the shared client, the caller's per-user instance, or the session's own client. If
  it cannot be obtained, the call fails with `-32001` (`Downstream unavailable` or `Downstream at
  capacity`), HTTP 200, as today. The tool must exist in the tool list of the instance that will
  serve it; unknown ⇒ `-32602 Unknown tool`, as today.
- The caller is the M2 `CallerIdentity` and the agent session already found by `findOwned`; nothing
  new is read from the request.

### 5.5 Catalog and notifications

`ToolCatalog` today holds one snapshot per server and is refreshed on each server's (re-)handshake.
It becomes caller-aware:

- `shared` servers: unchanged.
- `per-user` and `per-session` servers: each instance/client keeps its own tool snapshot, refreshed
  after each of its handshakes and on its `list_changed`.
- `list_changed` from a `per-user` instance is coalesced (the existing 250 ms window) and sent only
  to the live agent sessions of that (tenant, user); from a `per-session` client, only to that
  agent session. A re-handshake after a crash counts as a change, as today. Starting an instance for
  the first time does not send `list_changed` (the agent has not seen a list from it yet). Whether a
  restart after an idle stop sends one is left to the builder (harmless either way).
- `AgentEventStreams.broadcast` keeps existing for `shared` servers only.

### 5.6 Demo workspace layout and compose

- `demo/workspace/` becomes `demo/workspace/acme/` and `demo/workspace/globex/`, each with a small,
  clearly different file (e.g. `acme/src/hello.txt` "hello from acme", `globex/src/hello.txt`
  "hello from globex"). Compose mounts `./demo/workspace:/workspace:ro` as now.
- `application-docker.yml`: `fs` command becomes `[mcp-server-filesystem, "/workspace/{tenant}"]`,
  `isolation: per-user`; `crm` gets `isolation: per-session`.
- The M2 demo, the e2e tests and docs that read `/workspace/src/hello.txt` move to the per-tenant
  path.

### 5.7 Two-tenant demo (`demo/m2-5-demo.sh`)

Runs against `docker compose up`, re-runnable like the M2 demo:

1. Registers `coding-agent` in acme (owner Alice) and globex (owner Carol), reinstating on 409.
2. Alice: `tools/call fs.read_text_file /workspace/acme/src/hello.txt` ⇒ "hello from acme".
3. Carol: `tools/call fs.read_text_file /workspace/globex/src/hello.txt` ⇒ "hello from globex".
4. Carol: `tools/call fs.read_text_file /workspace/acme/src/hello.txt` ⇒ an error result from her
   own filesystem server ("outside allowed directories"): her process was started with
   `/workspace/globex` only. The script prints that this refusal comes from the downstream's
   confinement, not yet from gateway policy (M3).
5. Bob (acme) makes a call; `docker compose exec gateway ps` (or an equivalent the builder picks)
   shows three filesystem processes: two for `/workspace/acme` (Alice, Bob) and one for
   `/workspace/globex` (Carol).
6. Prints the idle timeout and that the processes will stop on their own.

### 5.8 ADR-0007 and doc updates

- ADR-0007 "Downstream isolation": the per-user / per-session model, the key choice, caps and
  refusal, idle stop, the `{tenant}` placeholder rules, why not B or C, and the residual risks
  (§8).
- ADR-0003: "Known limitations" entry on shared sessions marked resolved by ADR-0007 (for
  `per-user`/`per-session` servers), noting `shared` still exists by explicit config.
- Parent design §5.2a: "one process per tenant" amended to "one process per user (M2.5, ADR-0007)".
- Threat model, README and CHANGELOG updated.

## 6. Testing (expectations for the plan)

- Unit/integration tests with the existing fake stdio server and the mock CRM, no Docker:
  - two users ⇒ two processes; same user, two agents ⇒ one process; two tenants ⇒ each process got
    its own substituted command;
  - concurrent first calls by one user start one process;
  - global and per-tenant caps refuse with `Downstream at capacity` and start nothing;
  - idle instance is stopped and a later call starts a fresh one; an in-flight call is not cut off;
  - crash of one user's instance does not affect another's calls;
  - `list_changed` from Alice's instance reaches only Alice's sessions;
  - two agent sessions ⇒ two CRM sessions (distinct `Mcp-Session-Id`s seen by the mock CRM);
    `DELETE /mcp` and idle expiry each send `DELETE` for that session's CRM session only;
  - config validation: placeholder rules, isolation/transport combinations, caps.
- Docker e2e (Keycloak): Alice and Carol read their own tenant's file; Carol cannot read acme's.
- Every new test seen failing first.

## 7. Left to the builder

- Class names and how responsibilities split between `DownstreamRegistry`, the new pool/session
  components and `ToolCatalog`.
- Sweep interval; how the idle clock is kept; how single-flight start is implemented.
- Whether restarting after an idle stop sends `list_changed`.
- The exact `ps`-style evidence in the demo.
- Log wording (no user ids at WARN; tenant, agent and server are fine).

## 8. Residual risks (go into ADR-0007 and the threat model)

- **Confinement is the filesystem server's own check, not the OS.** Every per-user process runs as
  the same OS user in the gateway container, and `/workspace` holds every tenant's directory. Carol's
  process is told to allow only `/workspace/globex`, and the official server enforces that, but a
  bug or symlink trick in that server would let it read acme's files. Real OS-level separation
  (per-tenant Unix users or mount namespaces, or a container/pod per tenant) is deferred; M7's
  Kubernetes work is the natural place.
- **Two agents of one user share a process** (key choice, §5.2).
- **The mock CRM's data is global.** Per-session MCP sessions remove shared *session* state, but the
  CRM itself does not know the tenant until M4's minted tokens.
- **Capacity is a denial-of-service lever within a tenant:** one tenant's users can fill that
  tenant's cap (by design, the per-tenant cap stops them filling the global one).
