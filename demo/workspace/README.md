# Demo workspace

A small fixture project that the gateway's `fs` downstream (the official filesystem MCP server)
serves read-only at `/workspace`. Agents reach it only through the gateway, as `fs.*` tools.

- `src/hello.txt` — a one-line text file used by the end-to-end test and the quickstart.
