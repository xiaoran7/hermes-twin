import test from "node:test";
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { createNdjsonLineParser } from "../acp_proxy.mjs";
import { startMockHermesGateway } from "./mock_hermes_gateway.mjs";

const TEST_DIR = path.dirname(fileURLToPath(import.meta.url));
const BRIDGE_DIR = path.resolve(TEST_DIR, "..");
const INDEX_PATH = path.join(BRIDGE_DIR, "index.mjs");
const MOCK_ACP_PATH = path.join(TEST_DIR, "mock_hermes_acp.mjs");

function isPidAlive(pid) {
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    return err?.code === "EPERM";
  }
}

async function waitForPidDead(pid, timeoutMs = 4000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (!isPidAlive(pid)) {
      return true;
    }
    await new Promise((r) => setTimeout(r, 40));
  }
  return !isPidAlive(pid);
}

/**
 * Harness spawning `node index.mjs` over real stdio pipes with strict NDJSON assertions.
 */
function spawnBridge(extraEnv = {}) {
  const child = spawn(process.execPath, [INDEX_PATH], {
    cwd: BRIDGE_DIR,
    stdio: ["pipe", "pipe", "pipe"],
    env: {
      ...process.env,
      ...extraEnv,
    },
    windowsHide: true,
  });

  const received = [];
  const waiters = [];
  const rawStdoutLines = [];
  let stderrText = "";
  let stdoutBuf = "";

  const notifyWaiters = () => {
    for (let i = waiters.length - 1; i >= 0; i--) {
      const waiter = waiters[i];
      const idx = received.findIndex(waiter.predicate);
      if (idx !== -1) {
        const [matched] = received.splice(idx, 1);
        waiters.splice(i, 1);
        clearTimeout(waiter.timer);
        waiter.resolve(matched);
      }
    }
  };

  child.stdout.setEncoding("utf8");
  child.stdout.on("data", (chunk) => {
    stdoutBuf += chunk;
    let idx;
    while ((idx = stdoutBuf.indexOf("\n")) !== -1) {
      const line = stdoutBuf.slice(0, idx).replace(/\r$/, "");
      stdoutBuf = stdoutBuf.slice(idx + 1);
      if (!line.trim()) {
        continue;
      }
      rawStdoutLines.push(line);
      const parsed = JSON.parse(line);
      assert.equal(parsed.jsonrpc, "2.0", `stdout frame must be JSON-RPC 2.0: ${line}`);
      received.push(parsed);
      notifyWaiters();
    }
  });

  child.stderr.setEncoding("utf8");
  child.stderr.on("data", (chunk) => {
    stderrText += chunk;
  });

  const send = (msg) => {
    child.stdin.write(`${JSON.stringify(msg)}\n`);
  };

  const waitForMessage = (predicate, timeoutMs = 5000, label = "message") => {
    const existingIdx = received.findIndex(predicate);
    if (existingIdx !== -1) {
      return Promise.resolve(received.splice(existingIdx, 1)[0]);
    }
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        const i = waiters.indexOf(entry);
        if (i !== -1) {
          waiters.splice(i, 1);
        }
        reject(new Error(`Timed out waiting for ${label}; stderr=${stderrText}`));
      }, timeoutMs);
      const entry = { predicate, resolve, reject, timer };
      waiters.push(entry);
    });
  };

  const closeAndWaitExit = async (timeoutMs = 5000) => {
    const exitPromise = new Promise((resolve, reject) => {
      if (child.exitCode !== null || child.signalCode !== null) {
        return resolve({ code: child.exitCode, signal: child.signalCode });
      }
      const timer = setTimeout(() => reject(new Error("Bridge did not exit after stdin EOF")), timeoutMs);
      child.once("close", (code, signal) => {
        clearTimeout(timer);
        resolve({ code, signal });
      });
    });
    child.stdin.end();
    return exitPromise;
  };

  return {
    child,
    send,
    waitForMessage,
    closeAndWaitExit,
    getStderr: () => stderrText,
    getRawStdoutLines: () => rawStdoutLines,
  };
}

