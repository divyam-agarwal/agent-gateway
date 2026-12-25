# M2 — Deferred review items

M2 (inbound OAuth and agent registry) was merged into `main` at `220c883` without a pull request.
This file keeps the review notes that would otherwise have gone in the PR description: minor
findings the per-task and final reviews deferred, and the judgement calls made while building.
None of them blocks M2. A milestone that touches the code involved should pick them up or say why not.

## Open minor findings

### Token validation (Task 1)
- Rejection tests for alg/key mismatch assert the exception type only, not the reason (`TokenValidationTest`).
- The JWKS-down test reserves and then releases a port (small race).
- Tenant `issuer` is validated as non-blank only, not as an absolute URI.
- `TenantJwtDecoders`: one over-long comment line and import order.
- JWKS outage plus unknown-`kid` traffic can use up the 30 s refetch window and delay recovery by up
  to 30 s (fails closed meanwhile).

### Security chain and metadata (Task 2)
- Metadata URL is the resource-id origin plus a fixed `/.well-known/oauth-protected-resource/mcp`;
  nothing checks at startup that the resource-id path is `/mcp`.
- A non-hierarchical resource-id (`urn:`) passes validation and yields a bad metadata URL.
- One INFO log line per unauthenticated request, unthrottled (log flooding; M5).
- `SecurityChainTest.expectedMetadataUrl` hardcodes the host; derive it from `TestIdentity.RESOURCE_ID`.
- A public-chain request that ends in `sendError` re-dispatches `/error` into the api chain, so the
  caller sees 401 instead of, say, 406.
- No explicit test that an authenticated streamed `POST` / SSE `GET` async re-dispatch completes
  without a 401 (carried to Task 3; confirm coverage).

### Agent registry (Task 3)
- `AgentAuthorizationTest` SSE test uses `Thread.sleep(200)`; poll `AgentEventStreams` instead.
- `@TestBean AgentRegistry` boilerplate repeated in seven test classes.
- No statement timeout on registry queries (final review #6).
- Docker-dependent tests are not marked to skip cleanly without Docker (final review #7).

### Admin API (Task 4)
- No admin-path test for the 503 `registry_unavailable` handler.
- NUL or control characters in `displayName` / `ownerSub` give 503, not 400.
- An admin `sub` longer than 255 characters gives 503 on writes (`updated_by varchar(255)`).
- Non-admin 403 has an empty body (it does carry `WWW-Authenticate: … insufficient_scope`).
- No failing-first run recorded for `AdminAgentsControllerTest` (disclosed TDD gap).
- Fully qualified class names inline in tests and in `AdminAgentsController`; a weak
  `Instant.parse … isNotNull` assertion.
- One class-Javadoc line in `AdminAgentsController` over the usual width.

### Session binding (Task 5)
- `foreignGetDoesNotStealTheStream`: post-404 assertions are weak (they would pass even if the
  stream were replaced).
- Per-principal-cap refusal sweeps all sessions, O(n) per request (M5).
- The 429 WARN logs `userSub`; tenant and agent would do.
- `SessionManager.find(String)` has no production caller.
- 429 has no `Retry-After` (M5).

### Compose, realms, end-to-end (Task 6 and fix wave)
- The ID-token e2e case is rejected on `aud` before `typ` (the `typ` check alone is covered by
  `TokenValidationTest`).
- Demo realms have brute-force protection on: repeated wrong passwords lock demo users.
- `KeycloakContainer` waits only on `/realms/globex` (assumes acme imports first).
- `KeycloakEndToEndTest` stops Keycloak in `@AfterAll` before the Spring context closes.
- JVM CDS warning in test output (pre-existing).
- `JdbcAgentRegistryTest` still registers globex agents with ownerSub `"carol"` (a username, not a sub).
- `KeycloakEndToEndTest.adminUserViaAgentClientIs403OnAdmin` Javadoc says two layers refuse; the
  real token carries no role, so only the role check is exercised there (the `azp` check is
  unit-tested).
- `demo/m2-demo.sh`: the `mcp`/`jq` steps still stop silently under `set -e` if a later step fails.

## Resolved before merge
- Neutral reason strings and no `error_description` leakage (Task 1 → Task 2 entry point).
- `isCommitted()` guards on both refusal paths (Task 2 → Task 3).
- Admin operations scoped to the caller's tenant (Task 1 → Task 4).
- Stale status from concurrent `setStatus` (Task 3 → Task 4, re-read in a separate statement).
- 30 s hang during registry outage (Task 3 → Task 6, Hikari timeout 3 s in compose).
- Registry bean needing `spring.datasource.url` (Task 3 → Task 6).
- Unused Testcontainers dependencies, client ids `.`/`..`, ownerSub as username in demo and e2e,
  "starts empty on every up" wording and a non-re-runnable demo (final-review fix wave).

## Judgement calls made during M2 (R1–R16)
Each with what it costs if it was the wrong call.

| | Call | Cost if wrong |
|---|---|---|
| R1 | `TestIdentity.register` also sets `gateway.resource-id` | none |
| R2 | Registry-down test uses a DataSource on a closed port, not a stopped container | does not exercise a mid-session database loss |
| R3 | Passthrough test records downstream HTTP headers with a JDK `HttpServer` | none |
| R4 | Keycloak test container runs without `KC_HOSTNAME`; issuer follows the mapped URL | tests depend on dev-mode issuer behaviour |
| R5 | Test signing keys served per tenant (`/jwks/<tenant>`) | none |
| R6 | `sub` required alongside `azp` | none |
| R7 | Mock CRM excludes Spring Security | M4 must turn it back on deliberately |
| R8 | `resource-id` and `tenants` landed in `application.yml` one task early | none |
| R9 | Two filter chains (public metadata/health; api); Spring's built-in RFC 9728 filter not used because it derives `resource` from the Host header | admin rule and agent filter must live in the api chain |
| R10 | CSRF off app-wide (bearer-only API) | revisit if a browser UI arrives |
| R11 | `error="invalid_token"` only when a token was presented (RFC 6750 §3.1) | none |
| R12 | Compose could not start the gateway between Tasks 3 and 6 | branch not demoable mid-milestone |
| R13 | `MockCrm` test helper disables DB auto-config for the in-JVM mock CRM | none |
| R14 | No `.env.example` (compose reads no `.env`) | none |
| R15 | `/admin/**` needs role `gateway-admin` and `azp` in one global `gateway.admin-clients` list | an operator wanting per-tenant admin client names edits one shared list |
| R16 | Scope of the final-review fix wave (see "Resolved before merge") | none |
