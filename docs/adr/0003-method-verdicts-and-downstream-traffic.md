# ADR-0003: Explicit verdicts for agent methods and for downstream→agent traffic

- Status: Accepted
- Date: 2026-12-20

## Context

The gateway sits between agents and downstream MCP servers. MCP traffic flows both ways: agents send
requests and notifications to the gateway, and downstream servers send notifications (progress,
logging, list changes) and even requests (sampling, elicitation, roots) back toward the client side.
Anything the gateway passes through unexamined is a path around policy. Design §5.3 makes the
agent→gateway direction default-deny and leaves the downstream→agent direction to this ADR.

Two downstream capabilities are particularly dangerous to relay:

- `sampling/createMessage` lets a server make the agent's **model** generate text with a prompt the
  server chooses — a prompt-injection channel with the agent's own model and context behind it.
- `elicitation/create` lets a server put questions to the agent's **user** — a phishing channel that
  appears to come from the agent the user trusts.

A downstream is not trusted with either (threat model: compromised or malicious tool server).

## Decision

Every message in both directions has an explicit verdict. Matching is exact and case-sensitive;
anything not listed is refused.

### Agent → gateway (`MethodVerdicts`)

| Message | Verdict |
|---|---|
| `initialize` request | Handled by the gateway (new session, our protocol version and capabilities). |
| `ping` request | Handled by the gateway (empty result). |
| `tools/list` request | Answered from the gateway's namespaced catalog (ADR-0004). |
| `tools/call` request | Resolved to one downstream tool and forwarded. Only `name` (rewritten to the downstream's own name), `arguments` and `_meta` are forwarded; every other params field is dropped. `_meta.progressToken` is never forwarded (see progress below). |
| `notifications/initialized` | Accepted (202). |
| `notifications/cancelled` | Accepted (202) but **not yet forwarded** to the downstream: forwarding cancellation needs the agent-id→wire-id mapping per session and belongs with the M5 kill-switch work. The call runs to completion or timeout. |
| Any other request (`resources/*`, `prompts/*`, `completion/*`, `logging/setLevel`, unknown, other casing) | `-32601` "Method not permitted by gateway"; never forwarded. |
| Any other notification | HTTP 400 with `-32601`; never forwarded. |
| Responses / error responses | HTTP 400 with `-32600`: the gateway sends agents no requests, so there is nothing to answer. |

### Downstream → agent (`DownstreamClient`, `AgentEventStreams`, `McpEndpointController`)

| Message from a downstream | Verdict |
|---|---|
| Any request (`sampling/createMessage`, `elicitation/create`, `roots/list`, `ping`, anything) | Refused to the downstream with `-32601` "Not permitted by gateway" under the server's own id; logged at INFO with the (escaped, length-capped) method. Never reaches an agent. The gateway's `initialize` declares no client capabilities, so a compliant server sends none of these. |
| `notifications/progress` | Relayed only for an in-flight `tools/call` whose agent asked for progress (string or integer `_meta.progressToken`, and `Accept` includes `text/event-stream`). The downstream is given a fresh gateway-generated token (`gw-<uuid>`); progress carrying it is relayed with the agent's own token and only `progress` (must be a number), `total` (number) and `message` (string ≤ 1024 chars) — other fields are dropped. Unknown tokens, progress after the call returned, and progress beyond 1000 events per call are dropped. |
| `notifications/tools/list_changed` | Coalesced across all downstreams within 250 ms; the gateway re-lists the changed servers' tools, then sends one `notifications/tools/list_changed` to every agent's `GET /mcp` stream. The gateway also does this after every successful re-handshake of a downstream (a restarted server may have different tools). **Received only from stdio downstreams, and from Streamable HTTP downstreams only when interleaved on a `POST` SSE response**: see Known limitations. |
| `notifications/message` (logging) | Dropped; logged at DEBUG without its content. |
| Any other notification (`resources/list_changed`, `cancelled`, unknown) | Dropped; logged at DEBUG. |
| Responses | Matched to the gateway's own pending request by wire id (transport); unmatched ones are dropped. |

### Delivery to agents

- `POST /mcp` with a progress-relayed `tools/call` is answered as `text/event-stream`: progress
  events, then the response, then the stream closes. Every other POST is answered as JSON.
- `GET /mcp` opens the session's notification stream. It needs `Accept: text/event-stream` (else 405)
  and a live session (400 without, 404 unknown). A session has exactly one stream, and **reconnect =
  replace**: a new GET completes the session's existing stream and takes its place, in one atomic
  swap, so concurrent GETs and broadcasts never leave a session with two live streams, or with none
  after a successful GET. A dead connection is only detected on a write, which can take minutes for a
  half-open one, so refusing a second GET would lock a reconnecting agent out of its notifications for
  that long. The session id is the only credential either way; consequently two clients sharing one
  session steal each other's stream (the most recent GET wins). The stream has no timeout; it ends
  with its session (DELETE, idle expiry), when replaced, or when the connection completes or fails. A
  keepalive comment every 30 s detects vanished agents and frees their resources.
- Events are `event: message` plus one `data:` line holding the JSON-RPC message as written by the
  strict codec — single-line JSON, so neither agent nor downstream text can add SSE fields or events.
- Delivery never blocks a transport thread: progress goes into a per-call buffer (256 waiting events;
  more are dropped while the agent is slow), notifications into a per-stream outbox (32) with its own
  writer thread. A stream whose write fails is removed without affecting the others.

## Alternatives considered

| Option | Why not |
|---|---|
| Relay sampling/elicitation to the agent | A downstream could drive the agent's model or user with no policy decision in between (see Context). |
| Answer server requests with a fabricated result (e.g. empty roots list) | Fail-closed: a refusal is honest and lets a well-written server degrade; a fake answer is a gateway-invented fact. |
| Forward the agent's progress token downstream | Agent-chosen values would reach the downstream, and the gateway could not tell which call a progress notification belongs to: two agents may pick the same token for the same server. |
| Relay every `list_changed` as it comes | A downstream could flood agents; and the agent's re-list could race the gateway's own catalog refresh and see stale tools. |
| Allow several GET streams per session (MCP permits it) | More state per unauthenticated session for no M1 benefit. |
| Refuse a second GET (409) while a stream exists | A reconnect after a network blip would fail until the old connection's death is noticed on a write (minutes for half-open TCP); reference clients give up after a few retries, losing `list_changed` for the session's lifetime. |

## Security consequences

- No downstream can reach an agent's model, user or file roots through the gateway.
- What a downstream can send an agent is limited to tool results (inspected later, §5.3.5), sanitized
  progress for calls it was asked to report on, and a bare `list_changed` the gateway itself issues.
  Progress volume and memory per call are bounded.
- Agent-chosen ids and progress tokens never reach a downstream; downstream tokens never reach agents.
- Log lines contain no downstream-controlled control characters and no logging-notification payloads.

## Known limitations (M1)

- **HTTP `list_changed` is not relayed from a listening stream.** Streamable HTTP servers send
  request-independent notifications on a `GET` listening stream, which the gateway does not open in
  M1. `list_changed` relay is therefore stdio-only, plus any notification a server interleaves on the
  SSE response of a `POST`. A change to an HTTP server's tools reaches agents only through the next
  re-handshake of that server; it is not pushed when it happens.
- **One downstream session per server, shared by all agents** (`DownstreamRegistry`). This deviates
  from spec §5.3.4, which maps each agent session to its own downstream sessions and tears them down
  on `DELETE`. With a single trust domain and no authentication (M1) this was harmless; since M2 added
  tenants and users it is a cross-principal channel (server-side session state is visible to every
  caller, across tenants). It remains so **until M2.5**, which designs per-principal downstream
  sessions together with per-tenant stdio processes.

## Opting in later

Relaying any refused message is a new ADR. It must name the Cedar action that authorizes it (per
agent, user and server), state how the user is shown which server is asking (elicitation), how the
request is audited write-ahead (M5), and how the gateway declares the capability to the downstream
only for sessions where policy allows it. Forwarding `notifications/cancelled` arrives with the M5 kill
switch.

## Status

Accepted; implemented in M1 (`MethodVerdicts`, `DownstreamClient`, `AgentEventStreams`,
`McpEndpointController`).
