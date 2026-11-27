import test from "node:test";
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { probeBinaryVersion, spawnAcpProcess } from "../acp_binary.mjs";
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

function spawnBridge(extraEnv = {}) {
  const child = spawn(process.execPath, [INDEX_PATH], {
    cwd: BRIDGE_DIR,
    stdio: ["pipe", "pipe", "pipe"],
    env: { ...process.env, ...extraEnv },
    windowsHide: true,
  });

  const received = [];
  const waiters = [];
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
      if (!line.trim()) continue;
      received.push(JSON.parse(line));
      notifyWaiters();
    }
  });
  child.stderr.setEncoding("utf8");
  child.stderr.on("data", (chunk) => {
    stderrText += chunk;
  });

  const send = (msg) => child.stdin.write(`${JSON.stringify(msg)}\n`);
  const waitForMessage = (predicate, timeoutMs = 5000, label = "message") => {
    const existingIdx = received.findIndex(predicate);
    if (existingIdx !== -1) {
      return Promise.resolve(received.splice(existingIdx, 1)[0]);
    }
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        const i = waiters.indexOf(entry);
        if (i !== -1) waiters.splice(i, 1);
        reject(new Error(`Timed out waiting for ${label}; stderr=${stderrText}`));
      }, timeoutMs);
      const entry = { predicate, resolve, reject, timer };
      waiters.push(entry);
    });
  };

  const closeAndWaitExit = (timeoutMs = 5000) => {
    const exitPromise = new Promise((resolve, reject) => {
      if (child.exitCode !== null || child.signalCode !== null) {
        return resolve({ code: child.exitCode, signal: child.signalCode });
      }
      const timer = setTimeout(() => reject(new Error(`Bridge did not exit; stderr=${stderrText}`)), timeoutMs);
      child.once("close", (code, signal) => {
        clearTimeout(timer);
        resolve({ code, signal });
      });
    });
    child.stdin.end();
    return exitPromise;
  };

  return { child, send, waitForMessage, closeAndWaitExit, getReceived: () => received };
}

test("P1-13: strips hermes:/hermes_ session prefixes, restores outbound sessionId, resolves '.' cwd via session/list, and applies _meta model/permissionMode", async () => {
  const gw = await startMockHermesGateway();
  const bridge = spawnBridge({
    HERMES_GATEWAY_URL: gw.baseUrl,
    HERMES_ACP_BIN: process.execPath,
    HERMES_ACP_ARGS: JSON.stringify([MOCK_ACP_PATH, "--serve"]),
  });

  try {
    bridge.send({ jsonrpc: "2.0", id: 1, method: "initialize", params: { protocolVersion: 1 } });
    await bridge.waitForMessage((m) => m.id === 1, 5000, "init");

    // 1. session/load with prefixed `hermes:sess_42` and `cwd: "."` -> resolves `/srv/workspace/app` via `session/list`
    //    and restores `hermes:sess_42` on replayed `session/update`!
    bridge.send({
      jsonrpc: "2.0",
      id: 2,
      method: "session/load",
      params: { sessionId: "hermes:sess_42", cwd: "." },
    });
    const replayedUpdate = await bridge.waitForMessage(
      (m) => m.method === "session/update" && m.params?.update?.content?.text === "Replayed sess_42",
      5000,
      "replayed update with restored prefix",
    );
    assert.equal(replayedUpdate.params.sessionId, "hermes:sess_42");

    const loadRes = await bridge.waitForMessage((m) => m.id === 2, 5000, "session/load");
    assert.equal(loadRes.result.echoedParams.sessionId, "sess_42");
    assert.equal(loadRes.result.echoedParams.cwd, "/srv/workspace/app");

    // 2. session/new with _meta.model and _meta.permissionMode applies set_model + set_mode before returning!
    bridge.send({
      jsonrpc: "2.0",
      id: 3,
      method: "session/new",
      params: {
        cwd: "/srv/workspace",
        _meta: { model: "openai:gpt-5.2", permissionMode: "acceptEdits" },
      },
    });
    const newRes = await bridge.waitForMessage((m) => m.id === 3, 5000, "session/new with meta");
    assert.equal(newRes.result.sessionId, "sess_acp_1");
    assert.equal(newRes.result.models.currentModelId, "openai:gpt-5.2");
    assert.equal(newRes.result.modes.currentModeId, "accept_edits");

    // 3. session/prompt with `hermes_sess_acp_1`: unchanged _meta does NOT re-send set_model/set_mode;
    //    changed _meta sends new set_model/set_mode; permission request restores `hermes_sess_acp_1`!
    bridge.send({
      jsonrpc: "2.0",
      id: 4,
      method: "session/prompt",
      params: {
        sessionId: "hermes_sess_acp_1",
        prompt: [{ type: "text", text: "Hello same meta" }],
        _meta: { model: "openai:gpt-5.2", permissionMode: "acceptEdits" },
      },
    });
    const sameMetaUpdate = await bridge.waitForMessage(
      (m) => m.method === "session/update" && m.params?.update?.content?.text?.includes("Hello same meta"),
      5000,
      "same meta update",
    );
    assert.equal(sameMetaUpdate.params.sessionId, "hermes_sess_acp_1");
    const prompt1 = await bridge.waitForMessage((m) => m.id === 4, 5000, "prompt1");
    assert.equal(prompt1.result.seenSetCalls.length, 2, "unchanged _meta must not re-fire set_model/set_mode");

    bridge.send({
      jsonrpc: "2.0",
      id: 5,
      method: "session/prompt",
      params: {
        sessionId: "hermes_sess_acp_1",
        prompt: [{ type: "text", text: "NEED_APPROVAL switched" }],
        _meta: { model: "anthropic:claude-opus-4", permissionMode: "bypassPermissions" },
      },
    });
    const permReq = await bridge.waitForMessage((m) => m.method === "session/request_permission", 5000, "permReq");
    assert.equal(permReq.params.sessionId, "hermes_sess_acp_1");
    bridge.send({
      jsonrpc: "2.0",
      id: permReq.id,
      result: { outcome: { outcome: "selected", optionId: "allow_once" } },
    });
    const prompt2 = await bridge.waitForMessage((m) => m.id === 5, 5000, "prompt2");
    assert.equal(prompt2.result.stopReason, "end_turn");

    const exit = await bridge.closeAndWaitExit();
    assert.equal(exit.code, 0);
  } finally {
    await gw.close();
  }
});

