# Changelog

## Unreleased

### M2 – Inbound OAuth and agent registry
- Every `/mcp` and `/admin/**` request needs a Keycloak access token in `Authorization: Bearer`
  (Spring Security OAuth2 resource server). Tenant = Keycloak realm, chosen by `iss` from an explicit
  allow-list (`gateway.tenants[]`); keys come only from that tenant's configured `jwks-uri`, fetched
  lazily, so a realm whose JWKS is down at startup does not stop the gateway. RS256 only; `exp`/`iat`
  required with 30 s skew; `aud` must contain `gateway.resource-id` (string or array); `typ` must be
  `Bearer` (ID and refresh tokens refused); `azp` (the agent) and `sub` (the user) required (ADR-0005).
- 401s carry `WWW-Authenticate: Bearer resource_metadata=…` (plus `error="invalid_token"` when a token
  was presented); RFC 9728 metadata at `/.well-known/oauth-protected-resource/mcp` lists every
  tenant's issuer. Deny-by-default for every other path and dispatcher type, including the SSE `GET`
  stream and the error page. The inbound token is never logged, kept or forwarded downstream.
- Agent registry in Postgres (Flyway), keyed by (tenant, client id), checked on every `/mcp` request
  (and on every other API path except `/admin/**`) with no cache: unregistered or revoked agent ⇒
  403 `-32005` before anything is forwarded; registry unreachable ⇒ 503 `-32001` (fail-closed; 3 s
  connection timeout in the compose profile) (ADR-0006).
- Tenant-scoped admin API `/admin/agents` (register, list, get, revoke, reinstate; realm role
  `gateway-admin` in a token issued to an admin client, `gateway.admin-clients`, default
  `gateway-admin-cli`, so an agent acting for an admin cannot administer agents or reinstate itself;
  tenant always from the admin's token). Client ids must start with a letter or digit.
- MCP sessions bound to the (tenant, user, agent) that created them: anyone else gets the same 404 as
  for an unknown session id. At most 10 live sessions per principal (429 `-32004`) under the global
  cap of 10 000.
- `docker compose up --build` now also starts Keycloak 26.8.3 (dev mode, demo realms `acme` and
  `globex` imported from `deploy/keycloak/`, `KC_HOSTNAME=http://localhost:8180`) and Postgres 18;
  `demo/m2-demo.sh` registers an agent (or reinstates it on a re-run), calls a tool as Alice, revokes
  the agent and shows the 403. The demo agent clients have `fullScopeAllowed: false`, so their tokens
  carry no realm roles.
- End-to-end test against a real Keycloak importing the committed realm exports (Testcontainers), so
  the realm configuration (audience mapper, `typ`, `azp`, realm roles) is tested, not assumed.

#### Known limitations
- Revocation applies to the agent's next request; already-open `GET` event streams stay open and
  in-flight calls are not aborted (the M5 kill switch closes them).
- Downstream sessions and stdio processes are still shared by all tenants and principals (ADR-0003);
  per-tenant isolation is M2.5.
- The demo agent clients have the Resource Owner Password grant enabled so the demo and tests can get
  a user's token headlessly. Demo only; production agents use authorization code + PKCE.
- No registry cache: one indexed read per `/mcp` request (cost to be measured in M7; M5 decides on a
  cache with synchronous invalidation).
- All demo passwords and client secrets are public `demo-only-…` placeholders.

### M1 – Transparent MCP proxy
- Strict JSON-RPC 2.0 codec: batches, non-objects, a missing `"jsonrpc":"2.0"` or a non-string
  `method` are rejected with `-32600` and never forwarded; unparseable input gets `-32700`.
- Explicit verdict table for every agent→gateway method; anything not listed is denied with
  `-32601` (default-deny, ADR-0003).
- Downstream transports behind one interface: stdio (child process, scrubbed environment, request-id
  remapping so agents' ids never collide, crash isolation with fast `-32001` failure of pending calls
  and restart with backoff) and Streamable HTTP (session tracking, SSE). Both cap downstream messages
  at 1 MiB (`-32003`) without buffering past the cap and time out calls (default 30 s, `-32002`).
- Mock CRM MCP server (Streamable HTTP, MCP Java SDK) with `get_deal`, `update_deal` and `refund`.
- Downstream registry and namespaced tool catalog (`<serverId>.<tool>`, split on the first dot,
  ADR-0004); unavailable servers are retried in the background and their tools re-listed on recovery.
- `/mcp` Streamable HTTP endpoint (MCP 2025-11-25) with gateway-issued sessions (`Mcp-Session-Id`),
  `MCP-Protocol-Version` checks, namespaced `tools/list` and `tools/call`, and a per-session GET
  event stream.
- Downstream→agent traffic: progress relayed on the originating call's stream under the agent's own
  token, `tools/list_changed` relayed to agents, logging dropped, server-initiated requests
  (sampling, elicitation, roots) refused (ADR-0003).
- `docker compose up --build` works from a clean clone: the images build their own jars (no host build step). `docker-compose.yml` with the gateway (JRE 21 + Node 22 + `@modelcontextprotocol/server-filesystem@2.5.0`,
  non-root) and the mock CRM; `demo/workspace` mounted read-only; port published on localhost only.
- End-to-end test with the official MCP Java SDK client against the real filesystem server and the
  mock CRM behind the gateway.

#### Known limitations
- ~~No authentication: anyone who can reach the port can call every tool.~~ Resolved in M2 (bearer
  tokens from configured Keycloak realms, registered agents only).
- ~~Unauthenticated session exhaustion is possible: anyone can `initialize` up to the live-session cap
  (10 000 sessions, idle sessions expire after 30 minutes) and so deny service to others.~~ Resolved
  in M2: only an authenticated, registered agent can create sessions, at most 10 per principal.
- `notifications/cancelled` from agents is accepted but not forwarded to downstreams (M5).
- `resources/*` and `prompts/*` are denied by design; only tools are proxied.
- `tools/list_changed` is relayed from stdio downstreams only (plus notifications interleaved on a
  POST SSE response): the gateway does not open the `GET` listening stream that Streamable HTTP
  servers use for request-independent notifications (ADR-0003).
- One downstream session per server is shared by all agents, deviating from spec §5.3.4 (per-agent
  mapping, torn down on `DELETE`). It becomes a cross-principal channel once M2 adds tenants and
  users; until M2.5 (per-tenant stdio processes and per-principal downstream sessions) it remains so
  (ADR-0003).

### M0 – Scaffold
- Gradle 9.9.4 wrapper, Kotlin DSL multi-module build (`gateway`, `mock-crm`), Java 21 toolchain.
- Spring Boot 4.2.1 gateway application with virtual threads and a health endpoint.
- GitHub Actions CI running `./gradlew build`.
- ADR-0001 (thin MCP wire layer) and ADR-0002 (gateway-minted delegated tokens).
