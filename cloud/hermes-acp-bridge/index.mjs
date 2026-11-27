#!/usr/bin/env node
/**
 * AgentHub v2.8.9 ACP plugin bridge for Hermes Agent.
 *
 * Protocol: NDJSON JSON-RPC 2.0 over stdio.
 * - `process.stdout` is strictly reserved for JSON-RPC frames.
 * - All diagnostics and child stderr logs go exclusively to `process.stderr`.
 * - Handled locally WITHOUT spawning `hermes-acp`:
 *     initialize
 *     initialized / notifications/initialized
 *     agenthub/probe
 *     agenthub/discover
 *     agenthub/models
 *     agenthub/history
 * - All real ACP session RPCs (`session/new`, `new_session`, `session/load`, `session/prompt`, etc.)
 *   lazily spawn `hermes-acp`, complete the child `initialize` handshake, and proxy bidirectionally.
 */

import path from "node:path";
import { fileURLToPath } from "node:url";

import {
  AcpProxy,
  createNdjsonLineParser,
  hasJsonRpcId,
  MAX_NDJSON_LINE_BYTES,
  probeBinaryVersion,
  resolveHermesAcpCommand,
} from "./acp_proxy.mjs";
import { createHermesApiClient, HermesApiError } from "./hermes_api.mjs";
import { DEFAULT_MAX_TOOL_OUTPUT_CHARS, mapTranscriptToItems } from "./history_mapper.mjs";

const BRIDGE_VERSION = "0.1.0";
const DEFAULT_STDIN_DRAIN_TIMEOUT_MS = 10_000;

const AGENTHUB_METHODS = new Set([
  "agenthub/probe",
  "agenthub/discover",
  "agenthub/models",
  "agenthub/history",
]);

function parsePositiveInt(raw, fallback) {
  const n = Number(raw);
  return Number.isFinite(n) && n > 0 ? Math.floor(n) : fallback;
}

export function normalizeProtocolVersion(raw) {
  if (typeof raw === "number" && Number.isInteger(raw) && raw > 0) {
    return raw;
  }
  if (typeof raw === "string") {
    const trimmed = raw.trim();
    if (/^\d+$/.test(trimmed)) {
      const parsed = Number(trimmed);
      if (Number.isSafeInteger(parsed) && parsed > 0) {
        return parsed;
      }
    }
  }
  return 1;
}

function makeLogger(stderrStream) {
  return (level, message) => {
    try {
      stderrStream.write(`[hermes-acp-bridge] [${level}] ${message}\n`);
    } catch {
      // Never crash if stderr pipe is closed.
    }
  };
}

function makeJsonRpcResult(id, result) {
  return { jsonrpc: "2.0", id, result };
}

function makeJsonRpcError(id, code, message, data = undefined) {
  const err = { code, message };
  if (data !== undefined) {
    err.data = data;
  }
  return { jsonrpc: "2.0", id, error: err };
}

