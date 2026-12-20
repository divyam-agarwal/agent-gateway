# Agent Gateway

AI agents call tools over MCP with whatever credentials they were handed, and nobody can later say which
agent, acting for which user, was allowed to call which tool on which resource. Agent Gateway sits in front
of the agents' MCP tool calls and answers that on every call: identity, policy decision, a gateway-minted
scoped token, forward, inspect the result, audit, plus an instant kill switch.

**Status: M1 complete** (transparent MCP proxy; no auth yet). See `docs/adr/` for design decisions and
`docs/superpowers/specs/` for the full design.

## Architecture

```
Agent ──MCP/HTTP + Bearer(Keycloak JWT)──▶ Gateway (single Spring Boot app, two logical planes)
                                             data plane:  /mcp endpoint
                                             control plane: /admin API (agents, tools, policies, kill switch)
                                             token service: /.well-known/jwks.json (gateway signing key)
   Keycloak (authn)  Vault dev (downstream secrets)  Postgres (registry, audit)  Ollama/HF (Prompt Guard, opt.)
   Downstream: official filesystem MCP server — stdio, spawned by the gateway as a child process
               (demo repo mounted read-only) · mock CRM MCP server — Streamable HTTP (Java, SDK)
```

Target architecture; components arrive milestone by milestone.

## Quickstart (M1)

> **Warning: M1 has no authentication.** Anyone who can reach the gateway's port can call every
> tool of every downstream server. `docker-compose.yml` therefore publishes it on `127.0.0.1` only;
> keep it that way and do not expose it on a network until inbound auth lands (M2).

Prerequisites: Docker (with Compose). The images build their own jars, so nothing needs to be
built on the host. (JDK 21 and, for the stdio end-to-end test, Node 22 are only needed to run
`./gradlew build` on the host.)

```
docker compose up --build -d
```

This starts the gateway on `http://localhost:8080/mcp` with two downstream servers:

- `fs` — the official filesystem MCP server (`@modelcontextprotocol/server-filesystem@2.5.0`, stdio,
  a child process of the gateway) serving `demo/workspace`, mounted read-only at `/workspace`;
- `crm` — the mock CRM MCP server (Streamable HTTP, `http://mock-crm:8081/mcp`, not published).

Their tools are offered as `fs.<tool>` and `crm.<tool>`. Try it with curl:

```
curl -si -X POST localhost:8080/mcp \
  -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"curl","version":"0"}}}'
# copy the Mcp-Session-Id response header, then:
SID=<session id>
H=(-H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream'
   -H "Mcp-Session-Id: $SID" -H 'MCP-Protocol-Version: 2025-11-25')
curl -s -X POST localhost:8080/mcp "${H[@]}" -d '{"jsonrpc":"2.0","method":"notifications/initialized"}'
curl -s -X POST localhost:8080/mcp "${H[@]}" -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
curl -s -X POST localhost:8080/mcp "${H[@]}" \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"fs.read_text_file","arguments":{"path":"/workspace/src/hello.txt"}}}'
curl -s -X POST localhost:8080/mcp "${H[@]}" \
  -d '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"crm.get_deal","arguments":{"dealId":"D-100"}}}'
```

To use an MCP client instead, point it at the Streamable HTTP URL `http://localhost:8080/mcp`
(no authentication). Only `tools/*` and `ping` are served; `resources/*`, `prompts/*` and every
other method are refused with `-32601` (ADR-0003).

Stop the stack with `docker compose down`.

If your network intercepts TLS, the image builds' npm and Maven downloads need your proxy's CA
bundle: pass it as the optional build secret `extra_ca_certs` (for example via a `build.secrets`
entry in a local compose override file). It is used for those downloads only and is not stored in
an image.

## Build

```
./gradlew build
```

Requires JDK 21. The end-to-end test (`EndToEndTest`: the official MCP Java SDK client against the
gateway, with the real filesystem server and the mock CRM behind it) also needs Node 22 and npm; it
installs the pinned filesystem server into `gateway/build/e2e-node` and is skipped where Node is
absent.
