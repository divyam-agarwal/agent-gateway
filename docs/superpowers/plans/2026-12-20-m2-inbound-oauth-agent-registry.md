# M2: Inbound OAuth + Agent Registry — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every `/mcp` request carries a validated Keycloak access token; the gateway resolves tenant, user and agent, refuses unregistered or revoked agents before anything is forwarded, and binds each MCP session to the principal that created it.

**Architecture:** Spring Security's OAuth2 resource server validates tokens, choosing one decoder per tenant from an explicit issuer allow-list (JWKS fetched from configured URIs, never from the token). A converter turns the validated `Jwt` into a `CallerAuthentication` carrying a `CallerIdentity(tenantId, userSub, agentClientId)`. A filter after authentication checks the Postgres-backed agent registry on every `/mcp` request. `SessionManager` records each session's owner and caps sessions per principal. A tenant-scoped admin API manages the registry.

**Tech Stack:** Java 21, Spring Boot 4.2.1 (Spring Security 7.2.1, Flyway 12.11.0, PostgreSQL JDBC 42.7.15 — all from the Boot BOM), Testcontainers 2.0.5 (`testcontainers-postgresql`, `testcontainers-junit-jupiter`), Keycloak 26.8.3 (`keycloak/keycloak:26.8.3` on Docker Hub — verified present, as is `postgres:18`), Nimbus JOSE (via Spring Security) for test tokens.

**Spec:** `docs/superpowers/specs/2026-12-20-m2-inbound-oauth-agent-registry-design.md` (all sections), parent `docs/superpowers/specs/2026-12-20-agent-gateway-design.md` §5.2, §5.5.

**Scope note:** Per-tenant stdio processes and per-principal downstream sessions are **M2.5** (separate design). Closing open streams / aborting in-flight calls on revoke is **M5**.

## Global Constraints

- Everything from the M1 plan's Global Constraints still holds (Java 21, Boot 4.2.1, MCP 2025-11-25, default-deny, fail-closed, error codes, 1 MiB cap).
- New gateway error codes in `GatewayErrors`: `TOO_MANY_SESSIONS = -32004`, `AGENT_NOT_AUTHORIZED = -32005`. Registry unavailable reuses `DOWNSTREAM_UNAVAILABLE = -32001` with HTTP 503.
- Config: `gateway.resource-id` (e.g. `http://localhost:8080/mcp`); `gateway.tenants[]` = `{id, issuer, jwks-uri}`; `gateway.sessions.per-principal-max` default **10**. Global session cap stays **10 000**.
- Token rules: `Authorization: Bearer` header only; `iss` exactly one configured issuer; alg allow-list **RS256** only; `exp` and `iat` required; clock skew **30 s**; `aud` contains `gateway.resource-id`; `typ` claim = `Bearer`; `azp` present and non-blank.
- 401 header: `WWW-Authenticate: Bearer resource_metadata="<base>/.well-known/oauth-protected-resource/mcp"`, plus `error="invalid_token"` when a token was presented. Metadata document: `resource`, `authorization_servers` (every tenant issuer), `bearer_methods_supported: ["header"]`.
- Unauthenticated paths: `GET /actuator/health`, `GET /.well-known/oauth-protected-resource/mcp`. Everything else denied by default (all dispatcher types).
- The inbound token is never logged, never stored in sessions, never forwarded downstream.
- Admin role: realm role `gateway-admin` read from Keycloak's `realm_access.roles` claim.
- Demo secrets in realm exports are labelled demo-only placeholders; nothing environment-specific committed.
- Each task ends with `./gradlew build` green; commit messages explain the security reasoning.

## Review Focus

1. **Token from a tenant whose JWKS endpoint is down at startup** — the gateway must still start, and that tenant's requests fail 401 until keys load (lazy JWKS fetch); other tenants unaffected. Test in Task 1.
2. **Async dispatch paths** (SSE `GET /mcp`, streamed `POST` answered as `text/event-stream`) — security context and registry check must apply; an unauthenticated GET must get 401, not an open stream. Test in Task 2.
3. **Token whose `aud` is a JSON string, not an array** (Keycloak emits a string when there is one audience) — must be accepted when it equals the resource id. Test in Task 1.
4. **Same `clientId` in two tenants; admin of one revokes it** — the other tenant's agent stays active. Test in Task 4.
5. **Session cap slot freed on every end path** (DELETE, idle expiry, sweep) — a principal at the cap can initialize again after one session ends. Test in Task 5.

