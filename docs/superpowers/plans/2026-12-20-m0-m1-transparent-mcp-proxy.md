# M0–M1: Scaffold + Transparent MCP Proxy — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A gateway that exposes one MCP Streamable HTTP endpoint, aggregates the official filesystem MCP server (stdio) and a mock CRM MCP server (HTTP), namespaces their tools, forwards calls, and gives every message an explicit verdict — no auth yet.

**Architecture:** One Spring Boot 4 MVC app on virtual threads with a hand-written JSON-RPC/MCP wire layer (no SDK on the enforcement path). Downstream servers sit behind one `DownstreamTransport` interface with stdio and HTTP implementations, wrapped by a `DownstreamClient` that does the MCP handshake. A `ToolCatalog` namespaces tools as `<serverId>.<tool>`; a `MethodVerdicts` table decides every agent→gateway method; unknown methods are denied.

**Tech Stack:** Java 21, Gradle 9 (Kotlin DSL, wrapper), Spring Boot 4.2.1, Jackson, JUnit 5, AssertJ, MCP Java SDK 2.2.1 (mock CRM + test client only), Node 22 + `@modelcontextprotocol/server-filesystem@2.5.0`, Docker Compose.

**Spec:** `docs/superpowers/specs/2026-12-20-agent-gateway-design.md` (§3, §4.1, §5.1, §5.2a, §5.3, §5.5 apply to this plan).