test("manifest.json conforms to AgentHub v2.8.9 ACP plugin contract including session prefixes", () => {
  const manifest = JSON.parse(fs.readFileSync(path.join(BRIDGE_DIR, "manifest.json"), "utf8"));
  assert.equal(manifest.schema_version, 1);
  assert.equal(manifest.id, "hermes");
  assert.equal(manifest.name, "Hermes Agent");
  assert.equal(manifest.display_name, "Hermes Agent");
  assert.equal(manifest.version, "0.1.0");
  assert.equal(manifest.category, "agent");
  assert.equal(manifest.session_prefix, "hermes:");
  assert.deepEqual(manifest.session_prefixes, ["hermes:", "hermes_"]);
  assert.deepEqual(manifest.capabilities, {
    discover: true,
    launch: true,
    resume: true,
    models: true,
    history: true,
    approvals: true,
  });
  assert.deepEqual(manifest.runtime, {
    protocol: "acp",
    command: "node",
    args: ["index.mjs"],
    binary_hints: ["hermes-acp", "hermes"],
    env: {},
  });
});

test("createNdjsonLineParser handles split UTF-8 multi-byte chunks and caps oversized lines", () => {
  const lines = [];
  let overflows = 0;
  const parser = createNdjsonLineParser((line) => lines.push(line), {
    maxLineBytes: 64,
    onOverflow: () => {
      overflows += 1;
    },
  });

  // Split 4-byte emoji + 3-byte CJK across single-byte chunks!
  const utf8Payload = Buffer.from('{"text":"你好🚀世界"}\n', "utf8");
  for (let i = 0; i < utf8Payload.length; i++) {
    parser.push(utf8Payload.subarray(i, i + 1));
  }
  assert.deepEqual(lines, ['{"text":"你好🚀世界"}']);

  // Oversized line triggers overflow callback and does not corrupt subsequent valid lines.
  parser.push(Buffer.from("x".repeat(100) + "\n", "utf8"));
  parser.push(Buffer.from('{"ok":true}', "utf8"));
  parser.flush();
  assert.equal(overflows, 1);
  assert.deepEqual(lines, ['{"text":"你好🚀世界"}', '{"ok":true}']);
});

test("E2E: local initialize + metadata RPCs stay lazily unspawned, scrub error URLs, and reject malformed frames", async () => {
  const gw = await startMockHermesGateway({ apiKey: "e2e-token" });
  const pidFile = path.join(os.tmpdir(), `hermes-acp-lazy-${process.pid}-${Date.now()}.pid`);

  const bridge = spawnBridge({
    HERMES_GATEWAY_URL: gw.baseUrl,
    HERMES_API_KEY: "e2e-token",
    HERMES_ACP_BIN: process.execPath,
    HERMES_ACP_ARGS: JSON.stringify([MOCK_ACP_PATH, "--serve"]),
    HERMES_HISTORY_MAX_TOOL_CHARS: "512",
    MOCK_ACP_PID_FILE: pidFile,
  });

  try {
    // 0. Local `initialize` with string protocolVersion -> normalized to integer 1, NO child spawn!
    bridge.send({ jsonrpc: "2.0", id: 0, method: "initialize", params: { protocolVersion: "1" } });
    const initRes = await bridge.waitForMessage((m) => m.id === 0, 5000, "local initialize");
    assert.equal(initRes.result.protocolVersion, 1);
    assert.equal(initRes.result.agentInfo.name, "hermes-agent");
    bridge.send({ jsonrpc: "2.0", method: "notifications/initialized", params: {} });

    // 1. agenthub/probe
    bridge.send({ jsonrpc: "2.0", id: 1, method: "agenthub/probe", params: {} });
    const probeRes = await bridge.waitForMessage((m) => m.id === 1, 5000, "probe");
    assert.equal(probeRes.result.available, true);
    assert.equal(probeRes.result.binary_path, process.execPath);
    assert.equal(probeRes.result.version, "0.10.2");
    assert.equal(probeRes.result.error, null);

    // 2. agenthub/discover
    bridge.send({ jsonrpc: "2.0", id: 2, method: "agenthub/discover", params: {} });
    const discoverRes = await bridge.waitForMessage((m) => m.id === 2, 5000, "discover");
    assert.equal(discoverRes.result.sessions.length, 2);
    assert.equal(discoverRes.result.sessions[0].id, "sess_42");
    assert.equal(discoverRes.result.sessions[0].resumable, true);
    assert.deepEqual(discoverRes.result.sessions[0].status, { type: "idle" });
    assert.deepEqual(discoverRes.result.sessions[1].status, { type: "running" });

    // 3. agenthub/models
    bridge.send({ jsonrpc: "2.0", id: 3, method: "agenthub/models", params: {} });
    const modelsRes = await bridge.waitForMessage((m) => m.id === 3, 5000, "models");
    assert.equal(modelsRes.result.models.length, 3);
    assert.equal(modelsRes.result.models[0].id, "anthropic:claude-sonnet-4");
    assert.equal(modelsRes.result.models[0].provider, "anthropic");

    // 4. agenthub/history with prefixed `hermes_sess_42`
    bridge.send({
      jsonrpc: "2.0",
      id: 4,
      method: "agenthub/history",
      params: { sessionId: "hermes_sess_42", cwd: "/srv/workspace/app" },
    });
    const historyRes = await bridge.waitForMessage((m) => m.id === 4, 5000, "history");
    const items = historyRes.result.items;
    assert.equal(items.length, 5);
    assert.equal(items[0].type, "userMessage");
    assert.equal(items[1].type, "thinking");
    assert.equal(items[2].type, "agentMessage");
    assert.equal(items[3].type, "commandExecution");
    assert.equal(items[3].command, "df -h /");
    assert.equal(items[3].truncated, true);
    assert.ok(items[3].output.length <= 512);
    assert.equal(items[4].type, "agentMessage");

    // 5. 404 history error must scrub `url` from error.data
    bridge.send({
      jsonrpc: "2.0",
      id: 5,
      method: "agenthub/history",
      params: { sessionId: "hermes:missing_session" },
    });
    const missingRes = await bridge.waitForMessage((m) => m.id === 5, 5000, "history 404");
    assert.equal(missingRes.error.code, -32004);
    assert.deepEqual(missingRes.error.data, { status: 404 });
    assert.equal("url" in missingRes.error.data, false);

    // 6. Malformed frame lacking both method and valid id -> -32600
    bridge.send({ jsonrpc: "2.0" });
    const malformedRes = await bridge.waitForMessage((m) => m.id === null && m.error?.code === -32600, 5000, "malformed");
    assert.equal(malformedRes.error.code, -32600);

    // Verify hermes-acp child was NEVER spawned for initialize or metadata RPCs!
    assert.equal(fs.existsSync(pidFile), false, "hermes-acp must stay lazily unspawned during initialize and metadata RPCs");

    const exit = await bridge.closeAndWaitExit();
    assert.equal(exit.code, 0);
  } finally {
    await gw.close();
    fs.rmSync(pidFile, { force: true });
  }
});

