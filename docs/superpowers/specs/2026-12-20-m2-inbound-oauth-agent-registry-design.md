# M2 — Inbound OAuth and Agent Registry — Design

Status: draft for owner approval · Date: 2026-12-20 · Parent design:
[`2026-12-20-agent-gateway-design.md`](2026-12-20-agent-gateway-design.md) (§5.2, §5.3.1, §5.5)

## 1. Intent and why

After M1, anyone who can reach port 8080 can call every tool. M2 makes the gateway answer the first
half of its core question on every request: **which agent is calling, and for which user?** An agent
must present a Keycloak access token issued for the gateway. The gateway validates it, resolves
tenant, user and agent, and refuses agents that are not registered and active, before anything
reaches a downstream. M2 makes no policy decisions: every authenticated, registered agent still sees
every tool. Cedar arrives in M3.

For the portfolio, M2 is the identity story a reviewer looks for first: standards-conformant
resource-server behaviour (MCP authorization spec 2025-11-25, RFC 9728, RFC 8707 audience binding),
a clear user-vs-agent model, fail-closed handling, and sessions that cannot be borrowed across
principals.

## 2. Scope: M2 / M2.5 split (owner decision)

| | M2 (this design) | M2.5 (next design) |
|---|---|---|
| Inbound JWT validation, tenants from issuers | ✔ | |
| Protected Resource Metadata + `WWW-Authenticate` | ✔ | |
| Agent registry (Postgres) + admin API | ✔ | |
| Agent sessions bound to their principal; per-principal cap | ✔ | |
| Keycloak + Postgres in compose; demo realms | ✔ | |
| Per-tenant stdio processes, per-principal downstream sessions (ADR-0003 limitation, R25) | | ✔ |

Until M2.5, downstream sessions and stdio processes are still shared by all tenants. ADR-0003's
known limitation stays, re-worded "until M2.5". The two-tenant demo of isolation waits for M2.5.

## 3. Goals, non-goals, anti-goals

**Goals**
1. Every `POST`/`GET`/`DELETE /mcp` requires a valid bearer token; failures follow the MCP
   authorization spec (401 + `WWW-Authenticate` with `resource_metadata`).
2. Tenant = Keycloak realm, resolved from a configured issuer allow-list. User = `sub`. Agent = `azp`.
3. Agent registry with status (`ACTIVE`, `REVOKED`); unregistered or revoked ⇒ 403, nothing forwarded.
4. Tenant-scoped admin API to register, list, revoke and reinstate agents.
5. Agent sessions bound to (tenant, user, agent); a session used by anyone else is "not found".
6. Session exhaustion bounded per principal, closing the M1 DoS.
7. `docker compose up --build` from a clean clone still works, now with Keycloak and Postgres, and a
   scripted agent can obtain Alice's token headlessly.

**Acceptance criteria (tests)**
- No token, malformed token, bad signature, unknown issuer, wrong audience, expired token, ID token
  instead of access token, `alg` outside the allow-list ⇒ 401 with `WWW-Authenticate` naming
  `resource_metadata`. None of these reach the controller or a downstream.
- Valid token, `azp` not registered in that tenant ⇒ 403. Registered but `REVOKED` ⇒ 403 on the very
  next request after the admin call returns (no cache in M2).
- Same `azp` registered in tenant A but token from tenant B ⇒ 403 (registry key includes tenant).
- Session created by (A, alice, agent1) used with a token for bob, for agent2, or from tenant B ⇒ 404,
  indistinguishable from an unknown session id.
- The inbound `Authorization` header and token never reach any downstream (test inspects what the
  stdio fake and the HTTP mock receive) and never appear in logs.
- Registry (Postgres) unreachable ⇒ request refused (503), not forwarded.
- Admin API: only tokens with the `gateway-admin` realm role; an admin of tenant A cannot see or change
  tenant B's agents.
- One end-to-end test against a real Keycloak (Testcontainers) using the committed realm export.

**Non-goals:** policy (M3); minting downstream tokens (M4); audit trail (M5); closing open sessions
and aborting in-flight calls on revoke (M5 kill switch); per-tenant downstream isolation (M2.5);
dynamic client registration; building or customizing Keycloak.

**Anti-goals**
- Any path that serves `/mcp` without a validated token (fail-open), including error and
  async-dispatch paths.