**Scope note:** The design covers milestones M0–M7. This plan covers **M0 + M1** only; each later milestone (M2 inbound OAuth, M3 Cedar PDP, M4 mini-STS + Vault, M5 write-ahead audit + kill switch, M6 inspector + demo, M7 docs/bench) gets its own plan when reached, so each plan builds on real code. Keycloak, Vault and Postgres join `docker-compose.yml` in the milestone that first uses them (deviation from the spec's M0 line, to avoid unused services). The spec's "one stdio process per tenant" arrives with tenants in M2; M1 runs one process per downstream.

## Global Constraints

- Java 21 toolchain; base package `dev.agentgateway`; Gradle Kotlin DSL with wrapper committed.
- Spring Boot 4.2.1; `spring.threads.virtual.enabled=true`.
- MCP spec baseline **2025-11-25**: Streamable HTTP, no JSON-RPC batching, `MCP-Protocol-Version` header, `Mcp-Session-Id` header.
- MCP Java SDK 2.2.1 (via `io.modelcontextprotocol.sdk:mcp-bom:2.2.1`) is used **only** in `mock-crm` and in tests — never in `gateway/src/main`.
- Default-deny: any agent→gateway method not in the verdict table is refused (§5.3).
- Fail-closed: downstream error/timeout ⇒ JSON-RPC error to agent, never a fabricated result (§5.5).
- Downstream result size cap: **1 MiB** (1_048_576 bytes) per message; larger ⇒ blocked (§5.3.5).
- Downstream request timeout default **30 s**, configurable per downstream.
- Gateway error codes (server range): `-32001` downstream unavailable, `-32002` downstream timeout, `-32003` result too large, `-32601` method not permitted by gateway, `-32602` unknown tool / invalid params, `-32600` invalid request, `-32700` parse error.
- Server IDs match `^[a-z][a-z0-9-]{0,31}$` (no dots); namespaced tool = `serverId + "." + downstreamToolName`, resolved by splitting on the **first** dot.
- Every milestone ends with: `./gradlew build` green, ADR(s) in `docs/adr/`, entry in `CHANGELOG.md`.
- Commit messages explain the security reasoning; end with the session's attribution lines.

## Review Focus

1. **Downstream tool names containing dots** (allowed by MCP tool-name rules, e.g. `files.read`) — must still round-trip: `fs.files.read` → server `fs`, tool `files.read`. Test in Task 7.
2. **Stdio child process dies mid-call** — pending calls must fail fast with `-32001`, not hang until timeout; process restarted with backoff. Test in Task 4.
3. **Two agents send the same JSON-RPC `id` to the same downstream** — gateway must remap ids so responses never cross sessions. Test in Task 4.
4. **Malformed agent input** (JSON array/batch, non-object, missing `"jsonrpc":"2.0"`, `method` not a string) — `-32600`, never forwarded. Test in Task 2.
5. **Oversized downstream message** (>1 MiB, stdio line or HTTP body/SSE event) — blocked with `-32003` without buffering beyond the cap. Tests in Tasks 4 and 6.

---

## File Structure

```
settings.gradle.kts                      modules: gateway, mock-crm
build.gradle.kts                         shared: Java 21 toolchain, JUnit platform
gradle/libs.versions.toml                pinned versions above
.github/workflows/build.yml              ./gradlew build on push/PR (Node 22 installed for stdio e2e)
docker-compose.yml                       gateway + mock-crm (+ later milestones' services)
README.md  CHANGELOG.md
docs/adr/0000-template.md
docs/adr/0001-thin-mcp-wire-layer.md
docs/adr/0002-gateway-minted-delegated-tokens.md
docs/adr/0003-method-verdicts-and-downstream-traffic.md
docs/adr/0004-tool-namespacing.md
demo/workspace/                          fixture repo mounted read-only into fs server (README with injected instruction comes in M6)
gateway/
  Dockerfile                             JRE 21 + Node 22 + server-filesystem@2.5.0 preinstalled
  src/main/java/dev/agentgateway/
    GatewayApplication.java
    jsonrpc/  JsonRpcMessage.java  JsonRpcCodec.java  JsonRpcException.java  GatewayErrors.java
    downstream/ DownstreamTransport.java  StdioDownstreamTransport.java  HttpDownstreamTransport.java
                DownstreamClient.java  DownstreamProperties.java  DownstreamRegistry.java  IdRemapper.java
    proxy/    MethodVerdicts.java  ToolCatalog.java  McpSession.java  SessionManager.java
              McpEndpointController.java  AgentEventStreams.java
  src/main/resources/application.yml
  src/test/java/dev/agentgateway/...     (mirrors main) + testsupport/FakeStdioServer.java
mock-crm/
  src/main/java/dev/agentgateway/mockcrm/ MockCrmApplication.java  CrmTools.java  CrmData.java
  src/test/java/dev/agentgateway/mockcrm/CrmToolsTest.java
```

---

### Task 1: Repository scaffold, CI and ADR set

**Files:**
- Create: `settings.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml`, Gradle wrapper (`./gradlew`, `gradle/wrapper/*`), `gateway/build.gradle.kts`, `mock-crm/build.gradle.kts`, `gateway/src/main/java/dev/agentgateway/GatewayApplication.java`, `gateway/src/main/resources/application.yml`, `.github/workflows/build.yml`, `.gitignore`, `README.md`, `CHANGELOG.md`, `docs/adr/0000-template.md`, `docs/adr/0001-thin-mcp-wire-layer.md`, `docs/adr/0002-gateway-minted-delegated-tokens.md`
- Test: `gateway/src/test/java/dev/agentgateway/GatewayApplicationTest.java`

**Interfaces:**
- Produces: runnable Spring Boot app `dev.agentgateway.GatewayApplication`; `./gradlew build` passes; virtual threads on.

- [ ] **Step 1: Generate the wrapper** — `gradle wrapper --gradle-version 9.9.4`; verify `./gradlew --version` prints `Gradle 9.9.4`.
- [ ] **Step 2: Write the failing test**

```java
@SpringBootTest(webEnvironment = RANDOM_PORT)
class GatewayApplicationTest {
  @Autowired TestRestTemplate http;
  @Value("${spring.threads.virtual.enabled}") boolean virtualThreads;
  @Test void healthIsUp() {
    assertThat(http.getForObject("/actuator/health", String.class)).contains("\"status\":\"UP\"");
  }
  @Test void virtualThreadsEnabled() { assertThat(virtualThreads).isTrue(); }
}
```
- [ ] **Step 3: Run** `./gradlew :gateway:test` — Expected: FAIL (no application class / context).
- [ ] **Step 4: Implement** build files (Spring Boot 4.2.1 plugin, `spring-boot-starter-web`, `spring-boot-starter-actuator`, test starter), `GatewayApplication`, `application.yml` (`server.port: 8080`, `spring.threads.virtual.enabled: true`, `management.endpoints.web.exposure.include: health`). `mock-crm` module compiles empty for now.
- [ ] **Step 5: Run** `./gradlew build` — Expected: BUILD SUCCESSFUL.
- [ ] **Step 6: Docs** — ADR template (Context / Decision / Alternatives considered / Security consequences / Status). ADR-0001 records §4.1 (option B, why not A/C). ADR-0002 records §4.2 (gateway mini-STS; Keycloak delegation preview as rejected-for-now alternative). README: one-paragraph problem statement, architecture diagram from spec §5.1, "status: M1 in progress". CI workflow: `actions/setup-java` (21, temurin), `actions/setup-node` (22), `./gradlew build`.
- [ ] **Step 7: Commit** — `build: scaffold gateway and mock-crm modules, CI, ADR-0001/0002`.

---

### Task 2: JSON-RPC message model and codec

**Files:**
- Create: `gateway/src/main/java/dev/agentgateway/jsonrpc/{JsonRpcMessage,JsonRpcCodec,JsonRpcException,GatewayErrors}.java`
- Test: `gateway/src/test/java/dev/agentgateway/jsonrpc/JsonRpcCodecTest.java`

**Interfaces:**
- Produces:
  - `sealed interface JsonRpcMessage` with records `Request(JsonNode id, String method, JsonNode params)`, `Notification(String method, JsonNode params)`, `Response(JsonNode id, JsonNode result)`, `ErrorResponse(JsonNode id, int code, String message, JsonNode data)`. `id` is kept as the original `JsonNode` (string or number) so it round-trips byte-exact.
  - `final class JsonRpcCodec` — `JsonRpcMessage parse(String json) throws JsonRpcException`, `String write(JsonRpcMessage m)`.
  - `class JsonRpcException extends Exception` — `int code()`, `JsonNode id()` (null when unknown).
  - `final class GatewayErrors` — the constants from Global Constraints: `PARSE_ERROR=-32700, INVALID_REQUEST=-32600, METHOD_NOT_PERMITTED=-32601, INVALID_PARAMS=-32602, DOWNSTREAM_UNAVAILABLE=-32001, DOWNSTREAM_TIMEOUT=-32002, RESULT_TOO_LARGE=-32003`; `static ErrorResponse error(JsonNode id, int code, String message)`.

- [ ] **Step 1: Write the failing tests**

```java
@Test void parsesRequestPreservingNumericAndStringIds() {
  assertThat(codec.parse("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/list\"}"))
    .isEqualTo(new Request(IntNode.valueOf(7), "tools/list", null));
  assertThat(((Request) codec.parse("{\"jsonrpc\":\"2.0\",\"id\":\"a-1\",\"method\":\"ping\"}")).id().asText()).isEqualTo("a-1");
}
@Test void parsesNotificationResponseAndError() { /* one assertion each: no id ⇒ Notification; result ⇒ Response; error ⇒ ErrorResponse with code+message */ }
@Test void rejectsBatchArray()        { assertCode("[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}]", -32600); }
@Test void rejectsNonObject()         { assertCode("\"hello\"", -32600); }
@Test void rejectsWrongVersion()      { assertCode("{\"jsonrpc\":\"1.0\",\"id\":1,\"method\":\"ping\"}", -32600); }
@Test void rejectsNonStringMethod()   { assertCode("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":5}", -32600); }
@Test void rejectsInvalidJson()       { assertCode("{\"jsonrpc\":", -32700); }
@Test void writeThenParseRoundTrips() { /* for each record type: parse(write(m)).equals(m) */ }
```
- [ ] **Step 2: Run** `./gradlew :gateway:test --tests '*JsonRpcCodecTest'` — Expected: FAIL (classes missing).
- [ ] **Step 3: Implement** with Jackson `ObjectMapper.readTree`; classify by presence of `method`/`id`/`result`/`error`; a message with both `result` and `error` is `-32600`.
- [ ] **Step 4: Run** the same command — Expected: PASS.
- [ ] **Step 5: Commit** — `feat(jsonrpc): strict JSON-RPC 2.0 codec; batches rejected per MCP 2025-11-25`.

---

### Task 3: Method verdict table

**Files:**
- Create: `gateway/src/main/java/dev/agentgateway/proxy/MethodVerdicts.java`
- Test: `gateway/src/test/java/dev/agentgateway/proxy/MethodVerdictsTest.java`

**Interfaces:**
- Produces: `enum Verdict { GATEWAY_HANDLED, LIST_TOOLS, CALL_TOOL, ACCEPT_NOTIFICATION, DENY }`; `static Verdict MethodVerdicts.forAgentMessage(JsonRpcMessage m)`.

- [ ] **Step 1: Write the failing test**

```java
@ParameterizedTest @CsvSource({
  "initialize,GATEWAY_HANDLED", "ping,GATEWAY_HANDLED", "tools/list,LIST_TOOLS", "tools/call,CALL_TOOL",
  "resources/list,DENY", "resources/read,DENY", "prompts/get,DENY", "completion/complete,DENY",
  "logging/setLevel,DENY", "tasks/get,DENY", "x-vendor/anything,DENY", "TOOLS/CALL,DENY" })
void requestVerdicts(String method, Verdict expected) {
  assertThat(MethodVerdicts.forAgentMessage(new Request(IntNode.valueOf(1), method, null))).isEqualTo(expected);
}
@Test void notifications() {
  assertThat(forAgentMessage(new Notification("notifications/initialized", null))).isEqualTo(ACCEPT_NOTIFICATION);
  assertThat(forAgentMessage(new Notification("notifications/cancelled", null))).isEqualTo(ACCEPT_NOTIFICATION);
  assertThat(forAgentMessage(new Notification("notifications/roots/list_changed", null))).isEqualTo(DENY);
}
@Test void responsesFromAgentAreDenied() { // gateway never sends the agent requests in M1
  assertThat(forAgentMessage(new Response(IntNode.valueOf(1), NullNode.instance))).isEqualTo(DENY);
}
```
- [ ] **Step 2: Run** `./gradlew :gateway:test --tests '*MethodVerdictsTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** as an exact-match `Map.of(...)` lookup with `DENY` default (case-sensitive; no prefix matching).
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** — `feat(proxy): explicit default-deny verdict table for agent methods`.

---

### Task 4: DownstreamTransport interface and stdio transport

**Files:**
- Create: `gateway/src/main/java/dev/agentgateway/downstream/{DownstreamTransport,StdioDownstreamTransport,IdRemapper}.java`
- Test: `gateway/src/test/java/dev/agentgateway/downstream/StdioDownstreamTransportTest.java`, `gateway/src/test/java/dev/agentgateway/testsupport/FakeStdioServer.java`

**Interfaces:**
- Consumes: `JsonRpcMessage`, `JsonRpcCodec`, `GatewayErrors` (Task 2).
- Produces:
  - `interface DownstreamTransport extends AutoCloseable` —
    `void start() throws IOException`;
    `CompletableFuture<JsonRpcMessage> request(String method, JsonNode params, Duration timeout)` (completes with `Response` or `ErrorResponse`; gateway-generated id on the wire, original id never sent downstream);
    `void notify(String method, JsonNode params)`;
    `void onServerMessage(Consumer<JsonRpcMessage> listener)` (notifications and server-initiated requests);
    `void respond(JsonRpcMessage response)` (reply to a server-initiated request);
    `void close()`.
  - `final class IdRemapper` — `long next()` (monotonic `AtomicLong`), so ids are unique per transport regardless of agent ids.
  - `StdioDownstreamTransport(List<String> command, Map<String,String> env, int maxMessageBytes)`.

- [ ] **Step 1: Write `FakeStdioServer`** — a `main` in test sources that reads newline-delimited JSON-RPC from stdin and, by method: `echo` ⇒ result = params; `slow` ⇒ sleeps `params.ms` then echo; `die` ⇒ `System.exit(3)`; `big` ⇒ result string of `params.bytes` chars; `notify-me` ⇒ first writes a `notifications/message` then the result. Launched with `List.of(javaBin, "-cp", System.getProperty("java.class.path"), FakeStdioServer.class.getName())`.
- [ ] **Step 2: Write the failing tests**

```java
@Test void requestResponseRoundTrip()  { assertThat(result(t.request("echo", obj("x",1), SECONDS_5))).isEqualTo(obj("x",1)); }
@Test void concurrentRequestsWithSameAgentIdNeverCross() {
  // 50 parallel echo requests, each params {n:i}; every future's result.n == its own i
}
@Test void timeoutYieldsDownstreamTimeout() {
  assertThat(errorCode(t.request("slow", obj("ms",2000), Duration.ofMillis(200)))).isEqualTo(-32002);
}
@Test void processDeathFailsPendingCallsFast() {
  var pending = t.request("slow", obj("ms",10_000), Duration.ofSeconds(30));
  t.request("die", null, SECONDS_5);
  assertThat(errorCode(pending.get(2, SECONDS))).isEqualTo(-32001);   // within 2 s, not 30
}
@Test void restartsAfterDeath() { /* after die, an echo request succeeds within 5 s (backoff starts at 200 ms) */ }
@Test void oversizedLineBlocked() {
  assertThat(errorCode(t.request("big", obj("bytes", 1_048_577), SECONDS_5))).isEqualTo(-32003);
  assertThat(result(t.request("echo", obj("ok",true), SECONDS_5))).isEqualTo(obj("ok",true)); // stream resynced
}
@Test void serverNotificationsReachListener() { /* notify-me ⇒ listener receives Notification("notifications/message") */ }
@Test void stderrIsDrainedNotParsed() { /* fake writes 100 KB to stderr; echo still works */ }
```
- [ ] **Step 3: Run** `./gradlew :gateway:test --tests '*StdioDownstreamTransportTest'` — Expected: FAIL.
- [ ] **Step 4: Implement** — `ProcessBuilder` with the given env only (`environment().clear()` then put `PATH` + supplied vars, so no gateway secrets leak into the child); one virtual-thread reader on stdout with a bounded line reader that, past `maxMessageBytes`, discards to the next `\n` and fails the matching pending call with `-32003` (match by scanning the id prefix if parseable, otherwise fail the oldest pending call); a second reader drains stderr to the log at DEBUG; writes are synchronised and newline-terminated; pending calls in `ConcurrentHashMap<Long, CompletableFuture>`; on process exit fail all pending with `-32001` and restart with exponential backoff 200 ms → 5 s.
- [ ] **Step 5: Run** — Expected: PASS.
- [ ] **Step 6: Commit** — `feat(downstream): stdio transport with id remapping, size cap, crash isolation; child env scrubbed`.

---

### Task 5: Mock CRM MCP server

**Files:**
- Create: `mock-crm/build.gradle.kts` (fill in), `mock-crm/src/main/java/dev/agentgateway/mockcrm/{MockCrmApplication,CrmTools,CrmData}.java`, `mock-crm/src/main/resources/application.yml`, `mock-crm/Dockerfile`
- Test: `mock-crm/src/test/java/dev/agentgateway/mockcrm/CrmToolsTest.java`

**Interfaces:**
- Produces: Streamable HTTP MCP server at `http://<host>:8081/mcp` (SDK servlet/WebMVC server transport from `mcp-bom:2.2.1`; pick the module the BOM provides for servlet servers) with tools:
  - `get_deal {dealId: string}` → deal JSON text content
  - `update_deal {dealId: string, stage: "prospect"|"negotiation"|"won"|"lost"}` → updated deal
  - `refund {orderId: string, amountUsd: number}` → `{refundId, orderId, amountUsd}`; rejects `amountUsd <= 0` with `isError: true`
  - Seed data: deals `D-100` (Acme, negotiation), `D-200` (Globex, prospect); orders `O-1` ($150), `O-2` ($900).
  - `CrmData` is an in-memory `ConcurrentHashMap`, reset on restart.

- [ ] **Step 1: Write the failing test** — use the SDK's sync client over HTTP against the app on a random port:

```java
@Test void listsExactlyThreeTools() { assertThat(toolNames()).containsExactlyInAnyOrder("get_deal","update_deal","refund"); }
@Test void updateDealChangesStage()  { call("update_deal", Map.of("dealId","D-100","stage","won")); assertThat(text(call("get_deal", Map.of("dealId","D-100")))).contains("\"stage\":\"won\""); }
@Test void refundReturnsId()         { assertThat(text(call("refund", Map.of("orderId","O-1","amountUsd",150)))).contains("\"refundId\""); }
@Test void negativeRefundIsToolError(){ assertThat(call("refund", Map.of("orderId","O-1","amountUsd",-5)).isError()).isTrue(); }
```
- [ ] **Step 2: Run** `./gradlew :mock-crm:test` — Expected: FAIL.
- [ ] **Step 3: Implement** the three tools with JSON Schemas for inputs; `server.port: 8081`. Dockerfile: JRE 21, runs the boot jar. (Token validation is added in M4.)
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** — `feat(mock-crm): HTTP MCP server with deal and refund tools for policy scenarios`.

---

### Task 6: HTTP (Streamable HTTP client) downstream transport

**Files:**
- Create: `gateway/src/main/java/dev/agentgateway/downstream/HttpDownstreamTransport.java`
- Modify: `gateway/build.gradle.kts` (`testImplementation(project(":mock-crm"))`)
- Test: `gateway/src/test/java/dev/agentgateway/downstream/HttpDownstreamTransportTest.java`

**Interfaces:**
- Consumes: `DownstreamTransport`, `IdRemapper` (Task 4); mock CRM (Task 5).
- Produces: `HttpDownstreamTransport(URI endpoint, java.net.http.HttpClient client, int maxMessageBytes)` implementing `DownstreamTransport`. Captures `Mcp-Session-Id` from the `initialize` response and sends it plus `MCP-Protocol-Version: 2025-11-25` on every later request; `Accept: application/json, text/event-stream`; parses a JSON body or an SSE stream (events delivered in order; non-matching messages go to `onServerMessage`); `close()` sends `DELETE` with the session id.

- [ ] **Step 1: Write the failing tests** (start mock CRM via `SpringApplicationBuilder(MockCrmApplication.class).run("--server.port=0")`; raw `request("initialize", …)` then `notify("notifications/initialized")`):

```java
@Test void initializeCapturesSessionAndListsTools() { /* tools/list result has 3 tools */ }
@Test void sessionHeaderAndProtocolVersionSentOnFollowUps() { /* WireMock-free: use a tiny HttpServer stub that records headers; assert both headers on 2nd request */ }
@Test void sseResponseIsParsed()   { /* stub returns text/event-stream with one notification event then the response event; future gets Response, listener gets Notification */ }
@Test void oversizedBodyBlocked()  { /* stub returns 1_048_577-byte JSON body ⇒ -32003, reading stops at cap */ }
@Test void connectionRefusedIsUnavailable() { /* endpoint on a closed port ⇒ -32001 */ }
@Test void closeSendsDelete()      { /* stub records DELETE with session id */ }
```
  Use the JDK `com.sun.net.httpserver.HttpServer` for stubs.
- [ ] **Step 2: Run** `./gradlew :gateway:test --tests '*HttpDownstreamTransportTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** with `HttpClient` (virtual-thread executor), `BodyHandlers.ofInputStream()` and a bounded reader; SSE parsed line-by-line (`data:` lines joined per event, blank line ends event), each event's data capped at `maxMessageBytes`.
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** — `feat(downstream): Streamable HTTP client transport with session tracking and size caps`.

---

### Task 7: DownstreamClient, registry and ToolCatalog (namespacing)

**Files:**
- Create: `gateway/src/main/java/dev/agentgateway/downstream/{DownstreamClient,DownstreamProperties,DownstreamRegistry}.java`, `gateway/src/main/java/dev/agentgateway/proxy/ToolCatalog.java`, `docs/adr/0004-tool-namespacing.md`
- Modify: `gateway/src/main/resources/application.yml`
- Test: `gateway/src/test/java/dev/agentgateway/downstream/DownstreamClientTest.java`, `gateway/src/test/java/dev/agentgateway/proxy/ToolCatalogTest.java`

**Interfaces:**
- Consumes: `DownstreamTransport` implementations (Tasks 4, 6).
- Produces:
  - `record DownstreamProperties(String id, Transport transport, List<String> command, Map<String,String> env, URI url, Duration timeout)` bound from `gateway.downstreams[*]`; `enum Transport { STDIO, HTTP }`. Startup fails if an id violates `^[a-z][a-z0-9-]{0,31}$` or is duplicated.
  - `class DownstreamClient` — `DownstreamClient(String serverId, DownstreamTransport t, Duration timeout)`; `void connect()` (sends `initialize` with gateway `clientInfo {name:"agent-gateway"}` and protocol `2025-11-25`, then `notifications/initialized`); `List<JsonNode> listTools()` (follows `nextCursor` pagination); `JsonRpcMessage callTool(String toolName, JsonNode arguments)`; `String serverId()`.
  - `class DownstreamRegistry` — Spring bean; builds and connects one `DownstreamClient` per property entry at startup; a server failing to connect is logged and marked unavailable (its tools absent), the gateway still starts; `Collection<DownstreamClient> all()`; `Optional<DownstreamClient> get(String id)`.
  - `class ToolCatalog` — `List<JsonNode> namespacedTools()` (each tool copied with `name = serverId + "." + name`); `Optional<Route> resolve(String namespacedName)`; `record Route(String serverId, String toolName)`; `void refresh()` / `void refresh(String serverId)`.

- [ ] **Step 1: Write the failing tests**

```java
// ToolCatalogTest (DownstreamClient mocked)
@Test void namespacesByServerId()        { assertThat(names()).containsExactlyInAnyOrder("fs.read_text_file","crm.refund"); }
@Test void resolvesOnFirstDotOnly()     { /* downstream tool "files.read" on server fs ⇒ resolve("fs.files.read") == Route("fs","files.read") */ }
@Test void unknownServerOrToolIsEmpty() { assertThat(catalog.resolve("nope.x")).isEmpty(); assertThat(catalog.resolve("fs.nope")).isEmpty(); assertThat(catalog.resolve("nodot")).isEmpty(); }
@Test void unavailableServerContributesNoTools() { }
@Test void preservesSchemaAndDescription() { /* inputSchema and description unchanged */ }
// DownstreamClientTest (FakeStdioServer extended with initialize/tools/list/tools/call handlers, 2 pages via nextCursor)
@Test void connectPerformsHandshake() { }
@Test void listToolsFollowsPagination() { /* 2 pages ⇒ all tools */ }
// Properties
@Test void rejectsServerIdWithDot() { /* binding "f.s" fails application start */ }
```
- [ ] **Step 2: Run** `./gradlew :gateway:test --tests '*ToolCatalogTest' --tests '*DownstreamClientTest'` — Expected: FAIL.
- [ ] **Step 3: Implement**; `application.yml` example:

```yaml
gateway:
  downstreams:
    - id: fs
      transport: STDIO
      command: [npx, -y, "@modelcontextprotocol/server-filesystem@2.5.0", /workspace]
      timeout: 30s
    - id: crm
      transport: HTTP
      url: http://localhost:8081/mcp
      timeout: 30s
```
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: ADR-0004** — namespacing scheme, first-dot rule, why server ids forbid dots (prevents tool-name-collision policy bypass, a threat-model item).
- [ ] **Step 6: Commit** — `feat(proxy): downstream registry and namespaced tool catalog; first-dot resolution`.

---

### Task 8: MCP endpoint — sessions, initialize, tools/list, tools/call, deny

**Files:**
- Create: `gateway/src/main/java/dev/agentgateway/proxy/{McpSession,SessionManager,McpEndpointController}.java`
- Test: `gateway/src/test/java/dev/agentgateway/proxy/McpEndpointTest.java`

**Interfaces:**
- Consumes: `JsonRpcCodec`, `GatewayErrors` (2); `MethodVerdicts` (3); `DownstreamRegistry`, `ToolCatalog` (7).
- Produces:
  - `record McpSession(String id, String protocolVersion, Instant createdAt)`; `SessionManager` — `McpSession create(String protocolVersion)`, `Optional<McpSession> find(String id)`, `void terminate(String id)`. Ids: 32 random bytes from `SecureRandom`, base64url.
  - `POST /mcp` behaviour:
    - Body parse error ⇒ HTTP 400 with JSON-RPC error body (`-32700`/`-32600`).
    - `initialize` ⇒ new session; response `serverInfo {name:"agent-gateway", version}`, `protocolVersion: "2025-11-25"`, `capabilities: {tools: {listChanged: true}}`; header `Mcp-Session-Id`.
    - Any other message without `Mcp-Session-Id` ⇒ HTTP 400; unknown/terminated id ⇒ HTTP 404.
    - `MCP-Protocol-Version` header present and ≠ `2025-11-25` ⇒ HTTP 400.
    - Notifications with verdict `ACCEPT_NOTIFICATION` ⇒ HTTP 202, empty body.
    - `ping` ⇒ `{}` result. `tools/list` ⇒ `ToolCatalog.namespacedTools()` (single page). `tools/call` ⇒ `resolve(params.name)`; empty ⇒ `-32602 "Unknown tool"`; else forward with the **original** tool name and return the downstream result unchanged except the agent's own `id`. Downstream `ErrorResponse` codes are passed through.
    - `DENY` ⇒ `-32601 "Method not permitted by gateway"`.
    - Responses are `application/json` in this task (SSE in Task 9).
  - `DELETE /mcp` ⇒ terminate session, HTTP 204.

- [ ] **Step 1: Write the failing tests** (`@SpringBootTest(RANDOM_PORT)`; `DownstreamRegistry` replaced by a test config backed by `FakeStdioServer` as server `fs` with tools `echo_tool` and `files.read`):

```java
@Test void initializeReturnsSessionAndCapabilities() { /* header present, protocolVersion 2025-11-25, tools.listChanged true */ }
@Test void requestWithoutSessionIs400() { }
@Test void unknownSessionIs404() { }
@Test void wrongProtocolVersionHeaderIs400() { }
@Test void toolsListIsNamespaced() { assertThat(toolNames()).containsExactlyInAnyOrder("fs.echo_tool","fs.files.read"); }
@Test void toolsCallForwardsOriginalNameAndKeepsAgentId() { /* agent id "abc" ⇒ response id "abc"; fake saw name "echo_tool" */ }
@Test void dottedToolNameRoutes() { /* call "fs.files.read" ⇒ fake saw "files.read" */ }
@Test void unknownToolIs32602() { }
@Test void deniedMethodIs32601AndNeverReachesDownstream() { /* resources/list ⇒ -32601; fake received no message */ }
@Test void initializedNotificationIs202() { }
@Test void downstreamTimeoutSurfacesAs32002() { }
@Test void deleteTerminatesSession() { /* DELETE ⇒ 204, then POST with that id ⇒ 404 */ }
```
- [ ] **Step 2: Run** `./gradlew :gateway:test --tests '*McpEndpointTest'` — Expected: FAIL.
- [ ] **Step 3: Implement** the controller as one `@PostMapping("/mcp", consumes=JSON)` taking the raw body `String` (so the codec, not Spring's binder, parses it) plus a `@DeleteMapping`; dispatch on `MethodVerdicts.forAgentMessage`.
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** — `feat(proxy): MCP endpoint with sessions, namespaced list/call, default-deny for other methods`.

---

### Task 9: Downstream→agent traffic — SSE, progress, list_changed, server-initiated requests

**Files:**
- Create: `gateway/src/main/java/dev/agentgateway/proxy/AgentEventStreams.java`, `docs/adr/0003-method-verdicts-and-downstream-traffic.md`
- Modify: `McpEndpointController.java`, `DownstreamRegistry.java`
- Test: `gateway/src/test/java/dev/agentgateway/proxy/DownstreamTrafficTest.java`

**Interfaces:**
- Consumes: `DownstreamTransport.onServerMessage`, `respond` (4); `ToolCatalog.refresh` (7); `SessionManager` (8).
- Produces:
  - `GET /mcp` (valid session, `Accept: text/event-stream`) ⇒ long-lived SSE stream (`SseEmitter`) registered in `AgentEventStreams` — `void register(String sessionId, SseEmitter e)`, `void broadcast(JsonRpcMessage m)`, `void send(String sessionId, JsonRpcMessage m)`. Without `Accept: text/event-stream` ⇒ 405.
  - `notifications/tools/list_changed` from any downstream ⇒ `ToolCatalog.refresh(serverId)` then **one** `notifications/tools/list_changed` broadcast to all agent streams (coalesced within 250 ms).
  - `tools/call` whose `params._meta.progressToken` is set ⇒ gateway replies with `text/event-stream` on the POST, relays downstream `notifications/progress` carrying that token (downstream token = gateway-generated, mapped back to the agent's token), then the final response, then closes.
  - Downstream `notifications/message` (logging) ⇒ dropped, logged at DEBUG.
  - Downstream requests (`sampling/createMessage`, `elicitation/create`, `roots/list`, anything) ⇒ `respond(ErrorResponse(id, -32601, "Not permitted by gateway"))`, logged at INFO.

- [ ] **Step 1: Write the failing tests** (FakeStdioServer gains: `emit-list-changed`, `progress` (sends 3 progress notifications then result), `ask-sampling` (sends a `sampling/createMessage` request and reports what it got back as the tool result)):

```java
@Test void listChangedIsCoalescedAndBroadcast() { /* two downstream list_changed within 100 ms ⇒ exactly one event on the agent GET stream; next tools/list reflects the new tool */ }
@Test void progressRelayedWithAgentsToken() { /* agent progressToken "p-1" ⇒ 3 SSE progress events with progressToken "p-1", then the result */ }
@Test void serverInitiatedSamplingRefused() { /* tool result shows downstream received error -32601 */ }
@Test void loggingNotificationsNotForwarded() { /* nothing on agent stream */ }
@Test void getWithoutSseAcceptIs405() { }
```
- [ ] **Step 2: Run** `./gradlew :gateway:test --tests '*DownstreamTrafficTest'` — Expected: FAIL.
- [ ] **Step 3: Implement**; `SseEmitter` timeout 0 (no timeout), removed on completion/error.
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: ADR-0003** — the full verdict table (agent→gateway and downstream→agent), why sampling/elicitation are refused (a downstream must not be able to drive the agent's model or user without policy), what opting in later requires.
- [ ] **Step 6: Commit** — `feat(proxy): relay progress and list_changed; refuse server-initiated requests (ADR-0003)`.

---

### Task 10: Compose stack and end-to-end test with a real MCP client

**Files:**
- Create: `gateway/Dockerfile`, `docker-compose.yml`, `demo/workspace/README.md`, `demo/workspace/src/hello.txt`, `gateway/src/test/java/dev/agentgateway/e2e/EndToEndTest.java`, `gateway/src/main/resources/application-docker.yml`
- Modify: `README.md` (quickstart), `CHANGELOG.md` (`## M1 — transparent MCP proxy`)

**Interfaces:**
- Consumes: everything above.
- Produces: `docker compose up --build` serves the gateway on `localhost:8080/mcp` with `fs` (stdio, `/workspace` = `demo/workspace` mounted read-only) and `crm` (`http://mock-crm:8081/mcp`).

- [ ] **Step 1: Write the failing e2e test** — `@SpringBootTest(RANDOM_PORT)` with real downstreams: `fs` via `npx -y @modelcontextprotocol/server-filesystem@2.5.0 <abs path to demo/workspace>`, `crm` via mock CRM started in-test; agent side = **MCP Java SDK** sync client over Streamable HTTP (proves interoperability with a client we didn't write):

```java
@Test void listsToolsFromBothServersNamespaced() {
  assertThat(toolNames()).contains("crm.refund", "crm.get_deal").anyMatch(n -> n.startsWith("fs."));
}
@Test void readsFileThroughFsServer() { assertThat(text(call("fs.read_text_file", Map.of("path","/…/demo/workspace/src/hello.txt")))).contains("hello"); }
@Test void callsCrmThroughGateway()   { assertThat(text(call("crm.get_deal", Map.of("dealId","D-100")))).contains("Acme"); }
@Test void resourcesAreDenied()       { /* client.listResources() fails with -32601 */ }
```
  (Use the actual fs tool name returned by `tools/list`; if 2.5.0 names it differently than `read_text_file`, use that name.)
- [ ] **Step 2: Run** `./gradlew :gateway:test --tests '*EndToEndTest'` — Expected: FAIL until wiring is complete; fix wiring only (no new features).
- [ ] **Step 3: Implement** Dockerfile (`eclipse-temurin:21-jre` + Node 22 + `npm i -g @modelcontextprotocol/server-filesystem@2.5.0`; non-root user; command uses the global binary instead of `npx`), compose (`gateway` depends on `mock-crm` healthy; `./demo/workspace:/workspace:ro`), `application-docker.yml` with the container paths.
- [ ] **Step 4: Run** `./gradlew build` — Expected: BUILD SUCCESSFUL. Then `docker compose up --build -d` and `curl -si -X POST localhost:8080/mcp -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"curl","version":"0"}}}'` — Expected: HTTP 200 with `Mcp-Session-Id` header. `docker compose down`.
- [ ] **Step 5: Docs** — README quickstart (`docker compose up --build`, the curl above, how to point an MCP client at `http://localhost:8080/mcp`); CHANGELOG M0 + M1 entries.
- [ ] **Step 6: Commit** — `feat: compose stack and SDK-client e2e test; M1 complete`.

---

## Milestone exit checklist (M1)
- [ ] `./gradlew build` green locally and in CI.
- [ ] ADR-0001…0004 committed.
- [ ] CHANGELOG has M0 and M1 entries.
- [ ] `docker compose up --build` works from a clean clone.