test("E2E: agenthub/probe reports missing binary and agenthub/models falls back to /v1/models", async () => {
  const gw = await startMockHermesGateway({ modelOptionsStatus: 500 });
  const missingBin = path.join(os.tmpdir(), "definitely-missing-hermes-acp-bin");

  const bridge = spawnBridge({
    HERMES_GATEWAY_URL: gw.baseUrl,
    HERMES_ACP_BIN: missingBin,
  });

  try {
    bridge.send({ jsonrpc: "2.0", id: "probe-missing", method: "agenthub/probe", params: {} });
    const probeRes = await bridge.waitForMessage((m) => m.id === "probe-missing", 5000, "probe missing");
    assert.equal(probeRes.result.available, false);
    assert.equal(probeRes.result.binary_path, null);
    assert.match(probeRes.result.error, /not found/i);

    bridge.send({ jsonrpc: "2.0", id: "models-fallback", method: "agenthub/models", params: {} });
    const modelsRes = await bridge.waitForMessage((m) => m.id === "models-fallback", 5000, "models fallback");
    assert.equal(modelsRes.result.models.length, 2);
    assert.equal(modelsRes.result.models[0].id, "hermes-agent");
    assert.equal(modelsRes.result.models[1].id, "fast");

    const exit = await bridge.closeAndWaitExit();
    assert.equal(exit.code, 0);
  } finally {
    await gw.close();
  }
});

