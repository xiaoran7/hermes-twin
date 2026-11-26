/**
 * Lazy stdio JSON-RPC 2.0 proxy for `hermes-acp` (or `hermes acp`).
 *
 * - Never spawns a child process until the first real ACP session RPC arrives.
 * - Runs the child `initialize` handshake transparently before forwarding session RPCs.
 * - Preserves exact JSON-RPC `id` correlation for bidirectional traffic.
 * - Uses UTF-8 `StringDecoder` across chunk boundaries and caps NDJSON lines at 16 MiB.
 * - Guards all child listeners against stale-process races and tears down the full
 *   child process group cleanly on shutdown without leaving orphans.
 */

import { spawn } from "node:child_process";
import { StringDecoder } from "node:string_decoder";

import {
  createNdjsonLineParser,
  hasJsonRpcId,
  idKey,
  killProcessGroup,
  MAX_NDJSON_LINE_BYTES,
  probeBinaryVersion,
  resolveHermesAcpCommand,
  spawnOptionsFor,
} from "./acp_binary.mjs";

export {
  createNdjsonLineParser,
  hasJsonRpcId,
  idKey,
  MAX_NDJSON_LINE_BYTES,
  probeBinaryVersion,
  resolveHermesAcpCommand,
};

const DEFAULT_SHUTDOWN_EOF_GRACE_MS = 300;
const DEFAULT_SHUTDOWN_KILL_GRACE_MS = 1500;
const MAX_STDERR_TAIL_LINES = 12;
const MAX_STDERR_TAIL_BYTES = 2048;

export class AcpProxy {
  constructor({
    env = process.env,
    onChildMessage,
    onLog = () => {},
    onChildStdinBackpressure = null,
    eofGraceMs = DEFAULT_SHUTDOWN_EOF_GRACE_MS,
    killGraceMs = DEFAULT_SHUTDOWN_KILL_GRACE_MS,
  }) {
    this.env = env;
    this.onChildMessage = onChildMessage;
    this.onLog = onLog;
    this.onChildStdinBackpressure = onChildStdinBackpressure;
    this.eofGraceMs = eofGraceMs;
    this.killGraceMs = killGraceMs;

    this.child = null;
    this.exitingChild = null;
    this.exitingExitInfo = null;
    this.childInitialized = false;
    this.initInFlight = null;
    this.initSeq = 0;
    this.cachedInitParams = { protocolVersion: 1 };
    this.cachedInitializedNotification = null;
    this.queuedAfterInit = [];

    this.pendingRequests = new Map();
    this.pendingServerRequests = new Set();
    this.stderrTail = [];
    this.stderrTailBytes = 0;
    this.childStdinDraining = false;
    this.shuttingDown = false;
    this._shutdownPromise = null;
  }

  get isRunning() {
    return this.child !== null && this.child.exitCode === null && this.child.signalCode === null;
  }

  get childPid() {
    return this.child?.pid ?? null;
  }

  hasPendingRequests() {
    return this.pendingRequests.size > 0 || this.queuedAfterInit.length > 0;
  }

  setInitializeParams(params) {
    this.cachedInitParams = params && typeof params === "object" ? { ...params } : { protocolVersion: 1 };
  }

  recordInitializedNotification(message) {
    this.cachedInitializedNotification = message;
    if (this.isRunning && this.childInitialized) {
      this._writeFrame(this.child, message, null);
    }
  }

  pauseChildStdout() {
    this.child?.stdout?.pause?.();
  }

  resumeChildStdout() {
    this.child?.stdout?.resume?.();
  }

  _recordStderr(text) {
    if (!text) {
      return;
    }
    for (const rawLine of text.split(/\r?\n/)) {
      const line = rawLine.trimEnd();
      if (!line) {
        continue;
      }
      this.onLog("info", `[hermes-acp] ${line}`);
      this.stderrTail.push(line);
      this.stderrTailBytes += line.length;
      while (
        this.stderrTail.length > MAX_STDERR_TAIL_LINES ||
        this.stderrTailBytes > MAX_STDERR_TAIL_BYTES
      ) {
        const dropped = this.stderrTail.shift();
        this.stderrTailBytes -= dropped ? dropped.length : 0;
      }
    }
  }

