# Agent Gateway — Design

Status: draft for approval (owner decisions through 2026-12-20 incorporated) · Date: 2026-12-20

## 1. Intent and why

A gateway in front of AI agents' MCP tool calls that answers, on every call: **which agent, acting for
which user, may call which tool on which resource — with what credential — and can we prove afterwards
what happened?** Pipeline per call: identity → Cedar policy decision → gateway-minted scoped token →
forward → inspect result → audit. Plus an instant kill switch.

It is a **portfolio project** for a career move into AI platform security (targets: Okta SecureAI /
Agent Gateway, AWS AgentCore, Google Agent Governance, Cisco, Palo Alto). The owner is a senior Java/AWS
backend engineer with 8–10 h/week; MVP in ~3–4 months. What a hiring manager reviews — design reasoning,
ADRs, threat model, benchmarks, a reproducible demo — matters as much as the code.

## 2. Goals, non-goals, anti-goals

**Goals (MVP)**
1. One MCP endpoint (Streamable HTTP) aggregating 2 downstream MCP servers with namespaced tools; filtered
   `tools/list`.
2. Inbound OAuth: validate Keycloak-issued JWTs; resolve tenant, user, agent.
3. In-process Cedar PDP on every `tools/call` with argument context; default-deny; explainable decisions.
4. Gateway-minted, per-call, audience-restricted delegated tokens (`sub`=user, `act`=agent); downstream
   credentials held in Vault, never visible to the agent.
5. Structured, hash-chained audit event per decision.
6. Kill switch with measured time-to-effect.
7. Pluggable `ContentInspector` on tool results (prompt-injection detection); gateway works with it off.
8. Threat model, Staff-format design doc, benchmarks, 3-min demo video.

**Acceptance criteria**
- Unregistered agent, revoked agent, or unknown tool ⇒ always denied (tests).
- No agent-visible payload ever contains a downstream credential (test scans every response).
- PDP p99 < 5 ms in-process at a stated load; end-to-end added latency reported honestly.
- Kill switch effective < 5 s (measured, reported).
- Every decision emits an audit event with the act-chain.
- Headline demo reproducible from a clean clone with one command (`docker compose up` + demo script).

**Non-goals:** training ML classifiers; building an IdP; LLM/model-traffic routing; endpoint DLP;
production HA.

**Anti-goals (failure even if it "works")**
- Fail-open by accident: any unhandled path that forwards a call without a policy decision.
- A toy: no threat model, no benchmarks, or numbers that aren't reproducible.
- Re-hosting tools through an SDK such that unknown protocol messages are silently dropped or silently
  forwarded instead of having an explicit verdict.
- Drifting into a language switch (Go/Python) before the Java MVP is done.

## 3. Constraints

- **Java 21**, Gradle (Kotlin DSL), JUnit 5, Testcontainers. Java-first is deliberate.
- 8–10 h/week ⇒ milestones must each end shippable (tests green, ADR, changelog entry).
- Local-first: everything runs in docker-compose on macOS arm64 and Linux x86_64. Cloud only at/after M7,
  torn down after demos.
- Public GitHub repo from day one (`agent-gateway`); commits and ADRs explain security reasoning.
- Verified versions (2026-12-20, re-check at M0): Spring Boot 4.2.1; cedar-java 4.11.0 (JNI — confirm
  native libs for macOS arm64 + linux x86_64); MCP Java SDK 2.2.1 (`mcp-core`, servlet/webmvc server,
  JDK HTTP client); MCP spec baseline **2025-11-25** (latest revision found; confirm none newer at M0).
- Keycloak: standard token exchange = impersonation only; `act`-claim delegation is tech preview — not
  relied upon (see §5.2).

## 4. Approaches considered

### 4.1 Framework / protocol handling (decided: B)
| | Approach | Trade-off |
|---|---|---|
| A | Spring Boot + MCP Java SDK both sides (re-host each tool as an SDK handler) | Fastest start; but gateway only sees SDK-modelled messages, unknown features dropped, two sessions to reconcile per agent |
| **B** | **Spring Boot MVC on virtual threads + hand-written thin MCP wire layer** | Protocol-aware passthrough like real gateways; every message gets an explicit verdict; plain blocking Java. Costs ~1–2 extra weeks in M1 and owning a security-critical parser |
| C | Netty / WebFlux non-blocking | Closest to Envoy-class data planes; reactive complexity too costly at 8–10 h/week; virtual threads suffice at demo scale; Go rewrite (stretch) is the better data-plane credential |

**Picked B** by the owner. SDK still used for the mock CRM server, the scripted test agent, and
conformance tests.

