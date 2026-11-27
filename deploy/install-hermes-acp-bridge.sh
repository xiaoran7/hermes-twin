#!/usr/bin/env bash
# Idempotent, atomic installer for the Hermes AgentHub ACP plugin bridge.
#
# Installs runtime files into:
#   ${AGENTHUB_PLUGINS_DIR:-$HOME/.agenthub/plugins}/installed/hermes/
# Atomically upserts the InstalledPluginRecord into:
#   ${AGENTHUB_PLUGINS_DIR:-$HOME/.agenthub/plugins}/state.json
# Generates and verifies SHA256SUMS, then validates `agenthub/probe`.

set -euo pipefail

STRICT_PROBE=0
for arg in "$@"; do
  case "$arg" in
    --strict-probe)
      STRICT_PROBE=1
      ;;
    -h|--help)
      cat <<'EOF'
Usage: install-hermes-acp-bridge.sh [--strict-probe]

Environment variables:
  AGENTHUB_PLUGINS_DIR   Override AgentHub plugins root (default: $HOME/.agenthub/plugins)
  HERMES_ACP_BIN         Optional explicit hermes-acp binary path for probe check
  HERMES_GATEWAY_URL     Optional Hermes Gateway URL (default: http://127.0.0.1:8642)
EOF
      exit 0
      ;;
    *)
      echo "ERROR: Unknown argument: $arg" >&2
      exit 2
      ;;
  esac
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SRC_DIR="$(cd "$SCRIPT_DIR/../cloud/hermes-acp-bridge" && pwd)"

if [ -n "${AGENTHUB_PLUGINS_DIR:-}" ]; then
  PLUGINS_ROOT="$AGENTHUB_PLUGINS_DIR"
elif [ -n "${HOME:-}" ]; then
  PLUGINS_ROOT="$HOME/.agenthub/plugins"
else
  echo "ERROR: Neither AGENTHUB_PLUGINS_DIR nor HOME is set." >&2
  exit 1
fi

INSTALLED_DIR="$PLUGINS_ROOT/installed"
TARGET_DIR="$INSTALLED_DIR/hermes"
STATE_FILE="$PLUGINS_ROOT/state.json"

if ! command -v node >/dev/null 2>&1; then
  echo "ERROR: node (>= 22) is required to run hermes-acp-bridge." >&2
  exit 1
fi

NODE_MAJOR="$(node -p 'process.versions.node.split(".")[0]' 2>/dev/null || true)"
if [[ ! "$NODE_MAJOR" =~ ^[0-9]+$ ]] || [ "$NODE_MAJOR" -lt 22 ]; then
  echo "ERROR: Node.js >= 22 is required (found $(node -v 2>/dev/null || echo unknown))." >&2
  exit 1
fi

RUNTIME_FILES=(
  "manifest.json"
  "package.json"
  "index.mjs"
  "hermes_api.mjs"
  "acp_binary.mjs"
  "acp_proxy.mjs"
  "acp_session_meta.mjs"
  "history_mapper.mjs"
  "README.md"
)

for f in "${RUNTIME_FILES[@]}"; do
  if [ ! -f "$SRC_DIR/$f" ]; then
    echo "ERROR: Missing source file: $SRC_DIR/$f" >&2
    exit 1
  fi
done

mkdir -p "$INSTALLED_DIR"

STAGE_DIR="$(mktemp -d "$INSTALLED_DIR/.hermes.stage.XXXXXX")"
BACKUP_DIR=""
cleanup() {
  if [ -n "${STAGE_DIR:-}" ] && [ -d "$STAGE_DIR" ]; then
    rm -rf "$STAGE_DIR"
  fi
  if [ -n "${BACKUP_DIR:-}" ] && [ -d "$BACKUP_DIR" ]; then
    rm -rf "$BACKUP_DIR"
  fi
}
trap cleanup EXIT

for f in "${RUNTIME_FILES[@]}"; do
  cp -f "$SRC_DIR/$f" "$STAGE_DIR/$f"
done

chmod 0755 "$STAGE_DIR/index.mjs"
chmod 0644 \
  "$STAGE_DIR/manifest.json" \
  "$STAGE_DIR/package.json" \
  "$STAGE_DIR/hermes_api.mjs" \
  "$STAGE_DIR/acp_binary.mjs" \
  "$STAGE_DIR/acp_proxy.mjs" \
  "$STAGE_DIR/acp_session_meta.mjs" \
  "$STAGE_DIR/history_mapper.mjs" \
  "$STAGE_DIR/README.md"