---

## File Structure

```
gradle/libs.versions.toml                     + security, jdbc, flyway, postgresql, testcontainers entries
gateway/build.gradle.kts                      + those dependencies
gateway/src/main/java/dev/agentgateway/
  identity/  IdentityProperties.java          gateway.resource-id + gateway.tenants
             CallerIdentity.java              (tenantId, userSub, agentClientId)
             CallerAuthentication.java        Authentication carrying CallerIdentity + roles
             TokenValidators.java             per-tenant OAuth2TokenValidator<Jwt>
             TenantJwtDecoders.java           issuer → AuthenticationManager (allow-list)
             SecurityConfig.java              filter chains for /mcp, /admin, public paths
             BearerChallengeEntryPoint.java   401 + WWW-Authenticate resource_metadata
             ResourceMetadataController.java  RFC 9728 document
  registry/  Agent.java  AgentStatus.java  AgentRegistry.java  JdbcAgentRegistry.java
             RegistryConfig.java  RegistryUnavailableException.java  AgentExistsException.java
             AgentAuthorizationFilter.java    registry check on /mcp
  admin/     AdminAgentsController.java
  proxy/     McpSession.java  SessionManager.java  McpEndpointController.java   (modified)
  jsonrpc/   GatewayErrors.java                                                 (modified)
gateway/src/main/resources/
  application.yaml                            + gateway.resource-id, tenants (empty), sessions
  application-docker.yaml                     + datasource, tenants acme/globex
  db/migration/V1__agent_registry.sql
gateway/src/test/java/dev/agentgateway/
  testsupport/ TestIdentity.java  InMemoryAgentRegistry.java  KeycloakContainer.java (Task 6)
  identity/    TokenValidationTest.java  SecurityChainTest.java
  registry/    JdbcAgentRegistryTest.java  AgentAuthorizationTest.java
  admin/       AdminAgentsControllerTest.java
  proxy/       SessionBindingTest.java  (+ existing M1 tests send test tokens)
  e2e/         KeycloakEndToEndTest.java
deploy/keycloak/ acme-realm.json  globex-realm.json
docker-compose.yml  .env.example  demo/m2-demo.sh  README.md  CHANGELOG.md
docs/adr/0005-inbound-identity.md  docs/adr/0006-agent-registry-and-session-binding.md
docs/adr/0003-method-verdicts-and-downstream-traffic.md (limitation re-worded "until M2.5")
```

---

### Task 1: Token validation per tenant

**Files:**
- Modify: `gradle/libs.versions.toml`, `gateway/build.gradle.kts` (add `spring-boot-starter-security-oauth2-resource-server`; test: `spring-boot-starter-security-oauth2-resource-server-test`)
- Create: `identity/{IdentityProperties,CallerIdentity,CallerAuthentication,TokenValidators,TenantJwtDecoders}.java`
- Create: `testsupport/TestIdentity.java`
- Test: `identity/TokenValidationTest.java` (plain JUnit, no Spring context)

