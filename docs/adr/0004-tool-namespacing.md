# ADR-0004: Tool namespacing as `<serverId>.<tool>`, resolved on the first dot

- Status: Accepted
- Date: 2026-12-20

## Context

The gateway aggregates several downstream MCP servers behind one endpoint. Two servers may offer tools
with the same name, and later milestones key authorization (Cedar policies, audit, token scopes) on the
tool name the agent calls. The name an agent sends must therefore identify exactly one
(server, tool) pair, and that mapping must not be steerable by a downstream server or an agent.

MCP allows dots in tool names (e.g. `files.read`), so a tool name alone cannot carry a separator the
downstream does not also use.

## Decision

- Each configured downstream has an id matching `^[a-z][a-z0-9-]{0,31}$` — lowercase, no dots.
  Invalid or duplicate ids fail application startup.
- The gateway offers each downstream tool as `serverId + "." + downstreamToolName`, every other field
  of the tool (description, `inputSchema`, annotations) unchanged.
- An incoming name is resolved by splitting on the **first** dot: `fs.files.read` ⇒ server `fs`, tool
  `files.read`. It resolves only if that server is currently in the catalog with that tool; anything
  else (no dot, empty server or tool part, unknown server or tool) does not resolve.
- Downstream tools without a non-empty string `name` are dropped; if a server lists a name twice, the
  first definition is kept. Both are logged.
- The catalog is an immutable snapshot replaced atomically on refresh; an unavailable server, or one
  whose `tools/list` fails, contributes no tools.

## Alternatives considered

| Option | Why not |
|---|---|
| Separator other than `.` (e.g. `__`, `/`) | Downstream names can contain any of them too; the guarantee comes from forbidding the separator in server ids, not from its choice. `.` reads naturally (`crm.refund`). |
| Split on the last dot | Breaks tools whose own names contain dots (`fs.files.read` ⇒ server `fs.files`). |
| Allow dots in server ids | `a.b` + tool `c` and `a` + tool `b.c` would both be `a.b.c`: two tools, one name. A policy permitting one would silently permit the other — a tool-name-collision policy bypass. |
| No namespacing; reject collisions | A downstream could shadow another's tool just by adding one with the same name, and the set of names an agent sees would depend on server load order. |

## Security consequences

- A namespaced name maps to at most one (server, tool) pair, so policies, audit records and minted
  token scopes written against a name cannot be reached through a different tool (threat model:
  tool-name collision / shadowing).
- A downstream cannot claim another server's namespace: the prefix comes from gateway configuration,
  never from the downstream's `tools/list` response.
- Resolution is against the gateway's own catalog: a call to a tool the downstream never listed, or to
  an unavailable server, does not resolve and is never forwarded.
- Duplicate names within one server resolve deterministically (first wins) instead of depending on
  which definition a later lookup happens to find.

## Status

Accepted; implemented in M1 (`DownstreamProperties`, `ToolCatalog`). Policy (M3) keys on these names.
