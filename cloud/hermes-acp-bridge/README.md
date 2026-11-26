# Hermes ACP Bridge for AgentHub

Zero-dependency Node.js (`>= 22`, ESM) ACP plugin bridging **Hermes Agent** (`hermes-acp` + Hermes Gateway HTTP API) into **AgentHub v2.8.9** (`crates/runner/src/plugins/`).

## Architecture

- **`manifest.json`**: AgentHub v1 plugin manifest declaring plugin id `hermes`, full ACP capabilities (`discover`, `launch`, `resume`, `models`, `history`, `approvals`), and Node runtime entrypoint.
- **`index.mjs`**: NDJSON JSON-RPC 2.0 dispatcher over stdio. Reserves `stdout` strictly for JSON-RPC frames; logs exclusively to `stderr`. Handles graceful shutdown on stdin EOF, `SIGINT`, and `SIGTERM`.
- **`hermes_api.mjs`**: HTTP client for Hermes Gateway (`GET /health`, `/api/sessions`, `/api/sessions/{id}/messages`, `/api/model/options`, `/v1/models`) with optional Dashboard fallback URL, optional Bearer auth, 5s timeout, and `hermes:` session prefix stripping.
- **`acp_proxy.mjs`**: Lazy `child_process.spawn` wrapper around `hermes-acp` (or `hermes acp`). Transparently proxies all standard ACP methods (`initialize`, `new_session`, `load_session`, `resume_session`, `fork_session`, `list_sessions`, `prompt`, `cancel`, `set_session_model`, `set_session_mode`, `set_config_option`) plus bidirectional notifications and server-initiated permission requests with exact JSON-RPC `id` correlation.
- **`history_mapper.mjs`**: Normalizes Hermes persisted transcripts (user turns, assistant text, `reasoning`/`reasoning_content`/`thinking`, and matched `tool_calls` + `tool` results) into AgentHub items (`userMessage`, `agentMessage`, `thinking`, `commandExecution`), bounding oversized tool outputs for mobile/web performance.

## Supported JSON-RPC Methods

| Method | Handled By | Response Shape |
|---|---|---|
| `agenthub/probe` | Bridge (`hermes_api` + binary resolver) | `{available, binary_path, version, error}` |
| `agenthub/discover` | Bridge (`GET /api/sessions`) | `{sessions: [{id, title?, cwd, updated_at?, status, resumable, model?}]}` |
| `agenthub/models` | Bridge (`GET /api/model/options` -> fallback `/v1/models`) | `{models: [{id, name, display_name, provider?}]}` |
| `agenthub/history` | Bridge (`GET /api/sessions/{id}/messages` + `history_mapper`) | `{items: [{type, text, ...}]}` |
| All standard ACP RPCs | Lazily-spawned `hermes-acp` child process | Transparently proxied |

## Environment Variables

| Variable | Default | Purpose |
|---|---|---|
| `HERMES_GATEWAY_URL` | `http://127.0.0.1:8642` | Primary Hermes Gateway HTTP base URL |
| `HERMES_DASHBOARD_URL` | _(empty)_ | Optional fallback Hermes Dashboard URL (e.g. `http://127.0.0.1:9119`) |
| `HERMES_API_KEY` | _(empty)_ | Optional Bearer token for Hermes API (falls back to `API_SERVER_KEY`) |
| `HERMES_API_TIMEOUT_MS` | `5000` | Per-request HTTP timeout in milliseconds |
| `HERMES_ACP_BIN` | _(auto)_ | Explicit binary path/command (otherwise resolves `hermes-acp`, `/usr/local/bin/hermes-acp`, or `hermes acp`) |
| `HERMES_ACP_ARGS` | _(empty)_ | Extra arguments passed to `HERMES_ACP_BIN` (JSON array or whitespace-separated) |
| `HERMES_DEFAULT_CWD` | `process.cwd()` | Fallback `cwd` when a Hermes session row has no recorded workspace path |
| `HERMES_HISTORY_MAX_TOOL_CHARS` | `4096` | Maximum characters retained per tool output in `agenthub/history` |
| `HERMES_PROBE_REQUIRE_GATEWAY` | `false` | Set to `1`/`true` to fail `agenthub/probe` when gateway `/health` is unreachable |

## Installation

```bash
bash deploy/install-hermes-acp-bridge.sh
```

Installs into `${AGENTHUB_PLUGINS_DIR:-$HOME/.agenthub/plugins}/installed/hermes/`, atomically upserts `${AGENTHUB_PLUGINS_DIR:-$HOME/.agenthub/plugins}/state.json`, generates and verifies `SHA256SUMS`, and runs a live `agenthub/probe` smoke check. Pass `--strict-probe` to require `available === true` during installation.

## Verification

```bash
cd cloud/hermes-acp-bridge
node --test
```

Manual `agenthub/probe` check:

```bash
printf '{"jsonrpc":"2.0","id":1,"method":"agenthub/probe","params":{}}\n' | node index.mjs
```