test("E2E: lazy spawn on first session RPC with child handshake, bidirectional permission, cancel, crash recovery, and clean EOF shutdown", async () => {
  const gw = await startMockHermesGateway();
  const pidFile = path.join(os.tmpdir(), `hermes-acp-proxy-${process.pid}-${Date.now()}.pid`);

  const bridge = spawnBridge({
    HERMES_GATEWAY_URL: gw.baseUrl,
    HERMES_ACP_BIN: process.execPath,
    HERMES_ACP_ARGS: JSON.stringify([MOCK_ACP_PATH, "--serve"]),
    MOCK_ACP_PID_FILE: pidFile,
  });

  try {
    // Local initialize does NOT spawn child; normalizes string protocolVersion -> 1.
    bridge.send({ jsonrpc: "2.0", id: 1, method: "initialize", params: { protocolVersion: "2024-11-05" } });
    const initRes = await bridge.waitForMessage((m) => m.id === 1 && !m.method, 5000, "initialize");
    assert.equal(initRes.result.protocolVersion, 1);
    assert.equal(initRes.result.agentInfo.name, "hermes-agent");
    assert.equal(fs.existsSync(pidFile), false, "initialize alone must NOT spawn hermes-acp");

    // First real ACP session RPC triggers lazy spawn + internal child initialize handshake!
    bridge.send({ jsonrpc: "2.0", id: 2, method: "session/new", params: { cwd: "/srv/workspace" } });
    const sessionRes = await bridge.waitForMessage((m) => m.id === 2, 5000, "session/new");
    assert.equal(sessionRes.result.sessionId, "sess_acp_1");
    assert.equal(sessionRes.result.childInitCount, 1);
    assert.equal(sessionRes.result.childInitProtocolVersion, 1);
    assert.equal(fs.existsSync(pidFile), true, "hermes-acp should now be spawned");
    const firstChildPid = Number(fs.readFileSync(pidFile, "utf8").trim());
    assert.ok(firstChildPid > 0 && isPidAlive(firstChildPid));

    // prompt with bidirectional server-initiated permission request (using colliding server id: 1)
    bridge.send({
      jsonrpc: "2.0",
      id: 3,
      method: "session/prompt",
      params: { sessionId: "sess_acp_1", prompt: [{ type: "text", text: "Please run NEED_APPROVAL" }] },
    });

    const thoughtNotif = await bridge.waitForMessage(
      (m) => m.method === "session/update" && m.params?.update?.sessionUpdate === "agent_thought_chunk",
      5000,
      "thought notification",
    );
    assert.equal(thoughtNotif.params.update.content.text, "Need permission");

    const permReq = await bridge.waitForMessage(
      (m) => m.method === "session/request_permission",
      5000,
      "permission server request",
    );
    assert.equal(permReq.id, 1);
    assert.equal(permReq.params.toolCall.toolCallId, "tc_perm_1");

    // Reply from client back to child with exact id
    bridge.send({
      jsonrpc: "2.0",
      id: permReq.id,
      result: { outcome: { outcome: "selected", optionId: "allow_once" } },
    });

    const msgNotif = await bridge.waitForMessage(
      (m) => m.method === "session/update" && m.params?.update?.sessionUpdate === "agent_message_chunk",
      5000,
      "message notification",
    );
    assert.equal(msgNotif.params.update.content.text, "Permission outcome: allow_once");

    const promptRes = await bridge.waitForMessage((m) => m.id === 3, 5000, "prompt result");
    assert.equal(promptRes.result.stopReason, "end_turn");
    assert.equal(promptRes.result.permissionOutcome.optionId, "allow_once");

    // prompt + cancel notification
    bridge.send({
      jsonrpc: "2.0",
      id: 4,
      method: "prompt",
      params: { sessionId: "sess_acp_1", prompt: [{ type: "text", text: "WAIT_CANCEL please" }] },
    });
    await bridge.waitForMessage(
      (m) => m.method === "session/update" && m.params?.update?.content?.text === "Working...",
      5000,
      "working notification",
    );
    bridge.send({ jsonrpc: "2.0", method: "cancel", params: { sessionId: "sess_acp_1" } });
    const cancelledRes = await bridge.waitForMessage((m) => m.id === 4, 5000, "cancelled prompt");
    assert.equal(cancelledRes.result.stopReason, "cancelled");

    // Crash propagation: child exits mid-request -> pending request gets structured JSON-RPC error
    bridge.send({
      jsonrpc: "2.0",
      id: 5,
      method: "prompt",
      params: { sessionId: "sess_acp_1", prompt: [{ type: "text", text: "CRASH_NOW" }] },
    });
    const crashErr = await bridge.waitForMessage((m) => m.id === 5, 5000, "crash error");
    assert.ok(crashErr.error, "expected JSON-RPC error on child crash");
    assert.equal(crashErr.error.code, -32000);
    assert.equal(crashErr.error.data.exitCode, 42);
    assert.match(crashErr.error.data.stderr, /fatal mock acp crash triggered/);

    // Subsequent session RPC cleanly respawns a fresh child and replays child initialize handshake automatically!
    bridge.send({ jsonrpc: "2.0", id: 6, method: "session/new", params: { cwd: "/srv/workspace" } });
    const respawnRes = await bridge.waitForMessage((m) => m.id === 6 && !m.method, 5000, "respawn session/new");
    assert.equal(respawnRes.result.sessionId, "sess_acp_1");
    assert.equal(respawnRes.result.childInitCount, 1);
    const secondChildPid = Number(fs.readFileSync(pidFile, "utf8").trim());
    assert.notEqual(secondChildPid, firstChildPid);
    assert.equal(isPidAlive(secondChildPid), true);

    // Bridge stdin EOF must shut down the child cleanly (no zombie/orphan)
    const exit = await bridge.closeAndWaitExit();
    assert.equal(exit.code, 0);
    assert.equal(await waitForPidDead(secondChildPid), true, "child process must exit on bridge EOF");
  } finally {
    await gw.close();
    fs.rmSync(pidFile, { force: true });
  }
});