# Generate and verify deterministic SHA-256 checksums inside the staging directory.
CHECKSUM_FILE="$STAGE_DIR/SHA256SUMS"
rm -f "$CHECKSUM_FILE"

if command -v sha256sum >/dev/null 2>&1; then
  (cd "$STAGE_DIR" && sha256sum "${RUNTIME_FILES[@]}" > SHA256SUMS)
  (cd "$STAGE_DIR" && sha256sum -c SHA256SUMS >/dev/null)
elif command -v shasum >/dev/null 2>&1; then
  (cd "$STAGE_DIR" && shasum -a 256 "${RUNTIME_FILES[@]}" > SHA256SUMS)
  (cd "$STAGE_DIR" && shasum -a 256 -c SHA256SUMS >/dev/null)
else
  (cd "$STAGE_DIR" && node -e '
    const { createHash } = require("node:crypto");
    const fs = require("node:fs");
    const files = process.argv.slice(1);
    const lines = files.map((file) => {
      const hash = createHash("sha256").update(fs.readFileSync(file)).digest("hex");
      return `${hash}  ${file}`;
    });
    fs.writeFileSync("SHA256SUMS", lines.join("\n") + "\n", "utf8");
    const recorded = fs.readFileSync("SHA256SUMS", "utf8").trim().split(/\r?\n/);
    if (recorded.length !== files.length) {
      console.error("ERROR: SHA256SUMS entry count mismatch");
      process.exit(1);
    }
    for (const entry of recorded) {
      const match = entry.match(/^([0-9a-f]{64}) [ *](.+)$/);
      if (!match) {
        console.error("ERROR: Malformed SHA256SUMS line:", entry);
        process.exit(1);
      }
      const [, expected, file] = match;
      const actual = createHash("sha256").update(fs.readFileSync(file)).digest("hex");
      if (actual !== expected) {
        console.error(`ERROR: SHA256 mismatch for ${file}: expected ${expected}, got ${actual}`);
        process.exit(1);
      }
    }
  ' "${RUNTIME_FILES[@]}")
fi

chmod 0644 "$CHECKSUM_FILE"

# Verify live JSON-RPC `agenthub/probe` against the staged plugin with a 10s timeout
# and captured stderr (avoids `head -n 1` SIGPIPE under `pipefail`).
PROBE_SUMMARY="$(node -e '
  const { spawn } = require("node:child_process");
  const path = require("node:path");
  const stageDir = process.argv[1];
  const strict = process.argv[2] === "1";
  const timeoutMs = 10_000;

  const child = spawn(process.execPath, [path.join(stageDir, "index.mjs")], {
    cwd: stageDir,
    stdio: ["pipe", "pipe", "pipe"],
    env: process.env,
    windowsHide: true,
  });

  let stdoutBuf = "";
  let stderrBuf = "";
  let firstLine = null;
  let settled = false;

  const fail = (code, message) => {
    if (settled) return;
    settled = true;
    clearTimeout(timer);
    try { child.kill("SIGKILL"); } catch {}
    console.error(message);
    if (stderrBuf.trim()) {
      console.error("Bridge stderr:\n" + stderrBuf.trim());
    }
    process.exit(code);
  };

  const timer = setTimeout(() => {
    fail(1, `ERROR: agenthub/probe timed out after ${timeoutMs}ms`);
  }, timeoutMs);

  child.stdout.setEncoding("utf8");
  child.stdout.on("data", (chunk) => {
    stdoutBuf += chunk;
    if (firstLine === null) {
      const nl = stdoutBuf.indexOf("\n");
      if (nl !== -1) {
        firstLine = stdoutBuf.slice(0, nl).replace(/\r$/, "").trim();
      }
    }
  });

  child.stderr.setEncoding("utf8");
  child.stderr.on("data", (chunk) => {
    if (stderrBuf.length < 8192) {
      stderrBuf += chunk;
    }
  });

  child.on("error", (err) => {
    fail(1, `ERROR: failed to spawn bridge for probe: ${err.message}`);
  });

  child.on("close", (code, signal) => {
    if (settled) return;
    clearTimeout(timer);
    if (firstLine === null && stdoutBuf.trim()) {
      firstLine = stdoutBuf.trim().split(/\r?\n/)[0].trim();
    }
    if (!firstLine) {
      fail(1, `ERROR: agenthub/probe returned empty response (exit=${code}, signal=${signal})`);
      return;
    }
    let msg;
    try {
      msg = JSON.parse(firstLine);
    } catch (err) {
      fail(1, `ERROR: agenthub/probe returned invalid JSON: ${err.message}`);
      return;
    }
    if (msg.jsonrpc !== "2.0" || msg.id !== 1 || !msg.result || typeof msg.result !== "object") {
      fail(1, `ERROR: Invalid JSON-RPC probe response: ${firstLine}`);
      return;
    }
    const r = msg.result;
    if (typeof r.available !== "boolean") {
      fail(1, `ERROR: Probe result missing boolean available field: ${firstLine}`);
      return;
    }
    if (!("binary_path" in r) || !("version" in r) || !("error" in r)) {
      fail(1, `ERROR: Probe result missing required keys: ${firstLine}`);
      return;
    }
    if (strict && !r.available) {
      fail(2, `ERROR: Strict probe failed: ${r.error || "hermes-acp unavailable"}`);
      return;
    }
    settled = true;
    process.stdout.write(JSON.stringify(r) + "\n");
  });

  child.stdin.write(JSON.stringify({ jsonrpc: "2.0", id: 1, method: "agenthub/probe", params: {} }) + "\n");
  child.stdin.end();
' "$STAGE_DIR" "$STRICT_PROBE")"

# Atomically swap staged directory into TARGET_DIR with rollback on move failure.
if [ -e "$TARGET_DIR" ]; then
  BACKUP_DIR="$(mktemp -d "$INSTALLED_DIR/.hermes.backup.XXXXXX")"
  mv "$TARGET_DIR" "$BACKUP_DIR/hermes"
  if ! mv "$STAGE_DIR" "$TARGET_DIR"; then
    mv "$BACKUP_DIR/hermes" "$TARGET_DIR" || true
    echo "ERROR: Failed to replace $TARGET_DIR; restored previous installation." >&2
    exit 1
  fi
  STAGE_DIR=""
  rm -rf "$BACKUP_DIR"
  BACKUP_DIR=""
else
  mv "$STAGE_DIR" "$TARGET_DIR"
  STAGE_DIR=""
fi

# Atomically upsert InstalledPluginRecord into $PLUGINS_ROOT/state.json preserving existing plugins.
node -e '
  const fs = require("node:fs");
  const path = require("node:path");

  const stateFile = process.argv[1];
  const targetDir = process.argv[2];
  const manifestPath = path.join(targetDir, "manifest.json");
  const manifest = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
  const nowIso = new Date().toISOString();

  let state = { schema_version: 1, plugins: {} };
  if (fs.existsSync(stateFile)) {
    const raw = fs.readFileSync(stateFile, "utf8").trim();
    if (raw.length > 0) {
      const parsed = JSON.parse(raw);
      if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
        throw new Error(`Existing ${stateFile} is not a JSON object`);
      }
      state = parsed;
    }
  }

  let existingRecord = null;
  if (Array.isArray(state.plugins)) {
    existingRecord = state.plugins.find((p) => p && p.id === manifest.id) ?? null;
  } else if (state.plugins && typeof state.plugins === "object") {
    existingRecord = state.plugins[manifest.id] ?? null;
  }

  const record = {
    id: manifest.id,
    version: manifest.version,
    enabled: existingRecord?.enabled ?? true,
    install_dir: targetDir,
    installed_at: existingRecord?.installed_at ?? nowIso,
    updated_at: nowIso,
    source: existingRecord?.source ?? "local",
    manifest,
  };

  if (state.schema_version === undefined) {
    state.schema_version = 1;
  }
  if (Array.isArray(state.plugins)) {
    const idx = state.plugins.findIndex((p) => p && p.id === manifest.id);
    if (idx >= 0) {
      state.plugins[idx] = record;
    } else {
      state.plugins.push(record);
    }
  } else {
    if (!state.plugins || typeof state.plugins !== "object") {
      state.plugins = {};
    }
    state.plugins[manifest.id] = record;
  }

  const tmpFile = `${stateFile}.tmp.${process.pid}.${Date.now()}`;
  try {
    fs.writeFileSync(tmpFile, JSON.stringify(state, null, 2) + "\n", { encoding: "utf8", mode: 0o644 });
    fs.renameSync(tmpFile, stateFile);
  } catch (err) {
    try { fs.unlinkSync(tmpFile); } catch {}
    throw err;
  }
' "$STATE_FILE" "$TARGET_DIR"

chmod 0644 "$STATE_FILE"

echo "Installed hermes-acp-bridge -> $TARGET_DIR"
echo "Updated plugin state: $STATE_FILE"
echo "Checksums verified: $TARGET_DIR/SHA256SUMS"
echo "agenthub/probe result: $PROBE_SUMMARY"