  _failAllPending(reason, extraData = {}) {
    const queued = this.queuedAfterInit.splice(0, this.queuedAfterInit.length);
    const entries = Array.from(this.pendingRequests.values());
    this.pendingRequests.clear();
    for (const msg of queued) {
      if (typeof msg.method === "string" && hasJsonRpcId(msg)) {
        entries.push({ id: msg.id, method: msg.method });
      }
    }
    if (entries.length === 0) {
      return;
    }
    const stderrTail = this.stderrTail.join("\n").trim();
    for (const req of entries) {
      this.onChildMessage({
        jsonrpc: "2.0",
        id: req.id,
        error: {
          code: -32000,
          message: reason,
          data: {
            method: req.method,
            ...extraData,
            ...(stderrTail ? { stderr: stderrTail } : {}),
          },
        },
      });
    }
  }

  _isCurrentOrExiting(child) {
    return this.child === child || this.exitingChild === child;
  }

  _ensureSpawned() {
    if (this.isRunning) {
      return { ok: true, child: this.child };
    }
    if (this.shuttingDown) {
      return { ok: false, code: -32000, error: "Bridge is shutting down" };
    }

    if (this.exitingChild !== null) {
      const info = this.exitingExitInfo;
      this.exitingChild = null;
      this.exitingExitInfo = null;
      const exitDesc = info?.signal ? `signal ${info.signal}` : `exit code ${info?.code ?? "unknown"}`;
      this._failAllPending(`hermes-acp exited before responding (${exitDesc})`, {
        exitCode: info?.code ?? null,
        signal: info?.signal ?? null,
      });
    }
    this.child = null;
    this.childInitialized = false;
    this.initInFlight = null;
    this.childStdinDraining = false;

    const resolved = resolveHermesAcpCommand(this.env);
    if (!resolved.command) {
      return { ok: false, code: -32002, error: resolved.error || "hermes-acp binary not found" };
    }

    this.stderrTail = [];
    this.stderrTailBytes = 0;

    let child;
    try {
      this.onLog("info", `Spawning hermes-acp: ${resolved.command} ${resolved.args.join(" ")}`.trim());
      child = spawn(resolved.command, resolved.args, spawnOptionsFor(resolved.command, this.env));
    } catch (err) {
      return { ok: false, code: -32000, error: `Failed to spawn hermes-acp: ${err.message}` };
    }

    this.child = child;
    const stderrDecoder = new StringDecoder("utf8");
    const parser = createNdjsonLineParser(
      (line) => {
        if (!this._isCurrentOrExiting(child)) {
          return;
        }
        let msg;
        try {
          msg = JSON.parse(line);
        } catch {
          this.onLog("warn", `Ignoring non-JSON line on hermes-acp stdout: ${line.slice(0, 200)}`);
          return;
        }
        if (!msg || typeof msg !== "object") {
          return;
        }

        const isMethodMessage = typeof msg.method === "string";
        const hasId = hasJsonRpcId(msg);

        // Intercept internal bridge-initiated `initialize` handshake response.
        if (
          !isMethodMessage &&
          hasId &&
          this.initInFlight &&
          this.initInFlight.child === child &&
          idKey(msg.id) === idKey(this.initInFlight.id)
        ) {
          this.initInFlight = null;
          if (msg.error) {
            this.onLog("error", `hermes-acp initialize handshake failed: ${msg.error.message || "unknown error"}`);
            this._failAllPending(
              `hermes-acp initialize failed: ${msg.error.message || "handshake error"}`,
              { initErrorCode: msg.error.code ?? null },
            );
            return;
          }
          this.childInitialized = true;
          if (this.cachedInitializedNotification && this.child === child) {
            this._writeFrame(child, this.cachedInitializedNotification, null);
          }
          const queued = this.queuedAfterInit.splice(0, this.queuedAfterInit.length);
          for (const queuedMsg of queued) {
            this._forwardReadyMessage(child, queuedMsg);
          }
          return;
        }

        if (!isMethodMessage && hasId) {
          this.pendingRequests.delete(idKey(msg.id));
        } else if (isMethodMessage && hasId) {
          this.pendingServerRequests.add(idKey(msg.id));
        }

        this.onChildMessage(msg);
      },
      {
        maxLineBytes: MAX_NDJSON_LINE_BYTES,
        onOverflow: (limit) => {
          this.onLog("error", `Dropped oversized hermes-acp stdout line exceeding ${limit} bytes`);
        },
      },
    );

    child.stdout?.on("data", (chunk) => {
      if (!this._isCurrentOrExiting(child)) return;
      parser.push(chunk);
    });
    child.stdout?.on("end", () => {
      if (!this._isCurrentOrExiting(child)) return;
      parser.flush();
    });
    child.stderr?.on("data", (chunk) => {
      if (!this._isCurrentOrExiting(child)) return;
      const text = typeof chunk === "string" ? chunk : stderrDecoder.write(chunk);
      this._recordStderr(text);
    });
    child.stderr?.on("end", () => {
      if (!this._isCurrentOrExiting(child)) return;
      this._recordStderr(stderrDecoder.end());
    });
    child.stdin?.on("error", (err) => {
      if (!this._isCurrentOrExiting(child)) return;
      this.onLog("warn", `hermes-acp stdin error: ${err.message}`);
    });

    child.on("error", (err) => {
      if (!this._isCurrentOrExiting(child)) return;
      if (this.child === child) {
        this.child = null;
      }
      if (this.exitingChild === child) {
        this.exitingChild = null;
        this.exitingExitInfo = null;
      }
      this.childInitialized = false;
      this.initInFlight = null;
      this.pendingServerRequests.clear();
      this.onLog("error", `hermes-acp process error: ${err.message}`);
      this._failAllPending(`hermes-acp process error: ${err.message}`, { errno: err.code ?? null });
    });

    child.on("exit", (code, signal) => {
      if (this.child !== child) return;
      this.child = null;
      this.exitingChild = child;
      this.exitingExitInfo = { code, signal };
      this.childInitialized = false;
      this.initInFlight = null;
      this.pendingServerRequests.clear();
      if (this.childStdinDraining) {
        this.childStdinDraining = false;
        this.onChildStdinBackpressure?.(false);
      }
    });

    child.on("close", (code, signal) => {
      if (!this._isCurrentOrExiting(child)) return;
      parser.flush();
      this._recordStderr(stderrDecoder.end());
      if (this.child === child) {
        this.child = null;
      }
      if (this.exitingChild === child) {
        this.exitingChild = null;
        this.exitingExitInfo = null;
      }
      this.childInitialized = false;
      this.initInFlight = null;
      this.pendingServerRequests.clear();
      const exitDesc = signal ? `signal ${signal}` : `exit code ${code}`;
      this.onLog("info", `hermes-acp exited (${exitDesc})`);
      this._failAllPending(`hermes-acp exited before responding (${exitDesc})`, {
        exitCode: code,
        signal,
      });
    });

    return { ok: true, child };
  }