- Token passthrough: forwarding the agent's token to a downstream (forbidden by the MCP spec).
- Weakening validation to make the headless demo work (e.g. skipping `aud`, accepting any issuer).
- A registry cache that makes revocation lag silently.

## 4. Constraints

- Java 21, Spring Boot 4.2.1 (BOM gives Spring Security 7.2.1, Flyway 12.11.0, PostgreSQL JDBC
  42.7.15, Testcontainers 2.0.5 — read from the published BOM, 2026-12-20).
- Keycloak 26.8.3 (latest on Maven Central, 2026-12-20). Image registry: Keycloak publishes to
  quay.io; whether a Docker Hub copy exists is **unverified** — the builder confirms the image source
  (it matters for CI and for sandboxes that cannot reach quay.io).
- MCP authorization spec 2025-11-25 (read from the spec repository): servers MUST implement RFC 9728
  Protected Resource Metadata with at least one `authorization_servers` entry; MUST advertise it via
  `WWW-Authenticate: Bearer resource_metadata=…` on 401 or a well-known URI; MUST validate tokens per
  OAuth 2.1 §5.2 and audience per RFC 8707; invalid/expired tokens MUST get 401; 403 for insufficient
  permissions; MUST NOT accept or transit other tokens.
- Session binding: the MCP security best-practices page says servers must not use sessions for
  authentication and should bind session ids to user-specific information. **Recalled, not re-read
  this session** (the page could not be fetched); the design does not depend on its exact wording.
- Everything local in docker-compose; public repo — realm exports contain demo-only secrets, clearly
  labelled, never reused.

## 5. Approaches considered

### 5.1 Token validation
| | Approach | Trade-off |
|---|---|---|
| **A** | **Spring Security OAuth2 resource server** (Nimbus underneath), multi-issuer resolver with an explicit allow-list, custom validators for `aud`/`typ`/`azp` | Battle-tested JOSE and JWKS caching; filter chain guarantees nothing reaches the controller unauthenticated; must customise the entry point for `resource_metadata` |
| B | Hand-written servlet filter on Nimbus JOSE directly | Full control and visible code; owning JWKS rotation/caching and every error path is security-critical code with no upside |
| C | Sidecar (oauth2-proxy / Envoy JWT filter) in front | Realistic in production; hides the identity logic the portfolio is meant to show, and a second network hop to explain |

**Picked A** (owner approved my design). B is the ADR's main alternative.

### 5.2 Registry storage
| | Approach | Trade-off |
|---|---|---|
| **A** | **Postgres table + Flyway**, read on every request | Parent spec already puts registry and audit in Postgres; revocation is immediate; adds Postgres to compose now rather than in M5 |
| B | YAML config, reloaded | No new infrastructure; no admin API worth the name; kill switch (M5) would need a rewrite |
| C | Keycloak as the registry (client attributes / enabled flag) | No second store; couples gateway decisions to IdP admin state and to token lifetime (a disabled client's live tokens still validate) |

**Picked A.**

### 5.3 How the scripted agent gets Alice's token headlessly
| | Approach | Trade-off |
|---|---|---|
| **A** | **Resource Owner Password grant ("direct access grants") enabled only on the demo agent clients in the demo realms** | One HTTP call, deterministic tests; the grant is deprecated in OAuth 2.1 — acceptable only because it is confined to demo clients and the gateway's validation is unchanged |
| B | Authorization code + PKCE driven by a headless browser | The production-shaped flow; brittle and slow for CI |
| C | Device authorization grant | Needs a human (or browser automation) to approve; same problem as B |

**Picked A**, with the trade-off stated in the identity ADR: production agents use authorization
code + PKCE (and RFC 8707 `resource`), and the gateway cannot tell which grant produced a token —
it validates the same claims either way.

### 5.4 One endpoint for all tenants vs one per tenant
| | Approach | Trade-off |
|---|---|---|
| **A** | **One `/mcp`; tenant from the token's issuer; metadata lists every tenant's issuer** | M1 URLs and tests unchanged; RFC 9728 allows several authorization servers but leaves the client to choose one |
| B | `/t/{tenant}/mcp` with per-tenant metadata | Unambiguous discovery per tenant; changes every URL; tenant in the path must still match the issuer, a second source of truth |

**Picked A** (my call; ADR records B). The demo agents are preconfigured with their realm, so the
choice ambiguity does not arise in the demo.

## 6. Design

### 6.1 Identity model
- **Tenant** = Keycloak realm. Configuration lists tenants:
  `gateway.tenants: [{id: acme, issuer: <public issuer URL>, jwks-uri: <backchannel URL>}]`.
  `iss` must equal a configured issuer exactly; otherwise 401. The JWKS is fetched from the configured
  `jwks-uri`, not discovered from the token (no SSRF via `iss`; works when the public issuer URL and
  the in-compose hostname differ).
- **User** = `sub` (plus `preferred_username` for display only, never for decisions).
- **Agent** = `azp` (the Keycloak client the token was issued to). Missing `azp` ⇒ 401.
- **Caller identity** record `(tenantId, userSub, agentClientId)` is what downstream code sees; the raw
  token is not kept after validation.

### 6.2 Token validation (every `/mcp` request)
1. `Authorization: Bearer` header only (no query or body tokens). Missing ⇒ 401, no `error` param.
2. Issuer allow-list → that tenant's decoder (signature against its JWKS; algorithm allow-list
   `RS256` — Keycloak's default; the builder confirms the realm export matches).
3. Claims: `exp` and `iat` required; clock skew 30 s; `aud` must contain the gateway's resource
   identifier (`gateway.resource-id`, e.g. `http://localhost:8080/mcp`); `typ` must be `Bearer`
   (Keycloak marks access tokens so; this rejects ID and refresh tokens — **to be confirmed against a
   real token in the integration test**); `azp` present.
4. Any failure ⇒ 401 `WWW-Authenticate: Bearer error="invalid_token", resource_metadata="<url>"`.
   The reason is logged at INFO (sanitised; never the token).
5. JWKS unreachable: Spring's cached keys keep working until they expire; then 401 (fail-closed, as
   parent §5.5). An unknown `kid` triggers one refetch (Nimbus behaviour; rate-limited by it).