### 4.2 Who issues the delegated (`act`) token (decided: gateway)
| | Approach | Trade-off |
|---|---|---|
| A | Keycloak token exchange with delegation (tech preview) | Closest to vendor products; preview feature, per-login consent screens, FGAP v2 — fragile for a headless demo |
| **B** | **Keycloak authenticates only; gateway mints delegated tokens itself (mini-STS)** | Full control of act-chain, clear design-doc story; more security-critical code owned |
| C | Okta developer tenant | Brand-relevant; black box, free-tier limits unknown |

**Picked B** by the owner. A recorded as alternative in ADR; real RFC 8693 / ID-JAG are stretch.

## 5. Design (decided parts)

### 5.1 Components
```
Agent ──MCP/HTTP + Bearer(Keycloak JWT)──▶ Gateway (single Spring Boot app, two logical planes)
                                             data plane:  /mcp endpoint
                                             control plane: /admin API (agents, tools, policies, kill switch)
                                             token service: /.well-known/jwks.json (gateway signing key)
   Keycloak (authn)  Vault dev (downstream secrets)  Postgres (registry, audit)  Ollama/HF (Prompt Guard, opt.)
   Downstream: official filesystem MCP server — stdio, spawned by the gateway as a child process
               (demo repo mounted read-only) · mock CRM MCP server — Streamable HTTP (Java, SDK)
```
One deployable for the MVP; control/data split is a package boundary, not a network one (ADR explains;
split is a stretch).

### 5.2 Identity and tokens
- **Inbound:** agent sends `Authorization: Bearer <Keycloak access token>`. Gateway validates signature
  (JWKS cache), `iss`, `exp`, and `aud` = gateway resource (RFC 8707/9728 style; gateway serves protected
  resource metadata). Tenant = Keycloak realm (MVP: one realm per tenant, two tenants in demo).
- **Who is user vs agent:** Agents are Keycloak confidential clients. The agent obtains a token for user
  Alice via authorization code flow (interactive) or, for the scripted demo, a pre-seeded flow; the token's
  `sub` = Alice, `azp` = agent client ID. Gateway maps `azp` → registered Agent (owner, tenant, status).
  Unregistered `azp` ⇒ deny. (How the demo agent obtains Alice's token headlessly is left to the builder;
  must not require weakening validation.)
- **Outbound (gateway mini-STS):** for each allowed call the gateway mints a JWT signed with its own key
  (ES256): `iss`=gateway, `sub`=user, `act`={`sub`: agent} (nested for delegation chains later),
  `aud`=downstream server ID, `scope`=tool name, `exp`=now+60 s, `jti`, `tenant`. Downstream servers that
  understand it (mock CRM) validate it via gateway JWKS and enforce `aud`/`scope`.
- **Credential isolation:** for servers needing a real credential (e.g., GitHub PAT later; filesystem needs
  none), gateway fetches from Vault per server and attaches it on forward. Never logged, never returned.