test("E2E: EOF shutdown kills a stubborn child ignoring stdin EOF without leaving zombies", async () => {
  const gw = await startMockHermesGateway();
  const pidFile = path.join(os.tmpdir(), `hermes-acp-stubborn-${process.pid}-${Date.now()}.pid`);

  const bridge = spawnBridge({
    HERMES_GATEWAY_URL: gw.baseUrl,
    HERMES_ACP_BIN: process.execPath,
    HERMES_ACP_ARGS: JSON.stringify([MOCK_ACP_PATH, "--serve"]),
    MOCK_ACP_PID_FILE: pidFile,
    MOCK_ACP_IGNORE_EOF: "1",
  });

  try {
    // Also exercises numeric id: 0 (falsy in JS!)
    bridge.send({ jsonrpc: "2.0", id: 0, method: "session/new", params: { cwd: "/srv/workspace" } });
    const sessionRes = await bridge.waitForMessage((m) => m.id === 0, 5000, "session/new id 0");
    assert.equal(sessionRes.result.sessionId, "sess_acp_1");
    const childPid = Number(fs.readFileSync(pidFile, "utf8").trim());
    assert.equal(isPidAlive(childPid), true);

    const exit = await bridge.closeAndWaitExit(6000);
    assert.equal(exit.code, 0);
    assert.equal(await waitForPidDead(childPid), true, "stubborn child must be terminated by SIGTERM/SIGKILL");
  } finally {
    await gw.close();
    fs.rmSync(pidFile, { force: true });
  }
});

test("E2E: probe falls back to binary --version when gateway is unreachable and forwards session control RPCs", async () => {
  const bridge = spawnBridge({
    HERMES_GATEWAY_URL: "http://127.0.0.1:1",
    HERMES_API_TIMEOUT_MS: "250",
    HERMES_ACP_BIN: process.execPath,
    HERMES_ACP_ARGS: JSON.stringify([MOCK_ACP_PATH, "--serve"]),
  });

  // One-shot probe + stdin EOF test pattern used by install script
  bridge.send({ jsonrpc: "2.0", id: "p1", method: "agenthub/probe", params: {} });
  const probeRes = await bridge.waitForMessage((m) => m.id === "p1", 5000, "probe version fallback");
  assert.equal(probeRes.result.available, true);
  assert.equal(probeRes.result.binary_path, process.execPath);
  assert.equal(probeRes.result.version, "hermes-acp 0.10.2-mock");
  assert.equal(probeRes.result.error, null);

  for (const [idx, method] of [
    "load_session",
    "session/load",
    "resume_session",
    "fork_session",
    "list_sessions",
    "set_session_model",
    "set_session_mode",
    "set_config_option",
  ].entries()) {
    const id = `ctrl-${idx}`;
    bridge.send({ jsonrpc: "2.0", id, method, params: { sessionId: "sess_acp_1" } });
    const res = await bridge.waitForMessage((m) => m.id === id, 5000, method);
    assert.equal(res.result.ok, true);
    assert.equal(res.result.echoedMethod, method);
    assert.equal(res.result.childInitCount, 1);
  }

  const exit = await bridge.closeAndWaitExit();
  assert.equal(exit.code, 0);
});