  _startChildHandshake(child) {
    if (this.initInFlight && this.initInFlight.child === child) {
      return;
    }
    const initId = `__bridge_init_${++this.initSeq}`;
    this.initInFlight = { id: initId, child };
    const initFrame = {
      jsonrpc: "2.0",
      id: initId,
      method: "initialize",
      params: this.cachedInitParams ?? { protocolVersion: 1 },
    };
    this._writeFrame(child, initFrame, null);
  }

  _forwardReadyMessage(child, message) {
    const isMethodMessage = typeof message.method === "string";
    const hasId = hasJsonRpcId(message);
    if (isMethodMessage && hasId) {
      const reqEntry = { id: message.id, method: message.method };
      this.pendingRequests.set(idKey(message.id), reqEntry);
      this._writeFrame(child, message, reqEntry);
      return;
    }
    this._writeFrame(child, message, null);
  }

  sendToChild(message) {
    const isMethodMessage = typeof message.method === "string";
    const hasId = hasJsonRpcId(message);

    // Client response to a server-initiated request (e.g. session/request_permission).
    if (!isMethodMessage && hasId) {
      if (!this.isRunning) {
        this.onLog("warn", `Dropping client response id=${String(message.id)}: hermes-acp is not running`);
        return;
      }
      this.pendingServerRequests.delete(idKey(message.id));
      this._writeFrame(this.child, message, null);
      return;
    }

    // Client notification without id (e.g. cancel / session/cancel).
    if (isMethodMessage && !hasId) {
      if (!this.isRunning && (message.method === "cancel" || message.method === "session/cancel")) {
        this.onLog("debug", `Ignoring ${message.method} notification: hermes-acp not started`);
        return;
      }
      const spawned = this._ensureSpawned();
      if (!spawned.ok) {
        this.onLog("error", `Cannot forward notification ${message.method}: ${spawned.error}`);
        return;
      }
      if (!this.childInitialized) {
        this.queuedAfterInit.push(message);
        this._startChildHandshake(spawned.child);
        return;
      }
      this._writeFrame(spawned.child, message, null);
      return;
    }

    // Client request with method and id.
    const spawned = this._ensureSpawned();
    if (!spawned.ok) {
      this.onChildMessage({
        jsonrpc: "2.0",
        id: message.id,
        error: {
          code: spawned.code ?? -32000,
          message: spawned.error,
          data: { method: message.method },
        },
      });
      return;
    }

    if (!this.childInitialized) {
      this.queuedAfterInit.push(message);
      this._startChildHandshake(spawned.child);
      return;
    }

    this._forwardReadyMessage(spawned.child, message);
  }