**Interfaces:**
- Produces:
  - `@ConfigurationProperties("gateway") record IdentityProperties(URI resourceId, List<Tenant> tenants)`; `record Tenant(String id, String issuer, URI jwksUri)`. Tenant ids follow the server-id pattern `^[a-z][a-z0-9-]{0,31}$`; duplicate ids or issuers fail startup.
  - `record CallerIdentity(String tenantId, String userSub, String agentClientId)` — `toString()` prints all three (none is secret).
  - `final class CallerAuthentication extends AbstractAuthenticationToken` — `CallerIdentity caller()`, `Set<String> realmRoles()`, `getPrincipal()` returns the `CallerIdentity`; `getCredentials()` returns `null` (the token is not retained).
  - `final class TokenValidators` — `static OAuth2TokenValidator<Jwt> forTenant(Tenant t, URI resourceId)`; composite of issuer, timestamps (skew 30 s, `exp` + `iat` required), audience, `typ == "Bearer"`, `azp` non-blank. Each failure carries an `OAuth2Error("invalid_token", <short reason>)`.
  - `@Component TenantJwtDecoders implements AuthenticationManagerResolver<String>` — `AuthenticationManager resolve(String issuer)`; returns `null` for an unconfigured issuer (Spring's `JwtIssuerAuthenticationManagerResolver` then answers 401). Decoder per tenant: `NimbusJwtDecoder.withJwkSetUri(jwksUri).jwsAlgorithm(RS256)`, created once and lazily fetching keys; converter → `CallerAuthentication` (`realm_access.roles` → `realmRoles`).
  - Test support `TestIdentity`: one RSA key pair + a JDK `HttpServer` on a random port serving the JWKS at `/jwks`; `static Tenant tenant(String id)` (issuer `https://test.invalid/realms/<id>`); `static String token(String tenantId, String sub, String azp)` valid for `TestIdentity.RESOURCE_ID`; `static TokenBuilder builder(...)` to override any claim/header (alg, typ, aud as string or array, exp, signing key); `static void register(DynamicPropertyRegistry r, String... tenantIds)` for Spring tests.

- [ ] **Step 1: Write the failing tests** (`TokenValidationTest`, authenticating `new BearerTokenAuthenticationToken(token)` through `TenantJwtDecoders.resolve(issuer)`):

```java
@Test void validTokenYieldsCallerIdentity() { /* tenantId "acme", userSub "alice", agentClientId "coding-agent" */ }
@Test void audienceAsSingleStringIsAccepted() { }
@Test void unknownIssuerResolvesToNull() { }
@Test void wrongAudienceIsRejected() { }
@Test void expiredTokenIsRejected() { /* exp = now - 31s */ }
@Test void expiryWithinSkewIsAccepted() { /* exp = now - 20s */ }
@Test void missingIatIsRejected() { }
@Test void idTokenTypIsRejected() { /* typ "ID" */ }
@Test void missingAzpIsRejected() { }
@Test void hs256AndNoneAreRejected() { }
@Test void signatureFromOtherKeyIsRejected() { }
@Test void tokenFromTenantAValidatedAgainstTenantBKeysFails() { /* acme issuer but globex key ⇒ reject */ }
@Test void realmRolesAreExtracted() { assertThat(auth.realmRoles()).containsExactly("gateway-admin"); }
@Test void jwksDownAtCreationDoesNotThrowAndRejectsUntilReachable() { /* Review Focus 1 */ }
```
- [ ] **Step 2: Run** `./gradlew :gateway:test --tests '*TokenValidationTest'` — Expected: FAIL (classes missing).
- [ ] **Step 3: Implement** the classes above. Adding the starter turns Spring Security on for the whole app, so in the same step add a temporary permit-all `SecurityFilterChain` in `SecurityConfig` (replaced in Task 2) so the M1 suite stays green.
- [ ] **Step 4: Run** `./gradlew :gateway:build` — Expected: PASS, M1 tests unchanged.
- [ ] **Step 5: Commit** — `feat(identity): per-tenant JWT validation with issuer allow-list, audience, typ and azp checks`.

---

### Task 2: Security chain on `/mcp`, 401 challenge, protected resource metadata

**Files:**
- Create: `identity/{SecurityConfig,BearerChallengeEntryPoint,ResourceMetadataController}.java` (SecurityConfig replaces Task 1's stub)
- Modify: `application.yaml` (`gateway.resource-id`, `gateway.tenants: []`), `application-test.yaml` if present
- Modify: every `@SpringBootTest` in `gateway/src/test` (`GatewayApplicationTest`, `McpEndpointTest`, `DownstreamTrafficTest`, `StreamedCallErrorTest`, `e2e/EndToEndTest`): add `@DynamicPropertySource` → `TestIdentity.register(r, "test")` and send `Authorization: Bearer TestIdentity.token("test","alice","test-agent")` on every request (the e2e SDK client via its request customizer)
- Create: `docs/adr/0005-inbound-identity.md`
- Test: `identity/SecurityChainTest.java`

**Interfaces:**
- Consumes: `TenantJwtDecoders`, `IdentityProperties`, `TestIdentity` (1).
- Produces:
  - `SecurityConfig`: stateless, CSRF off for `/mcp` and `/admin/**` (bearer-only APIs), `oauth2ResourceServer` with `JwtIssuerAuthenticationManagerResolver(tenantJwtDecoders)`; `permitAll` only for the two public paths; `anyRequest().authenticated()`; entry point `BearerChallengeEntryPoint`. Leaves a hook (`AgentAuthorizationFilter` added in Task 3, admin role rule in Task 4).
  - `BearerChallengeEntryPoint`: 401, header per Global Constraints, `Content-Type: application/json`, body `{"error":"invalid_token"}` or `{"error":"unauthorized"}`; logs the reason at INFO, sanitized, never the token.
  - `GET /.well-known/oauth-protected-resource/mcp` → JSON per Global Constraints, `Cache-Control: max-age=300`.

- [ ] **Step 1: Write the failing tests** (`SecurityChainTest`, `@SpringBootTest(RANDOM_PORT)`, tenants `acme` and `globex` from `TestIdentity`, downstream registry stubbed as in `McpEndpointTest`):

```java
@Test void postWithoutTokenIs401WithResourceMetadataAndNoErrorParam() { }
@Test void postWithBadTokenIs401WithInvalidTokenError() { }
@Test void tokenInQueryStringIsIgnored() { /* ?access_token=<valid> and no header ⇒ 401 */ }
@Test void unauthenticatedGetIs401NotAStream() { /* Accept: text/event-stream ⇒ 401 JSON (Review Focus 2) */ }
@Test void unauthenticatedDeleteIs401() { }
@Test void unknownPathRequiresAuth() { /* GET /nope without token ⇒ 401 */ }
@Test void healthAndMetadataArePublic() { }
@Test void metadataListsBothIssuersAndResource() { }
@Test void validTokenReachesInitialize() { }
@Test void downstreamNeverSeesAuthorizationHeader() { /* fake stdio server's received lines and the mock HTTP server's request headers contain no token */ }
@Test void tokenNeverLogged() { /* capture logs (OutputCaptureExtension) across a 401 and a 200; token string absent */ }
```
- [ ] **Step 2: Run** `./gradlew :gateway:test --tests '*SecurityChainTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** the config, entry point and controller; migrate the M1 Spring tests as listed.
- [ ] **Step 4: Write ADR-0005** (template `docs/adr/0000-template.md`): multi-issuer allow-list with configured JWKS URIs (no discovery from `iss`: SSRF and issuer-confusion reasons); `aud` = resource per RFC 8707 and the MCP spec's "MUST NOT accept tokens not intended for it"; `typ` check rejects ID/refresh tokens; `azp` = agent, `sub` = user; RS256-only; single endpoint vs `/t/{tenant}/mcp` (alternative); ROPC on demo clients only and why the gateway cannot and need not tell grants apart; no `scope` in M2.
- [ ] **Step 5: Run** `./gradlew :gateway:build` — Expected: PASS (all M1 tests now authenticated).
- [ ] **Step 6: Commit** — `feat(identity): require bearer tokens on /mcp with RFC 9728 challenge and metadata`.

---

### Task 3: Agent registry (Postgres) and per-request agent check

**Files:**
- Modify: `libs.versions.toml`, `gateway/build.gradle.kts` (`spring-boot-starter-jdbc`, `spring-boot-starter-flyway`, `org.flywaydb:flyway-database-postgresql`, runtime `org.postgresql:postgresql`; test: `spring-boot-testcontainers`, `org.testcontainers:testcontainers-postgresql`, `testcontainers-junit-jupiter`)
- Create: `registry/{Agent,AgentStatus,AgentRegistry,JdbcAgentRegistry,RegistryConfig,RegistryUnavailableException,AgentExistsException,AgentAuthorizationFilter}.java`, `db/migration/V1__agent_registry.sql`
- Create: `testsupport/InMemoryAgentRegistry.java`
- Modify: `SecurityConfig` (add filter), `GatewayErrors` (`TOO_MANY_SESSIONS`, `AGENT_NOT_AUTHORIZED`), test profile config (exclude DataSource and Flyway auto-configuration; the builder confirms Boot 4's class names), M1 Spring tests register an `InMemoryAgentRegistry` bean with `("test","test-agent")` ACTIVE
- Postgres-backed Spring tests (here and in Tasks 4 and 6) use a separate profile `pgtest` without those exclusions and set `spring.datasource.*` from the container via `@DynamicPropertySource`; one shared static container per JVM keeps the suite fast.
- Test: `registry/JdbcAgentRegistryTest.java`, `registry/AgentAuthorizationTest.java`

**Interfaces:**
- Produces:
  - `enum AgentStatus { ACTIVE, REVOKED }`
  - `record Agent(String tenantId, String clientId, String displayName, String ownerSub, AgentStatus status, Instant createdAt, Instant updatedAt, String updatedBy)`
  - `interface AgentRegistry`:
    - `Optional<Agent> find(String tenantId, String clientId)`
    - `List<Agent> list(String tenantId)` (ordered by `clientId`)
    - `Agent register(String tenantId, String clientId, String displayName, String ownerSub, String adminSub)` — throws `AgentExistsException`
    - `Optional<Agent> setStatus(String tenantId, String clientId, AgentStatus status, String adminSub)` — empty if absent; idempotent
    - every method throws `RegistryUnavailableException` (unchecked) when the store fails
  - `JdbcAgentRegistry` using `JdbcClient`; bean defined in `RegistryConfig` with `@ConditionalOnProperty("spring.datasource.url")`. No `AgentRegistry` bean ⇒ startup fails (fail-closed).
  - `V1__agent_registry.sql`: table `agent` — `tenant_id varchar(32)`, `client_id varchar(255)`, `display_name varchar(200) not null`, `owner_sub varchar(255) not null`, `status varchar(16) not null check (status in ('ACTIVE','REVOKED'))`, `created_at`/`updated_at timestamptz not null`, `updated_by varchar(255) not null`, PK `(tenant_id, client_id)`.
  - `AgentAuthorizationFilter` (`OncePerRequestFilter`, only `/mcp`, after `BearerTokenAuthenticationFilter`, also on async dispatch): `find(caller.tenantId, caller.agentClientId)`; absent or `REVOKED` ⇒ HTTP 403, JSON-RPC body `error(null, -32005, "Agent not authorized")`, log at INFO with `CallerIdentity`; `RegistryUnavailableException` ⇒ 503, `error(null, -32001, "Agent registry unavailable")`, log at WARN.

- [ ] **Step 1: Write the failing tests**

`JdbcAgentRegistryTest` (Testcontainers `postgres:18`, Flyway applied):
```java
@Test void registerThenFind() { }
@Test void registerTwiceThrowsAgentExists() { }
@Test void sameClientIdInTwoTenantsIsIndependent() { /* revoke in acme; globex still ACTIVE (Review Focus 4) */ }
@Test void setStatusIsIdempotentAndRecordsUpdatedBy() { }
@Test void setStatusOnUnknownIsEmpty() { }
@Test void listIsTenantScopedAndOrdered() { }
@Test void databaseDownThrowsRegistryUnavailable() { /* stop container, call find */ }
```
`AgentAuthorizationTest` (`@SpringBootTest`, `InMemoryAgentRegistry`):
```java
@Test void registeredActiveAgentPasses() { }
@Test void unregisteredAgentIs403WithMinus32005AndNothingForwarded() { }
@Test void revokedAgentIs403OnNextRequest() { /* initialize OK, revoke in registry, next tools/list ⇒ 403 */ }
@Test void agentRegisteredInOtherTenantIs403() { }
@Test void registryFailureIs503AndNothingForwarded() { }
@Test void getStreamAndDeleteAreCheckedToo() { }
```
- [ ] **Step 2: Run** `./gradlew :gateway:test --tests '*AgentRegistryTest' --tests '*AgentAuthorizationTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** the registry, migration, filter and test-profile wiring.
- [ ] **Step 4: Run** `./gradlew :gateway:build` — Expected: PASS.
- [ ] **Step 5: Commit** — `feat(registry): Postgres agent registry checked on every /mcp request, fail-closed`.

---

### Task 4: Tenant-scoped admin API

**Files:**
- Create: `admin/AdminAgentsController.java`
- Modify: `SecurityConfig` (`/admin/**` requires realm role `gateway-admin`; the `AgentAuthorizationFilter` does not apply)
- Test: `admin/AdminAgentsControllerTest.java` (`@SpringBootTest`, Testcontainers Postgres, real `JdbcAgentRegistry`)

**Interfaces:**
- Consumes: `AgentRegistry`, `Agent` (3); `CallerAuthentication` (1).
- Produces (JSON, tenant = caller's tenant, `adminSub` = caller's `userSub`):
  - `POST /admin/agents` body `{clientId, displayName, ownerSub}` ⇒ 201 + `Agent`; 409 if exists; 400 if a field is blank or `clientId` > 255 chars.
  - `GET /admin/agents` ⇒ 200 `[Agent]`; `GET /admin/agents/{clientId}` ⇒ 200 or 404.
  - `POST /admin/agents/{clientId}/revoke` and `/reinstate` ⇒ 200 + `Agent`; 404 if absent.
  - `RegistryUnavailableException` ⇒ 503 `{"error":"registry_unavailable"}`.

- [ ] **Step 1: Write the failing tests**:

```java
@Test void nonAdminTokenIs403() { }
@Test void noTokenIs401() { }
@Test void registerListGetRevokeReinstate() { /* full lifecycle; updatedBy = admin sub */ }
@Test void duplicateIs409() { }
@Test void blankFieldsAre400() { }
@Test void adminOfAcmeCannotSeeOrChangeGlobexAgents() { /* list excludes; revoke globex client id ⇒ 404 */ }
@Test void revokeTakesEffectOnAgentsNextMcpRequest() { /* agent initialize OK → admin revoke → agent POST ⇒ 403 */ }
```
- [ ] **Step 2: Run** `./gradlew :gateway:test --tests '*AdminAgentsControllerTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** the controller and the security rule.
- [ ] **Step 4: Run** `./gradlew :gateway:build` — Expected: PASS.
- [ ] **Step 5: Commit** — `feat(admin): tenant-scoped agent registration, revoke and reinstate`.

---

### Task 5: Sessions bound to principals, per-principal cap

**Files:**
- Modify: `proxy/McpSession.java` (add `CallerIdentity owner`), `proxy/SessionManager.java`, `proxy/McpEndpointController.java`, `SessionManagerTest.java`
- Create: `docs/adr/0006-agent-registry-and-session-binding.md`
- Test: `proxy/SessionBindingTest.java`

**Interfaces:**
- Consumes: `CallerIdentity`, `CallerAuthentication` (1).
- Produces:
  - `record McpSession(String id, String protocolVersion, Instant createdAt, CallerIdentity owner)` (`toString` still omits `id`).
  - `SessionManager.create(String protocolVersion, CallerIdentity owner)` — throws `TooManySessionsException` (global cap) or `PrincipalSessionLimitException` (new, per-principal cap from `gateway.sessions.per-principal-max`, default 10).
  - `Optional<McpSession> findOwned(String id, CallerIdentity caller)` — empty when unknown, expired **or** owned by someone else; a foreign lookup does not refresh `lastUsed`. The controller uses only this; `find(String)` stays package-private for internal use.
  - Per-principal counts are reserved before the session is stored and released in the same single `remove` path as the global count.
  - Controller: caller from `SecurityContextHolder` as `CallerAuthentication`; foreign session ⇒ 404 exactly as unknown id (same body, same headers); `PrincipalSessionLimitException` ⇒ HTTP 429, `-32004 "Too many sessions"`.

- [ ] **Step 1: Write the failing tests**

`SessionManagerTest` additions:
```java
@Test void perPrincipalCapIsEnforced() { /* 10 for alice ok, 11th throws PrincipalSessionLimitException; bob still ok */ }
@Test void capSlotFreedOnTerminateExpiryAndSweep() { /* Review Focus 5 */ }
@Test void foreignLookupIsEmptyAndDoesNotRefreshLastUsed() { }
@Test void concurrentCreatesNeverExceedPerPrincipalCap() { }
```
`SessionBindingTest` (`@SpringBootTest`, `TestIdentity` tenants `acme` + `globex`, all agents ACTIVE in `InMemoryAgentRegistry`):
```java
@Test void sessionUsedByOtherUserIs404() { }
@Test void sessionUsedByOtherAgentIs404() { }
@Test void sessionUsedFromOtherTenantIs404() { }
@Test void foreign404IsIndistinguishableFromUnknown404() { /* status, headers, body equal */ }
@Test void foreignGetDoesNotStealTheStream() { /* owner's GET stream stays registered */ }
@Test void foreignDeleteDoesNotTerminate() { }
@Test void eleventhInitializeIs429WithMinus32004() { }
@Test void newTokenSamePrincipalKeepsSession() { /* second token for alice/coding-agent works on the session */ }
```
- [ ] **Step 2: Run** `./gradlew :gateway:test --tests '*SessionManagerTest' --tests '*SessionBindingTest'` — Expected: FAIL.
- [ ] **Step 3: Implement**.
- [ ] **Step 4: Write ADR-0006**: registry in Postgres with no cache (revocation latency = next request; M5 revisits for the kill-switch target); 403 vs 401 semantics; session bound to (tenant, user, agent) because the MCP session id must not act as a credential; 404-not-403 on a foreign session (no existence oracle); per-principal cap 10 and why; known limitations (open GET streams survive revoke until M5; downstream sessions still shared until M2.5).
- [ ] **Step 5: Run** `./gradlew :gateway:build` — Expected: PASS.
- [ ] **Step 6: Commit** — `feat(proxy): bind MCP sessions to their principal and cap sessions per principal`.

---

### Task 6: Keycloak + Postgres in compose, demo realms, end-to-end test, docs

**Files:**
- Create: `deploy/keycloak/acme-realm.json`, `deploy/keycloak/globex-realm.json`, `.env.example`, `demo/m2-demo.sh`, `testsupport/KeycloakContainer.java`, `e2e/KeycloakEndToEndTest.java`
- Modify: `docker-compose.yml`, `application-docker.yaml`, `README.md`, `CHANGELOG.md`, `docs/adr/0003-…md` (limitation: "until M2.5"), `.github/workflows/build.yml` only if the e2e needs it (Docker is on `ubuntu-latest`)

**Interfaces:**
- Consumes: everything above.
- Produces:
  - Realm `acme`: users `alice`, `bob`, `acme-admin` (realm role `gateway-admin`); clients `coding-agent`, `support-agent` (confidential, standard flow + direct access grants **on**, service accounts **off**, audience mapper adding `gateway.resource-id` to the access token), `gateway-admin-cli` (same audience mapper, direct access grants on). Access-token signature RS256. Realm `globex`: user `carol`, `globex-admin`, client `coding-agent` (same shape) and `gateway-admin-cli`. All passwords/secrets `demo-only-…` placeholders.
  - Compose: `postgres:18` (gateway registry; healthcheck `pg_isready`; not published); `keycloak/keycloak:26.8.3` `start-dev --import-realm`, realm files mounted read-only at `/opt/keycloak/data/import`, `KC_HOSTNAME=http://localhost:8180` so `iss` is `http://localhost:8180/realms/<realm>` for host agents and the gateway alike, published on `127.0.0.1:8180`; gateway `depends_on` both healthy; tenants' `jwks-uri` = `http://keycloak:8080/realms/<realm>/protocol/openid-connect/certs`.
  - `KeycloakContainer` (Testcontainers `GenericContainer` on `keycloak/keycloak:26.8.3`, imports both realm files, waits for `/realms/acme`); the test sets the hostname to the container's mapped URL and registers tenant `issuer`/`jwks-uri` from it via `@DynamicPropertySource`.
  - `demo/m2-demo.sh` (bash + curl + jq): admin token → register `coding-agent` → Alice's token → `initialize` → `tools/list` → `fs.read_text_file` on `src/hello.txt` → revoke → same call ⇒ 403.

- [ ] **Step 1: Write the failing test** `KeycloakEndToEndTest` (Keycloak + Postgres containers, gateway on random port, fs downstream = `FakeStdioServer`):

```java
@Test void aliceCodingAgentFullFlow() { /* register via admin API with acme-admin token; initialize, tools/list OK */ }
@Test void realKeycloakAccessTokenHasExpectedClaims() { /* aud contains resource id, typ Bearer, azp coding-agent, realm role on admin token */ }
@Test void idTokenFromSameLoginIs401() { /* request scope openid, send id_token */ }
@Test void unregisteredAgentIs403() { /* support-agent not registered */ }
@Test void globexTokenOnAcmeSessionIs404() { }
@Test void revokeThenCallIs403() { }
```
- [ ] **Step 2: Run** `./gradlew :gateway:test --tests '*KeycloakEndToEndTest'` — Expected: FAIL (no realm files/container yet).
- [ ] **Step 3: Implement** realm exports, container helper, compose, docker profile config.
- [ ] **Step 4: Run** the e2e test — Expected: PASS. Then `docker compose up --build -d` and `demo/m2-demo.sh` — Expected: the script prints the tool result, then a 403 after revoke; `docker compose down -v`.
- [ ] **Step 5: Docs**: README quickstart (compose up, then demo script; demo credentials are demo-only; production agents use auth code + PKCE); CHANGELOG `### M2 – Inbound OAuth and agent registry` with known limitations (open streams survive revoke until M5; downstream sessions/stdio processes shared across tenants until M2.5; ROPC on demo clients; no registry cache); ADR-0003 limitation re-worded. Replace the M1 limitation "No authentication" and the session-exhaustion line as resolved.
- [ ] **Step 6: Run** `./gradlew build` — Expected: PASS.
- [ ] **Step 7: Commit** — `feat: Keycloak and Postgres in compose, demo realms and end-to-end identity test; M2 complete`.