export function createBridge({
  stdin = process.stdin,
  stdout = process.stdout,
  stderr = process.stderr,
  env = process.env,
  apiClient = null,
  onExit = null,
} = {}) {
  const log = makeLogger(stderr);
  const hermesApi = apiClient ?? createHermesApiClient(env);
  const maxToolOutputChars = parsePositiveInt(
    env.HERMES_HISTORY_MAX_TOOL_CHARS,
    DEFAULT_MAX_TOOL_OUTPUT_CHARS,
  );
  const stdinDrainTimeoutMs = parsePositiveInt(
    env.HERMES_STDIN_DRAIN_TIMEOUT_MS,
    DEFAULT_STDIN_DRAIN_TIMEOUT_MS,
  );
  const requireGatewayOnProbe =
    String(env.HERMES_PROBE_REQUIRE_GATEWAY ?? "").trim().toLowerCase() === "true" ||
    String(env.HERMES_PROBE_REQUIRE_GATEWAY ?? "").trim() === "1";

  let stdoutDraining = false;
  let stdinPausedByChild = false;

  const updateStdinPause = () => {
    if (stdoutDraining || stdinPausedByChild) {
      stdin.pause?.();
    } else {
      stdin.resume?.();
    }
  };

  let proxy;
  const writeFrame = (frame) => {
    if (!stdout.writable || stdout.destroyed) {
      return;
    }
    const ok = stdout.write(`${JSON.stringify(frame)}\n`);
    if (!ok && !stdoutDraining) {
      stdoutDraining = true;
      proxy?.pauseChildStdout();
      updateStdinPause();
      stdout.once("drain", () => {
        stdoutDraining = false;
        proxy?.resumeChildStdout();
        updateStdinPause();
      });
    }
  };

  proxy = new AcpProxy({
    env,
    onChildMessage: (msg) => writeFrame(msg),
    onLog: log,
    onChildStdinBackpressure: (paused) => {
      stdinPausedByChild = paused;
      updateStdinPause();
    },
  });

  const inFlightLocal = new Set();
  let shutdownStarted = false;

  async function handleProbe() {
    const resolved = resolveHermesAcpCommand(env);
    const health = await hermesApi.checkHealth();

    if (!resolved.command) {
      return {
        available: false,
        binary_path: null,
        version: health.version ?? null,
        error: resolved.error || "hermes-acp binary not found",
      };
    }

    let version = health.version;
    if (!version) {
      version = await probeBinaryVersion(resolved, { env });
    }

    if (!health.ok) {
      log("warn", `Hermes gateway /health check failed during probe: ${health.error}`);
      if (requireGatewayOnProbe) {
        return {
          available: false,
          binary_path: resolved.binaryPath,
          version: version ?? null,
          error: `Hermes gateway unreachable: ${health.error}`,
        };
      }
    }

    return {
      available: true,
      binary_path: resolved.binaryPath,
      version: version ?? null,
      error: null,
    };
  }

  async function handleDiscover(params) {
    const sessions = await hermesApi.listSessions({
      limit: params?.limit,
      offset: params?.offset,
      source: params?.source,
    });
    return { sessions };
  }

  async function handleModels() {
    const models = await hermesApi.listModels();
    return { models };
  }

  async function handleHistory(params) {
    const rawSessionId = params?.sessionId ?? params?.session_id;
    if (typeof rawSessionId !== "string" || !rawSessionId.trim()) {
      const err = new Error("Missing required parameter: sessionId");
      err.rpcCode = -32602;
      throw err;
    }
    const rows = await hermesApi.getSessionMessages(rawSessionId, {
      limit: params?.limit,
      offset: params?.offset,
      order: params?.order ?? "latest",
    });
    const items = mapTranscriptToItems(rows, { maxToolOutputChars });
    return { items };
  }

  function handleLocalInitialize(params) {
    const rawParams = params && typeof params === "object" && !Array.isArray(params) ? params : {};
    const protocolVersion = normalizeProtocolVersion(rawParams.protocolVersion);
    const normalizedParams = {
      ...rawParams,
      protocolVersion,
    };
    proxy.setInitializeParams(normalizedParams);
    return {
      protocolVersion,
      agentInfo: {
        name: "hermes-agent",
        version: BRIDGE_VERSION,
      },
      agentCapabilities: {
        loadSession: true,
        promptCapabilities: {
          image: false,
          audio: false,
          embeddedContext: true,
        },
      },
    };
  }

  async function dispatchLocalMethod(method, params) {
    switch (method) {
      case "agenthub/probe":
        return handleProbe();
      case "agenthub/discover":
        return handleDiscover(params);
      case "agenthub/models":
        return handleModels();
      case "agenthub/history":
        return handleHistory(params);
      default: {
        const err = new Error(`Method not found: ${method}`);
        err.rpcCode = -32601;
        throw err;
      }
    }
  }

  function handleMessage(msg) {
    if (!msg || typeof msg !== "object" || Array.isArray(msg)) {
      writeFrame(makeJsonRpcError(null, -32600, "Invalid Request"));
      return;
    }

    const hasId = hasJsonRpcId(msg);
    const hasRawMethod = Object.prototype.hasOwnProperty.call(msg, "method");
    const method = typeof msg.method === "string" && msg.method.trim().length > 0 ? msg.method : null;

    if (msg.jsonrpc !== undefined && msg.jsonrpc !== "2.0") {
      writeFrame(makeJsonRpcError(hasId ? msg.id : null, -32600, "Invalid Request"));
      return;
    }
    if (hasRawMethod && !method) {
      writeFrame(makeJsonRpcError(hasId ? msg.id : null, -32600, "Invalid Request"));
      return;
    }
    if (!method && !hasId) {
      writeFrame(makeJsonRpcError(null, -32600, "Invalid Request"));
      return;
    }
    if (!method && hasId) {
      const hasResult = Object.prototype.hasOwnProperty.call(msg, "result");
      const hasError = Object.prototype.hasOwnProperty.call(msg, "error");
      if (!hasResult && !hasError) {
        writeFrame(makeJsonRpcError(msg.id, -32600, "Invalid Request"));
        return;
      }
    }

    // Handle `initialize` locally without spawning `hermes-acp`.
    if (method === "initialize") {
      const result = handleLocalInitialize(msg.params);
      if (hasId) {
        writeFrame(makeJsonRpcResult(msg.id, result));
      }
      return;
    }

    // Cache initialized notification locally; replay once child spawns and completes handshake.
    if (method === "initialized" || method === "notifications/initialized") {
      proxy.recordInitializedNotification(msg);
      return;
    }

    if (method && AGENTHUB_METHODS.has(method)) {
      const task = (async () => {
        try {
          const result = await dispatchLocalMethod(method, msg.params ?? {});
          if (hasId) {
            writeFrame(makeJsonRpcResult(msg.id, result));
          }
        } catch (err) {
          log("error", `${method} failed: ${err?.message || String(err)}`);
          if (!hasId) {
            return;
          }
          let code = err?.rpcCode ?? -32001;
          let data;
          if (err instanceof HermesApiError) {
            if (err.status === 404) {
              code = -32004;
            }
            // Never expose raw internal URLs (err.url) in JSON-RPC error payloads.
            if (err.status !== null && err.status !== undefined) {
              data = { status: err.status };
            }
          }
          writeFrame(makeJsonRpcError(msg.id, code, err?.message || String(err), data));
        }
      })();

      inFlightLocal.add(task);
      task.finally(() => inFlightLocal.delete(task));
      return;
    }

    // Lazily spawn `hermes-acp`, run child `initialize` handshake, and forward real ACP RPCs.
    proxy.sendToChild(msg);
  }

  const lineParser = createNdjsonLineParser(
    (line) => {
      let parsed;
      try {
        parsed = JSON.parse(line);
      } catch (err) {
        log("warn", `Invalid JSON-RPC line on stdin: ${err.message}`);
        writeFrame(makeJsonRpcError(null, -32700, "Parse error"));
        return;
      }
      handleMessage(parsed);
    },
    {
      maxLineBytes: MAX_NDJSON_LINE_BYTES,
      onOverflow: (limit) => {
        log("warn", `Rejected oversized stdin frame exceeding ${limit} bytes`);
        writeFrame(makeJsonRpcError(null, -32600, `Frame exceeds maximum size of ${limit} bytes`));
      },
    },
  );

  async function shutdown(reason, { waitLocal = false } = {}) {
    if (shutdownStarted) {
      return;
    }
    shutdownStarted = true;
    log("info", `Shutting down (${reason})`);

    if (waitLocal) {
      if (inFlightLocal.size > 0) {
        await Promise.allSettled(Array.from(inFlightLocal));
      }
      if (proxy.hasPendingRequests()) {
        await proxy.waitForPendingRequests(stdinDrainTimeoutMs);
      }
    }

    await proxy.shutdown();

    if (typeof onExit === "function") {
      onExit(0);
    }
  }

  function start() {
    stdin.on("data", (chunk) => lineParser.push(chunk));
    stdin.on("end", () => {
      lineParser.flush();
      void shutdown("stdin EOF", { waitLocal: true });
    });
    stdin.on("error", (err) => {
      log("warn", `stdin error: ${err.message}`);
      void shutdown("stdin error", { waitLocal: false });
    });
    stdin.resume();
  }

  return {
    start,
    shutdown,
    proxy,
    hermesApi,
    handleMessage,
  };
}

function isMainModule() {
  if (!process.argv[1]) {
    return false;
  }
  return path.resolve(fileURLToPath(import.meta.url)) === path.resolve(process.argv[1]);
}

if (isMainModule()) {
  const bridge = createBridge({
    onExit: (code) => {
      process.exitCode = code;
    },
  });

  const handleSignal = (signal) => {
    void bridge.shutdown(signal, { waitLocal: false }).finally(() => {
      process.exit(0);
    });
  };

  process.once("SIGINT", () => handleSignal("SIGINT"));
  process.once("SIGTERM", () => handleSignal("SIGTERM"));
  process.stdout.on("error", (err) => {
    if (err?.code === "EPIPE") {
      void bridge.shutdown("stdout EPIPE", { waitLocal: false }).finally(() => process.exit(0));
    }
  });

  bridge.start();
}