  _writeFrame(child, message, reqEntry) {
    if (!child?.stdin || child.stdin.destroyed || !child.stdin.writable) {
      if (reqEntry) {
        this.pendingRequests.delete(idKey(reqEntry.id));
        this.onChildMessage({
          jsonrpc: "2.0",
          id: reqEntry.id,
          error: {
            code: -32000,
            message: "hermes-acp stdin is closed",
            data: { method: reqEntry.method },
          },
        });
      }
      return;
    }

    const serialized = `${JSON.stringify(message)}\n`;
    const ok = child.stdin.write(serialized, "utf8", (err) => {
      if (!err) {
        return;
      }
      this.onLog("error", `Failed writing to hermes-acp stdin: ${err.message}`);
      if (reqEntry && this.pendingRequests.has(idKey(reqEntry.id))) {
        this.pendingRequests.delete(idKey(reqEntry.id));
        this.onChildMessage({
          jsonrpc: "2.0",
          id: reqEntry.id,
          error: {
            code: -32000,
            message: `Failed writing to hermes-acp stdin: ${err.message}`,
            data: { method: reqEntry.method },
          },
        });
      }
    });
    if (!ok && !this.childStdinDraining) {
      this.childStdinDraining = true;
      this.onChildStdinBackpressure?.(true);
      child.stdin.once("drain", () => {
        if (this.childStdinDraining) {
          this.childStdinDraining = false;
          this.onChildStdinBackpressure?.(false);
        }
      });
    }
  }

  shutdown() {
    if (this._shutdownPromise) {
      return this._shutdownPromise;
    }
    this.shuttingDown = true;

    const child = this.child ?? this.exitingChild;
    if (!child || child.exitCode !== null || child.signalCode !== null) {
      this.child = null;
      this.exitingChild = null;
      this._shutdownPromise = Promise.resolve();
      return this._shutdownPromise;
    }

    this._shutdownPromise = new Promise((resolve) => {
      let finished = false;
      let termTimer = null;
      let killTimer = null;

      const done = () => {
        if (finished) {
          return;
        }
        finished = true;
        if (termTimer) {
          clearTimeout(termTimer);
        }
        if (killTimer) {
          clearTimeout(killTimer);
        }
        if (this.child === child) {
          this.child = null;
        }
        if (this.exitingChild === child) {
          this.exitingChild = null;
        }
        resolve();
      };

      child.once("close", done);
      child.once("exit", done);

      try {
        if (child.stdin && !child.stdin.destroyed) {
          child.stdin.end();
        }
      } catch {
        // Ignore stdin end errors during shutdown.
      }

      termTimer = setTimeout(() => {
        if (finished) {
          return;
        }
        killProcessGroup(child, "SIGTERM");
      }, this.eofGraceMs);
      if (typeof termTimer.unref === "function") {
        termTimer.unref();
      }

      killTimer = setTimeout(() => {
        if (finished) {
          return;
        }
        killProcessGroup(child, "SIGKILL");
        done();
      }, this.eofGraceMs + this.killGraceMs);
      if (typeof killTimer.unref === "function") {
        killTimer.unref();
      }
    });

    return this._shutdownPromise;
  }
}