Keycloak does not put a resource in `aud` by default: the demo realms add an **audience mapper** on
the agent clients that adds `gateway.resource-id`. Whether Keycloak honours the RFC 8707 `resource`
request parameter is **unverified** and not relied upon.

### 6.3 Protected Resource Metadata
`GET /.well-known/oauth-protected-resource/mcp` (path-suffixed form, matching `resource_metadata` in
the 401) returns `resource` = `gateway.resource-id`, `authorization_servers` = every tenant's issuer,
`bearer_methods_supported: ["header"]`. Unauthenticated, cacheable. If Spring Security 7.2 ships an
RFC 9728 filter that produces this, use it; otherwise a small controller (builder's call). No
`scope` parameter in M2 (nothing is scope-gated until M3); the ADR says so.

### 6.4 Agent registry
Table `agent` (Flyway V1): `tenant_id`, `client_id` (PK together), `display_name`, `owner_sub`,
`status` (`ACTIVE`/`REVOKED`), `created_at`, `updated_at`, `updated_by` (admin `sub`). No delete:
history matters for audit (M5).

On every `/mcp` request, after token validation: look up `(tenant, azp)`. Absent or `REVOKED` ⇒ 403
with a JSON-RPC error body (`-32005`, "agent not authorized"; new code in `GatewayErrors`) and no
`WWW-Authenticate error` (it is not a token or scope problem). Lookup failure ⇒ 503, JSON-RPC
`-32001`. No cache in M2: one indexed read per request; the M7 benchmark reports its cost, and M5
decides whether a cache with synchronous invalidation is needed for the kill-switch target.

### 6.5 Admin API (`/admin/**`)
Same token validation, but `aud` must contain the gateway resource and the token must carry realm role
`gateway-admin` (else 403). Every operation is confined to the caller's tenant.
- `POST /admin/agents` `{clientId, displayName, ownerSub}` → 201; 409 if it exists.
- `GET /admin/agents`, `GET /admin/agents/{clientId}`.
- `POST /admin/agents/{clientId}/revoke`, `POST /admin/agents/{clientId}/reinstate` → 200 with the new
  state; idempotent.
Plain JSON (not JSON-RPC). The registry does not check that `clientId` exists in Keycloak (the token
check makes an unknown client unusable anyway). *(My call:)* admin tokens come from a dedicated
`gateway-admin-cli` client per realm (with the audience mapper); `/admin/**` does not consult the
agent registry — an admin is a user, not an agent — and `/mcp` ignores the admin role.

### 6.6 Sessions bound to principals
- `McpSession` gains its owner `CallerIdentity`, set at `initialize`.
- Every request carrying `Mcp-Session-Id` (POST, GET, DELETE): if the session's owner ≠ the caller ⇒
  404, the same response as an unknown id (no oracle).
- Caps: per (tenant, agent, user) at most `gateway.sessions.per-principal-max` (default 10) live
  sessions; over it, `initialize` ⇒ HTTP 429 with JSON-RPC error `-32004` ("too many sessions"). The
  global cap (10 000) stays. Only an authenticated, registered agent can create sessions, so
  exhaustion now needs a valid identity and is bounded per identity.
- Revocation in M2 takes effect on the agent's next request. Already-open `GET` streams stay open
  until they end (they carry only `list_changed`); closing them, and aborting in-flight calls, is the
  M5 kill switch. Stated as a known limitation.
- Token expiry is checked per request; a session outlives the token that created it (normal MCP
  behaviour) but every request on it needs a currently valid token for the same principal.

### 6.7 Request pipeline after M2
`Spring Security filter (token → CallerIdentity) → registry check → session ownership check → M1
pipeline unchanged (verdict table, catalog, downstream)`. Errors before the M1 pipeline are HTTP-level
(401/403/404/429/503), each with a JSON body. `/actuator/health` and the metadata document are the
only unauthenticated paths; everything else, including unmapped paths and the error dispatch, is
deny-by-default in the security configuration.

### 6.8 Compose and demo realms
- Add `postgres` (pinned major) for the gateway registry, and `keycloak` 26.8.3 in dev mode
  importing committed realm exports `acme` and `globex` at startup (Keycloak keeps its own data in
  its dev file store, not in the gateway's Postgres).
- Realm `acme`: users alice, bob, admin (role `gateway-admin`); agent clients `coding-agent`,
  `support-agent` (confidential, direct access grants on, service accounts off, audience mapper).
  Realm `globex`: one user, one agent client, one admin — enough to prove cross-tenant refusal.
- Keycloak's public hostname is fixed in compose so `iss` is identical for host-side agents and the
  gateway; the gateway fetches JWKS over the compose network (`jwks-uri`).
- Demo secrets are obvious placeholders in the realm export and `.env.example`; README says they
  are demo-only.
- `demo/` gains a script: get Alice's token for `coding-agent`, register the agent via the admin API,
  `initialize`, `tools/list`, call `fs.read_text_file`; then revoke and show the 403.

### 6.9 Testing
- Unit/slice tests sign JWTs locally (Nimbus test keys, a stub JWKS endpoint) to cover every 401/403
  case cheaply.
- Registry and admin API against Testcontainers Postgres.
- One end-to-end test with Testcontainers Keycloak importing the committed realm exports, so the
  realm config itself is tested (audience mapper, `typ`, `azp`, role claim location). Library for
  the Keycloak container (e.g. `testcontainers-keycloak` 4.4.1) and its Testcontainers-2 compatibility
  are the builder's to confirm.
- The M1 suite keeps passing with a test security configuration that injects a fixed identity and a
  stub registry (no datasource), so M1 tests neither mint tokens nor need Postgres.
- *(My call:)* in the Keycloak test the container's random port changes `iss`; the test sets the
  tenant `issuer`/`jwks-uri` from the running container (dynamic properties) rather than relaxing
  issuer matching.
- *(My call:)* error codes: registry unavailable reuses `-32001` (HTTP 503, as M1's global session
  cap does); `-32004` too many sessions and `-32005` agent not authorized are new in `GatewayErrors`.

### 6.10 Docs
- ADR-0005 Inbound identity (multi-issuer, audience, `typ`, `azp` as agent, headless-demo trade-off,
  single endpoint vs per-tenant).
- ADR-0006 Agent registry and session binding (Postgres, no cache, 404 on foreign session, caps).
- ADR-0003 limitation re-worded "until M2.5". CHANGELOG M2 section with known limitations (open
  streams survive revoke; shared downstream sessions until M2.5; ROPC on demo clients).

## 7. Left to the builder
Package layout (e.g. `dev.agentgateway.identity`, `dev.agentgateway.registry`, `dev.agentgateway.admin`);
JDBC flavour (`JdbcClient` is enough; no JPA needed); exact realm-export JSON; Postgres major version;
test-key mechanics; whether to use a built-in RFC 9728 support class; the order tasks are cut in; the
demo script's language (shell + curl preferred, Java if it gets complex).
