# Changelog

## Unreleased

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
- No authentication (arrives in M2): anyone who can reach the port can call every tool.
- Unauthenticated session exhaustion is possible: anyone can `initialize` up to the live-session cap
  (10 000 sessions, idle sessions expire after 30 minutes) and so deny service to others.
- `notifications/cancelled` from agents is accepted but not forwarded to downstreams (M5).
- `resources/*` and `prompts/*` are denied by design; only tools are proxied.
- `tools/list_changed` is relayed from stdio downstreams only (plus notifications interleaved on a
  POST SSE response): the gateway does not open the `GET` listening stream that Streamable HTTP
  servers use for request-independent notifications (ADR-0003).
- One downstream session per server is shared by all agents, deviating from spec §5.3.4 (per-agent
  mapping, torn down on `DELETE`). It becomes a cross-principal channel once M2 adds tenants and
  users, and will be designed in M2 with per-tenant stdio processes (ADR-0003).

### M0 – Scaffold
- Gradle 9.9.4 wrapper, Kotlin DSL multi-module build (`gateway`, `mock-crm`), Java 21 toolchain.
- Spring Boot 4.2.1 gateway application with virtual threads and a health endpoint.
- GitHub Actions CI running `./gradlew build`.
- ADR-0001 (thin MCP wire layer) and ADR-0002 (gateway-minted delegated tokens).