- **Kill switch:** `POST /admin/agents/{id}/revoke` ⇒ registry status=REVOKED, in-memory revocation set
  updated synchronously, active MCP sessions for that agent closed, in-flight downstream calls for that
  agent aborted. *(Builder's call:)* no `jti` deny list — minted tokens travel only gateway→downstream
  inside the single forwarded request and are never given to the agent, so there is no holder who could
  replay them; residual risk = a compromised downstream reusing a token within its 60 s TTL, stated in the
  threat model. `jti` is kept for audit correlation. Time-to-effect = revoke call returns → first denied
  call and all in-flight calls aborted (measured).

### 5.2a Downstream transports (owner decision: gateway speaks stdio too)
- **Streamable HTTP** (mock CRM): gateway is an HTTP client; minted token sent as Bearer; server validates
  via gateway JWKS.
- **stdio** (official filesystem server): gateway spawns and supervises the process (gateway image includes
  the Node runtime), speaks newline-delimited JSON-RPC over stdin/stdout, one process per tenant. No token
  is sent (the server cannot validate one): enforcement for this server is entirely at the gateway, plus
  OS-level confinement (read-only mount of the demo repo only, no credentials in the process environment).
  The threat model states this trust difference explicitly — it is the realistic enterprise case.
- Both sit behind one `DownstreamTransport` interface so the request lifecycle is transport-agnostic.

### 5.3 Request lifecycle (`POST /mcp`)
1. Authenticate (5.2). Failure ⇒ 401 with `WWW-Authenticate` per MCP auth spec.
2. Parse JSON-RPC (single message or batch per spec revision). Malformed ⇒ JSON-RPC error.
3. Method verdict table (explicit, default-deny):
   - `initialize`, `ping`, `notifications/initialized` ⇒ handled by gateway.
   - `tools/list` ⇒ fan out to downstream, namespace (`fs.read_file`, `crm.refund`), filter by Cedar
     (`ListTool` action), return.
   - `tools/call` ⇒ resolve namespace → server; Cedar decision; mint token; forward; inspect; return.
   - anything else (resources/*, prompts/*, sampling, elicitation, unknown) ⇒ denied with JSON-RPC error
     in MVP; each later opt-in is an ADR.
   - *Downstream → agent traffic (builder's call, ADR in M1):* `notifications/tools/list_changed` ⇒
     gateway re-lists and forwards one merged notification on the agent's `GET /mcp` stream;
     `notifications/progress` for an in-flight call ⇒ relayed on that call's stream; logging
     notifications ⇒ dropped (audited at debug); server-initiated requests (sampling, elicitation,
     roots) ⇒ refused with a JSON-RPC error back to the downstream, audited. `DELETE /mcp` ⇒ gateway
     tears down all mapped downstream sessions.
4. Session: gateway issues its own `Mcp-Session-Id` to the agent and maps it to per-downstream sessions.
5. Responses: JSON or SSE relayed. Result inspection operates on the complete `tools/call` result; results
   above a configured cap (default 1 MiB) are blocked, not buffered unbounded.
6. Audit is **write-ahead** (owner decision): the decision record is committed to Postgres *before* the
   call is forwarded; the outcome (result status, inspector verdict, latency) is appended after. Write
   failure ⇒ call not forwarded. Denied calls are also recorded before the error is returned.

### 5.4 Policy (Cedar)
- Entities: `Tenant`, `User` (in Tenant), `Agent` (owner: User, in Tenant), `Tool` (server, riskTier),
  `Resource` where needed. Actions: `CallTool`, `ListTool`.
- Principal = Agent; user carried as `context.onBehalfOf` (+ act-chain), so policies read
  "agent A may call `fs.read_file` on behalf of users in group G when `context.args.path` like `/repo/*`".
  (Representation of delegation is an ADR; this is the starting proposal.)
- Policies + schema as versioned files in repo, loaded at startup and hot-reloaded via admin API; every
  decision records matched policy IDs and the policy-set version.
- Demo policies: repo-path-only reads; no outbound HTTP tool for Alice's coding agent; same agent allowed
  for Alice, denied for Bob; refund ≤ $200 allow, > $200 deny with reason (approval flow is stretch).

### 5.5 Failure modes (fail-closed by default)
Keycloak JWKS unreachable ⇒ use cached keys until expiry, then deny. PDP error ⇒ deny. Vault error ⇒ deny.
Downstream timeout ⇒ error to agent, audited. Stdio child process crash ⇒ in-flight calls fail, process
restarted with backoff, audited. Inspector timeout/error ⇒ per tool `riskTier`: high ⇒ block,
low ⇒ allow + flag (configurable). Audit sink down ⇒ fail-closed.

### 5.6 Audit
Write-ahead, two rows per allowed call (`DECISION` then `OUTCOME`, linked by call ID); one row per
denial. Postgres, append-only: ts, tenant, user, agent, act-chain, tool, args SHA-256, decision, policy IDs,
policy version, inspector verdict, latency, `prev_hash`, `hash` (hash chain per tenant, serialised per tenant by a row lock on the chain head). Verification CLI.
The synchronous write is on the hot path: benchmarks report PDP latency and end-to-end latency (incl. the
audit write) separately.
OpenSearch is optional/stretch.

### 5.7 Guardrail hook
`ContentInspector { Verdict inspect(ToolCall call, ToolResult result) }` → PASS / FLAG / BLOCK.
Implementations: `NoopInspector` (default), `PromptGuardInspector` (local model server over HTTP). Model
Armor / Prompt Shields adapters are stretch.

### 5.8 Observability
Micrometer → Prometheus (decision latency histogram, decisions by outcome); OpenTelemetry traces per call.

## 6. Milestones (from brief; to be refined in the plan)
M0 scaffold + compose (Keycloak, Vault, Postgres, fs server, mock CRM) + ADR template ·
M1 transparent MCP proxy with namespacing (no auth), two downstream transports: Streamable HTTP and stdio · M2 inbound OAuth + agent registry ·
M3 Cedar PDP, filtered listing, context policies, property tests · M4 mini-STS + Vault credential
isolation · M5 audit chain + kill switch timing · M6 ContentInspector + README-injection demo ·
M7 threat model, design doc, k6 benchmarks, video, blog. Stretch: HITL approval, A2A nested `act`,
RFC 8693 / ID-JAG, Keycloak delegation, EKS/Terraform, Go data plane, admin UI, shadow-agent discovery.

## 7. Left to the builder
Package layout; Gradle module split; JWT library (e.g., Nimbus JOSE+JWT); exact Cedar schema text;
k6 scenario design; how the scripted agent obtains user tokens headlessly (without weakening validation);
README/demo script wording.
