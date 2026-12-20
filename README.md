# Agent Gateway

AI agents call tools over MCP with whatever credentials they were handed, and nobody can later say which
agent, acting for which user, was allowed to call which tool on which resource. Agent Gateway sits in front
of the agents' MCP tool calls and answers that on every call: identity, policy decision, a gateway-minted
scoped token, forward, inspect the result, audit, plus an instant kill switch.

**Status: M1 in progress** (transparent MCP proxy; no auth yet). See `docs/adr/` for design decisions and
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

## Build

```
./gradlew build
```

Requires JDK 21 (Node 22 is needed from the stdio end-to-end tests onward).
