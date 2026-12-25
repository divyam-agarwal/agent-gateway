# ADR-0006: Agent registry and session binding

- Status: Accepted
- Date: 2026-12-20

## Context

ADR-0005 makes every `/mcp` request carry a validated token and turns it into a
`CallerIdentity(tenantId, userSub, agentClientId)`. A valid token is not yet permission to act:

- Keycloak will issue tokens to any client configured in a realm. The gateway needs its own record
  of which agents a tenant has approved, and a way to switch one off **now**, without waiting for
  its tokens to expire and without touching Keycloak.
- In M1 the `Mcp-Session-Id` was the only thing tying requests to a session, so whoever held the id
  *was* the session. With several tenants and users that would make the id a bearer credential: a
  leaked id (logs, a proxy, a shared debugging paste) would let any authenticated caller use, stream
  from or end someone else's session.
- In M1 the only bound on sessions was the global cap (10 000). Now that every caller has an
  identity, one identity should not be able to take all of it.

## Decision

### Agent registry

1. **Postgres table `agent`, keyed by (tenant, client id).** The same client id in two tenants is two
   agents; revoking one leaves the other alone. Rows are never deleted: revoke and reinstate are
   status changes (`ACTIVE` / `REVOKED`) recording who changed them and when.
2. **Checked on every `/mcp` request (in fact every API path but `/admin/**`), with no cache.** `AgentAuthorizationFilter` runs right after
   token validation, on every dispatch (async re-dispatch included), before the controller. A
   revocation therefore applies to the agent's very next request. The lookup is one primary-key read.
3. **Status semantics.**
   - No or invalid token ⇒ **401** with the RFC 9728 challenge: *who are you?* A new token may help.
   - Valid token, but the agent is not registered in that tenant or is `REVOKED` ⇒ **403**, JSON-RPC
     `-32005` "Agent not authorized", no `WWW-Authenticate`: *we know who you are, and you may not.*
     A new token will not help, and the agent should not loop on re-authentication.
   - Registry unreachable ⇒ **503**, `-32001`: fail closed. An outage is never read as "allowed".
4. **Tenant-scoped admin API** (`/admin/agents`, realm role `gateway-admin`): an admin manages only
   their own tenant's agents; the tenant comes from their token, never from the request.
   **The role alone is not enough: the token must also be issued to an admin client** (`azp` in
   `gateway.admin-clients`, default `gateway-admin-cli`; otherwise 403, as for a non-admin). Keycloak
   copies a user's realm roles into tokens for *every* client by default (`fullScopeAllowed`), so a
   token an admin hands to an agent would carry `gateway-admin`: an agent working for an admin could
   register agents, revoke others and reinstate itself after being revoked, which would make
   revocation meaningless. Tying admin power to the client the token was issued for makes it the
   admin's power, not their agents'. The demo realms also set `fullScopeAllowed: false` on the agent
   clients, so their tokens no longer carry realm roles at all (defence in depth; the gateway does not
   rely on it). `/admin/**` is the only API path the agent check skips; it has this rule instead.

### Session binding

5. **A session belongs to the principal that initialized it**: the full (tenant, user, agent)
   triple. Every request carrying `Mcp-Session-Id` (POST, the SSE `GET`, `DELETE`, and a repeated
   `initialize`) looks the session up *for the authenticated caller* (`SessionManager.findOwned`).
   The id identifies a session; it does not authorize anyone to use it. A new token for the same
   principal (refresh, re-login) keeps working on the session; a session outlives the token that
   created it, but every request on it needs a currently valid token for its owner.
6. **A foreign session is a 404, byte-for-byte the same as an unknown id.** Not 403: a distinct
   answer would tell a caller holding a guessed or leaked id that the session exists. Unknown, ended
   and foreign ids take one code path to one response. A foreign lookup changes nothing on the
   session: it is not marked used (so it cannot keep someone else's session alive) and not ended.
7. **At most 10 live sessions per principal** (`gateway.sessions.per-principal-max`, default 10);
   one more `initialize` ⇒ **429**, JSON-RPC `-32004` "Too many sessions" under the request's id.
   The global cap of 10 000 stays (503, `-32001`, as in M1). Both counts are reserved before a
   session is stored, so concurrent `initialize` calls cannot overshoot, and both are released in the
   single path every end goes through (`DELETE`, idle expiry found by a lookup, periodic or on-cap
   sweep), so a principal at its cap can initialize again as soon as one session ends.

### Why 10

An MCP client normally holds one session per server connection; a user running a few agent windows
or reconnecting after a crash (before the old session idles out after 30 minutes) needs a handful,
not hundreds. Ten leaves room for that, while capping what one stolen token can pin in gateway
memory at 10 sessions (and 10 open event streams) instead of all 10 000. It is configuration, so a
deployment with heavier legitimate use can raise it without a code change.

## Alternatives considered

- **Cache registry lookups (e.g. 30–60 s).** Fewer database reads, but a revoked agent keeps working
  for the cache lifetime, which is exactly the window the registry exists to close. One indexed read
  per request is cheap at M2's scale. M5 revisits this against its kill-switch latency target
  (cache with push invalidation, or a revocation broadcast), not before.
- **Registry in Keycloak (client attributes, or disabling the client).** No second store, but it
  needs Keycloak admin rights in the gateway, gives no gateway-side audit of who revoked what, and
  disabling a client does not invalidate tokens it already holds.
- **403 for a foreign session.** Clearer to a confused client, but an existence oracle for session
  ids. The legitimate owner never sees it, so clarity buys nothing.
- **Bind the session to the user only, or to (tenant, agent) only.** User-only would let a second
  agent the user runs (possibly a less trusted one) drive the first agent's session; agent-only
  would let one user's session be used under another user's token. The principal the gateway
  authorizes is the triple, so the session is bound to the triple.
- **Global cap only.** Any one authenticated identity could still fill all 10 000 slots and lock
  every tenant out.

## Security consequences

- The session id is no longer a credential: a leaked id is useless without a valid token for the
  same tenant, user and agent.
- Session exhaustion now needs a registered agent and a user, and is bounded per identity; the
  global cap remains the backstop across identities.
- New dependency: Postgres. If it is down, `/mcp` refuses everything (503) rather than serving
  unauthorized agents.
- Admin compromise is tenant-scoped: a `gateway-admin` of one realm cannot see or change another
  tenant's agents.

### Known limitations

- **Open `GET` streams survive a revoke** until they end: the registry check runs per request, and a
  stream already open is one long request. They carry only `notifications/tools/list_changed`, so
  nothing is executed on them; the next POST from the revoked agent is refused. Closing open streams
  and aborting in-flight calls on revoke is the M5 kill switch.
- **Downstream sessions are still shared** by all agents of all tenants until M2.5 (ADR-0003, Known
  limitations): binding the *gateway* session to its principal does not yet give each principal its
  own downstream session or stdio process.

## Status

Accepted for M2. Follow-ups: per-principal downstream sessions and per-tenant stdio processes (M2.5);
kill switch closing streams and aborting in-flight calls, and the registry-caching question (M5).