test("P1-13 & P1-14: tolerates -32601 on set_model/set_mode, drains pipelined pre-init requests on stdin EOF, and cleans up grandchild pipe holders", async () => {
  const holderPidFile = path.join(os.tmpdir(), `hermes-holder-${process.pid}-${Date.now()}.pid`);

  // 1. One-shot pipelined stdin write + immediate EOF waits for pending pre-init requests to complete!
  const bridge = spawnBridge({
    HERMES_GATEWAY_URL: "http://127.0.0.1:1",
    HERMES_ACP_BIN: process.execPath,
    HERMES_ACP_ARGS: JSON.stringify([MOCK_ACP_PATH, "--serve"]),
    MOCK_ACP_NO_SET_METHODS: "1",
    MOCK_HOLDER_PID_FILE: holderPidFile,
  });

  try {
    bridge.send({ jsonrpc: "2.0", id: 10, method: "initialize", params: { protocolVersion: 1 } });
    bridge.send({
      jsonrpc: "2.0",
      id: 11,
      method: "session/new",
      params: { cwd: "/srv/workspace", _meta: { model: "x:y", permissionMode: "dont_ask" } },
    });
    bridge.send({
      jsonrpc: "2.0",
      id: 12,
      method: "session/prompt",
      params: {
        sessionId: "hermes:sess_acp_1",
        prompt: [{ type: "text", text: "EXIT_WITH_PIPE_HOLDER" }],
        _meta: { model: "x:y", permissionMode: "dont_ask" },
      },
    });

    // Close stdin IMMEDIATELY while child handshake + session/new + session/prompt are still in flight!
    const exitPromise = bridge.closeAndWaitExit(8000);
    const newRes = await bridge.waitForMessage((m) => m.id === 11, 5000, "pipelined session/new");
    assert.equal(newRes.result.sessionId, "sess_acp_1");

    const promptRes = await bridge.waitForMessage((m) => m.id === 12, 5000, "pipelined prompt with pipe holder");
    assert.equal(promptRes.result.stopReason, "end_turn");
    const holderPid = promptRes.result.holderPid;
    assert.ok(holderPid > 0);

    const exit = await exitPromise;
    assert.equal(exit.code, 0);
    if (process.platform !== "win32") {
      assert.equal(await waitForPidDead(holderPid), true, "grandchild in -child.pid group must be killed");
    } else if (isPidAlive(holderPid)) {
      try {
        process.kill(holderPid, "SIGKILL");
      } catch {
        // Ignore cleanup error on Windows detached grandchild.
      }
    }
  } finally {
    fs.rmSync(holderPidFile, { force: true });
  }
});

test("P2-6: probeBinaryVersion drains/ignores heavy stderr without hanging, and Windows .cmd handles spaces & rejects metacharacters", async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "acp space dir "));
  try {
    // 1. Heavy stderr (>128 KiB) during --version probe MUST NOT deadlock pipe buffer
    const noisyScript = path.join(tmpDir, "noisy_version.mjs");
    fs.writeFileSync(
      noisyScript,
      `process.stderr.write("E".repeat(200000)); process.stdout.write("hermes-acp 9.9.9\\n");\n`,
      "utf8",
    );
    const version = await probeBinaryVersion(
      { command: process.execPath, args: [noisyScript] },
      { timeoutMs: 4000 },
    );
    assert.equal(version, "hermes-acp 9.9.9");

    // 2. Windows .cmd inside directory with spaces works cleanly and metacharacter injection throws!
    if (process.platform === "win32") {
      const cmdPath = path.join(tmpDir, "hermes acp shim.cmd");
      fs.writeFileSync(cmdPath, `@echo off\r\necho hermes-acp 1.2.3-win\r\n`, "ascii");
      const cmdVer = await probeBinaryVersion({ command: cmdPath, args: [] }, { timeoutMs: 4000 });
      assert.equal(cmdVer, "hermes-acp 1.2.3-win");

      assert.throws(
        () => spawnAcpProcess(cmdPath, ["--serve & calc.exe"]),
        /Unsafe metacharacter/i,
      );
    }
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
