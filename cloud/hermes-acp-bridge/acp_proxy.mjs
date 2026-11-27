/**
 * Lazy stdio JSON-RPC 2.0 proxy for `hermes-acp` (or `hermes acp`).
 *
 * - Never spawns a child process until the first real ACP session RPC arrives.
 * - Runs the child `initialize` handshake transparently before forwarding session RPCs.
 * - Delegates session prefix aliasing, `session/list` cwd resolution, and `_meta` switches
 *   to `AcpSessionRouter`.
 * - Scopes `pendingRequests` per child instance, sweeps `-child.pid` process groups on exit
 *   and shutdown, and bounds post-exit pipe draining against grandchild pipe holders.
 */

import { StringDecoder } from "node:string_decoder";

import {
  createNdjsonLineParser,
  hasJsonRpcId,
  idKey,
  killProcessGroup,
  MAX_NDJSON_LINE_BYTES,
  probeBinaryVersion,
  resolveHermesAcpCommand,
  spawnAcpProcess,
} from "./acp_binary.mjs";
import { AcpSessionRouter, CANCEL_METHODS, normalizeAcpModeId } from "./acp_session_meta.mjs";

export {
  createNdjsonLineParser,
  hasJsonRpcId,
  idKey,
  MAX_NDJSON_LINE_BYTES,
  normalizeAcpModeId,
  probeBinaryVersion,
  resolveHermesAcpCommand,
};

const DEFAULT_SHUTDOWN_EOF_GRACE_MS = 300;
const DEFAULT_SHUTDOWN_KILL_GRACE_MS = 1500;
const DEFAULT_POST_EXIT_DRAIN_MS = 200;
const DEFAULT_INTERNAL_RPC_TIMEOUT_MS = 10_000;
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
    postExitDrainMs = DEFAULT_POST_EXIT_DRAIN_MS,
    internalRpcTimeoutMs = DEFAULT_INTERNAL_RPC_TIMEOUT_MS,
  }) {
    this.env = env;
    this.onChildMessage = onChildMessage;
    this.onLog = onLog;
    this.onChildStdinBackpressure = onChildStdinBackpressure;
    this.eofGraceMs = eofGraceMs;
    this.killGraceMs = killGraceMs;
    this.postExitDrainMs = postExitDrainMs;
    this.internalRpcTimeoutMs = internalRpcTimeoutMs;

    this.sessionRouter = new AcpSessionRouter({ env, onLog });
    this.activeState = null;
    this.drainingStates = new Set();
    this.lastSpawnedPid = null;

    this.internalSeq = 0;
    this.cachedInitParams = { protocolVersion: 1 };
    this.cachedInitializedNotification = null;
    this._drainWaiters = new Set();

    this.shuttingDown = false;
    this._shutdownPromise = null;
  }

  get child() {
    return this.activeState?.child ?? null;
  }

  get isRunning() {
    const child = this.activeState?.child ?? null;
    return child !== null && child.exitCode === null && child.signalCode === null && !this.activeState.exited;
  }

  get childPid() {
    return this.activeState?.pid ?? null;
  }

  hasPendingRequests() {
    if (
      this.activeState &&
      (this.activeState.pendingRequests.size > 0 || this.activeState.queuedAfterInit.length > 0)
    ) {
      return true;
    }
    for (const state of this.drainingStates) {
      if (state.pendingRequests.size > 0 || state.queuedAfterInit.length > 0) {
        return true;
      }
    }
    return false;
  }

  waitForPendingRequests(timeoutMs = 10_000) {
    if (!this.hasPendingRequests()) {
      return Promise.resolve();
    }
    return new Promise((resolve) => {
      const cleanup = () => {
        clearTimeout(timer);
        this._drainWaiters.delete(waiter);
      };
      const waiter = () => {
        if (!this.hasPendingRequests()) {
          cleanup();
          resolve();
        }
      };
      const timer = setTimeout(() => {
        cleanup();
        resolve();
      }, Math.max(1, timeoutMs));
      if (typeof timer.unref === "function") {
        timer.unref();
      }
      this._drainWaiters.add(waiter);
    });
  }

  _notifyDrainWaiters() {
    if (this._drainWaiters.size === 0 || this.hasPendingRequests()) {
      return;
    }
    for (const waiter of Array.from(this._drainWaiters)) {
      waiter();
    }
  }

  setInitializeParams(params) {
    this.cachedInitParams = params && typeof params === "object" ? { ...params } : { protocolVersion: 1 };
  }

  recordInitializedNotification(message) {
    this.cachedInitializedNotification = message;
    if (this.isRunning && this.activeState?.initialized) {
      this._writeFrame(this.activeState, message, null);
    }
  }

  pauseChildStdout() {
    this.activeState?.child?.stdout?.pause?.();
  }

  resumeChildStdout() {
    this.activeState?.child?.stdout?.resume?.();
  }

  _recordStderr(state, text) {
    if (!text) {
      return;
    }
    for (const rawLine of text.split(/\r?\n/)) {
      const line = rawLine.trimEnd();
      if (!line) {
        continue;
      }
      this.onLog("info", `[hermes-acp] ${line}`);
      state.stderrTail.push(line);
      state.stderrTailBytes += line.length;
      while (
        state.stderrTail.length > MAX_STDERR_TAIL_LINES ||
        state.stderrTailBytes > MAX_STDERR_TAIL_BYTES
      ) {
        const dropped = state.stderrTail.shift();
        state.stderrTailBytes -= dropped ? dropped.length : 0;
      }
    }
  }

  _settleChildState(state, reason, extraData = {}) {
    if (!state || state.settled) {
      return;
    }
    state.settled = true;
    if (state.postExitTimer) {
      clearTimeout(state.postExitTimer);
      state.postExitTimer = null;
    }
    if (this.activeState === state) {
      this.activeState = null;
    }
    this.drainingStates.delete(state);
    state.initInFlightId = null;
    state.initialized = false;
    state.pendingServerRequests.clear();

    if (state.stdinDraining) {
      state.stdinDraining = false;
      this.onChildStdinBackpressure?.(false);
    }

    for (const internal of state.internalRequests.values()) {
      clearTimeout(internal.timer);
      internal.resolve({ error: { code: -32000, message: reason } });
    }
    state.internalRequests.clear();

    const queued = state.queuedAfterInit.splice(0, state.queuedAfterInit.length);
    const entries = Array.from(state.pendingRequests.values());
    state.pendingRequests.clear();
    for (const item of queued) {
      if (typeof item.message?.method === "string" && hasJsonRpcId(item.message)) {
        entries.push({ id: item.message.id, method: item.message.method });
      }
    }

    if (entries.length > 0) {
      const stderrTail = state.stderrTail.join("\n").trim();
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

    this._notifyDrainWaiters();
  }

  _ensureSpawned() {
    if (this.isRunning) {
      return { ok: true, state: this.activeState };
    }
    if (this.shuttingDown) {
      return { ok: false, code: -32000, error: "Bridge is shutting down" };
    }

    const resolved = resolveHermesAcpCommand(this.env);
    if (!resolved.command) {
      return { ok: false, code: -32002, error: resolved.error || "hermes-acp binary not found" };
    }

    let child;
    try {
      this.onLog("info", `Spawning hermes-acp: ${resolved.command} ${resolved.args.join(" ")}`.trim());
      child = spawnAcpProcess(resolved.command, resolved.args, this.env);
    } catch (err) {
      return { ok: false, code: -32000, error: `Failed to spawn hermes-acp: ${err.message}` };
    }

    const state = {
      child,
      pid: child.pid ?? null,
      initialized: false,
      initInFlightId: null,
      queuedAfterInit: [],
      pendingRequests: new Map(),
      internalRequests: new Map(),
      pendingServerRequests: new Set(),
      appliedModel: new Map(),
      appliedMode: new Map(),
      dispatchChain: Promise.resolve(),
      stderrTail: [],
      stderrTailBytes: 0,
      stdinDraining: false,
      exited: false,
      exitInfo: null,
      stdoutEnded: false,
      settled: false,
      postExitTimer: null,
      exitWaiters: new Set(),
    };
    this.activeState = state;
    if (state.pid) {
      this.lastSpawnedPid = state.pid;
    }

    const stderrDecoder = new StringDecoder("utf8");
    const parser = createNdjsonLineParser(
      (line) => {
        if (!state.settled) {
          this._handleChildStdoutLine(state, line);
        }
      },
      {
        maxLineBytes: MAX_NDJSON_LINE_BYTES,
        onOverflow: (limit) => {
          this.onLog("error", `Dropped oversized hermes-acp stdout line exceeding ${limit} bytes`);
        },
      },
    );

    const finalizeAfterExitAndStdout = () => {
      if (state.settled) {
        return;
      }
      parser.flush();
      this._recordStderr(state, stderrDecoder.end());
      killProcessGroup(state.pid ?? child, "SIGKILL");
      const info = state.exitInfo ?? { code: child.exitCode, signal: child.signalCode };
      const exitDesc = info.signal ? `signal ${info.signal}` : `exit code ${info.code}`;
      this.onLog("info", `hermes-acp exited (${exitDesc})`);
      this._settleChildState(state, `hermes-acp exited before responding (${exitDesc})`, {
        exitCode: info.code ?? null,
        signal: info.signal ?? null,
      });
      for (const fn of Array.from(state.exitWaiters)) {
        fn();
      }
      state.exitWaiters.clear();
    };

    const onStdoutEnd = () => {
      if (state.settled) return;
      state.stdoutEnded = true;
      parser.flush();
      if (state.exited) {
        finalizeAfterExitAndStdout();
      }
    };

    child.stdout?.on("data", (chunk) => {
      if (!state.settled) parser.push(chunk);
    });
    child.stdout?.on("end", onStdoutEnd);
    child.stdout?.on("close", onStdoutEnd);
    child.stderr?.on("data", (chunk) => {
      if (!state.settled) {
        this._recordStderr(state, typeof chunk === "string" ? chunk : stderrDecoder.write(chunk));
      }
    });
    child.stderr?.on("end", () => {
      if (!state.settled) this._recordStderr(state, stderrDecoder.end());
    });
    child.stdin?.on("error", (err) => {
      if (!state.settled) this.onLog("warn", `hermes-acp stdin error: ${err.message}`);
    });

    child.on("error", (err) => {
      if (state.settled) return;
      this.onLog("error", `hermes-acp process error: ${err.message}`);
      killProcessGroup(state.pid ?? child, "SIGKILL");
      this._settleChildState(state, `hermes-acp process error: ${err.message}`, { errno: err.code ?? null });
      for (const fn of Array.from(state.exitWaiters)) fn();
      state.exitWaiters.clear();
    });

    child.on("exit", (code, signal) => {
      if (state.settled) return;
      state.exited = true;
      state.exitInfo = { code, signal };
      if (this.activeState === state) {
        this.activeState = null;
      }
      this.drainingStates.add(state);
      state.initialized = false;
      state.initInFlightId = null;
      state.pendingServerRequests.clear();
      if (state.stdinDraining) {
        state.stdinDraining = false;
        this.onChildStdinBackpressure?.(false);
      }

      // Sweep any remaining processes in the detached process group (`-pid`).
      killProcessGroup(state.pid ?? child, "SIGTERM");

      if (state.stdoutEnded) {
        finalizeAfterExitAndStdout();
        return;
      }

      // Bound post-exit stdout wait so grandchild pipe holders cannot hang RPCs forever.
      state.postExitTimer = setTimeout(() => {
        if (state.settled) return;
        killProcessGroup(state.pid ?? child, "SIGKILL");
        try {
          child.stdout?.destroy();
          child.stderr?.destroy();
        } catch {
          // Ignore stream destroy errors.
        }
        finalizeAfterExitAndStdout();
      }, this.postExitDrainMs);
      if (typeof state.postExitTimer.unref === "function") {
        state.postExitTimer.unref();
      }
    });

    child.on("close", (code, signal) => {
      if (state.settled) return;
      state.exited = true;
      state.stdoutEnded = true;
      if (!state.exitInfo) {
        state.exitInfo = { code, signal };
      }
      finalizeAfterExitAndStdout();
    });

    return { ok: true, state };
  }

  _handleChildStdoutLine(state, line) {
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

    if (!isMethodMessage && hasId) {
      const key = idKey(msg.id);

      if (state.initInFlightId !== null && key === idKey(state.initInFlightId)) {
        state.initInFlightId = null;
        if (msg.error) {
          this.onLog("error", `hermes-acp initialize handshake failed: ${msg.error.message || "unknown error"}`);
          this._settleChildState(
            state,
            `hermes-acp initialize failed: ${msg.error.message || "handshake error"}`,
            { initErrorCode: msg.error.code ?? null },
          );
          return;
        }
        state.initialized = true;
        if (this.cachedInitializedNotification && this.activeState === state) {
          this._writeFrame(state, this.cachedInitializedNotification, null);
        }
        for (const item of state.queuedAfterInit.splice(0, state.queuedAfterInit.length)) {
          this._dispatchReadyItem(state, item);
        }
        return;
      }

      const internal = state.internalRequests.get(key);
      if (internal) {
        state.internalRequests.delete(key);
        clearTimeout(internal.timer);
        internal.resolve(msg);
        return;
      }

      const pending = state.pendingRequests.get(key);
      if (pending && typeof pending.onResponse === "function") {
        void pending.onResponse(msg);
        return;
      }
      state.pendingRequests.delete(key);
      this.onChildMessage(this.sessionRouter.restoreOutboundSessionId(msg));
      this._notifyDrainWaiters();
      return;
    }

    if (isMethodMessage && hasId) {
      state.pendingServerRequests.add(idKey(msg.id));
    }
    this.onChildMessage(this.sessionRouter.restoreOutboundSessionId(msg));
  }

  _startChildHandshake(state) {
    if (state.initInFlightId !== null) {
      return;
    }
    const initId = `__bridge_init_${++this.internalSeq}`;
    state.initInFlightId = initId;
    this._writeFrame(
      state,
      { jsonrpc: "2.0", id: initId, method: "initialize", params: this.cachedInitParams ?? { protocolVersion: 1 } },
      null,
    );
  }

  _sendInternalRpc(state, method, params) {
    if (state.settled || state.exited) {
      return Promise.resolve({ error: { code: -32000, message: "hermes-acp is not running" } });
    }
    const rpcId = `__bridge_rpc_${++this.internalSeq}`;
    const key = idKey(rpcId);
    return new Promise((resolve) => {
      const timer = setTimeout(() => {
        state.internalRequests.delete(key);
        resolve({ error: { code: -32000, message: `${method} timed out` } });
      }, this.internalRpcTimeoutMs);
      if (typeof timer.unref === "function") {
        timer.unref();
      }
      state.internalRequests.set(key, { id: rpcId, method, resolve, timer });
      this._writeFrame(state, { jsonrpc: "2.0", id: rpcId, method, params }, null, () => {
        const entry = state.internalRequests.get(key);
        if (entry) {
          state.internalRequests.delete(key);
          clearTimeout(entry.timer);
          entry.resolve({ error: { code: -32000, message: "hermes-acp stdin closed" } });
        }
      });
    });
  }

  _dispatchReadyItem(state, item) {
    const { message } = item;
    const method = message.method;
    const hasId = hasJsonRpcId(message);

    if (!hasId && CANCEL_METHODS.has(method)) {
      this._writeFrame(state, message, null);
      return;
    }

    let reqEntry = null;
    if (typeof method === "string" && hasId) {
      const key = idKey(message.id);
      reqEntry = state.pendingRequests.get(key);
      if (!reqEntry) {
        reqEntry = { id: message.id, method };
        state.pendingRequests.set(key, reqEntry);
      }
    }

    state.dispatchChain = state.dispatchChain
      .then(async () => {
        if (state.settled) return;
        const outgoing = await this.sessionRouter.prepareDispatch({
          state,
          item,
          reqEntry,
          sendInternalRpc: (rpcMethod, rpcParams) => this._sendInternalRpc(state, rpcMethod, rpcParams),
          onSettledResponse: (key, finalResp) => {
            state.pendingRequests.delete(key);
            this.onChildMessage(finalResp);
            this._notifyDrainWaiters();
          },
        });
        if (outgoing && !state.settled) {
          this._writeFrame(state, outgoing, reqEntry);
        }
      })
      .catch((err) => {
        this.onLog("error", `Unexpected dispatch error on ${method}: ${err?.message || String(err)}`);
      });
  }

  sendToChild(rawMessage) {
    const isMethodMessage = typeof rawMessage.method === "string";
    const hasId = hasJsonRpcId(rawMessage);

    if (!isMethodMessage && hasId) {
      if (!this.isRunning || !this.activeState) {
        this.onLog("warn", `Dropping client response id=${String(rawMessage.id)}: hermes-acp is not running`);
        return;
      }
      this.activeState.pendingServerRequests.delete(idKey(rawMessage.id));
      this._writeFrame(this.activeState, rawMessage, null);
      return;
    }

    const normalized = this.sessionRouter.normalizeInboundMessage(rawMessage);
    const { message } = normalized;

    if (isMethodMessage && !hasId) {
      if (!this.isRunning && CANCEL_METHODS.has(message.method)) {
        this.onLog("debug", `Ignoring ${message.method} notification: hermes-acp not started`);
        return;
      }
      const spawned = this._ensureSpawned();
      if (!spawned.ok) {
        this.onLog("error", `Cannot forward notification ${message.method}: ${spawned.error}`);
        return;
      }
      if (!spawned.state.initialized) {
        spawned.state.queuedAfterInit.push(normalized);
        this._startChildHandshake(spawned.state);
        return;
      }
      this._dispatchReadyItem(spawned.state, normalized);
      return;
    }

    const spawned = this._ensureSpawned();
    if (!spawned.ok) {
      this.onChildMessage({
        jsonrpc: "2.0",
        id: message.id,
        error: { code: spawned.code ?? -32000, message: spawned.error, data: { method: message.method } },
      });
      return;
    }

    const { state } = spawned;
    state.pendingRequests.set(idKey(message.id), { id: message.id, method: message.method });
    if (!state.initialized) {
      state.queuedAfterInit.push(normalized);
      this._startChildHandshake(state);
      return;
    }
    this._dispatchReadyItem(state, normalized);
  }

  _writeFrame(state, message, reqEntry, onClosed = null) {
    const child = state?.child;
    const failEntry = (errMsg) => {
      if (reqEntry && state.pendingRequests.has(idKey(reqEntry.id))) {
        state.pendingRequests.delete(idKey(reqEntry.id));
        this.onChildMessage({
          jsonrpc: "2.0",
          id: reqEntry.id,
          error: { code: -32000, message: errMsg, data: { method: reqEntry.method } },
        });
        this._notifyDrainWaiters();
      }
    };

    if (!child?.stdin || child.stdin.destroyed || !child.stdin.writable) {
      onClosed?.();
      failEntry("hermes-acp stdin is closed");
      return;
    }

    const ok = child.stdin.write(`${JSON.stringify(message)}\n`, "utf8", (err) => {
      if (err) {
        this.onLog("error", `Failed writing to hermes-acp stdin: ${err.message}`);
        onClosed?.();
        failEntry(`Failed writing to hermes-acp stdin: ${err.message}`);
      }
    });
    if (!ok && !state.stdinDraining) {
      state.stdinDraining = true;
      this.onChildStdinBackpressure?.(true);
      child.stdin.once("drain", () => {
        if (state.stdinDraining) {
          state.stdinDraining = false;
          this.onChildStdinBackpressure?.(false);
        }
      });
    }
  }

  _shutdownOneState(state) {
    if (!state || state.settled) {
      if (state?.pid) killProcessGroup(state.pid, "SIGKILL");
      return Promise.resolve();
    }
    const { child, pid } = state;
    if (!child || ((child.exitCode !== null || child.signalCode !== null) && state.stdoutEnded)) {
      killProcessGroup(pid ?? child, "SIGKILL");
      this._settleChildState(state, "Bridge shut down");
      return Promise.resolve();
    }

    return new Promise((resolve) => {
      let finished = false;
      let termTimer = null;
      let killTimer = null;

      const done = () => {
        if (finished) return;
        finished = true;
        if (termTimer) clearTimeout(termTimer);
        if (killTimer) clearTimeout(killTimer);
        killProcessGroup(pid ?? child, "SIGKILL");
        this._settleChildState(state, "Bridge shut down");
        resolve();
      };

      state.exitWaiters.add(done);
      child.once("close", done);
      try {
        if (child.stdin && !child.stdin.destroyed) child.stdin.end();
      } catch {
        // Ignore stdin end errors during shutdown.
      }

      if (state.exited || child.exitCode !== null || child.signalCode !== null) {
        killProcessGroup(pid ?? child, "SIGTERM");
      } else {
        termTimer = setTimeout(() => {
          if (!finished) killProcessGroup(pid ?? child, "SIGTERM");
        }, this.eofGraceMs);
        termTimer.unref?.();
      }

      killTimer = setTimeout(() => {
        if (finished) return;
        killProcessGroup(pid ?? child, "SIGKILL");
        try {
          child.stdout?.destroy();
          child.stderr?.destroy();
        } catch {
          // Ignore destroy errors.
        }
        done();
      }, this.eofGraceMs + this.killGraceMs);
      killTimer.unref?.();
    });
  }

  shutdown() {
    if (this._shutdownPromise) {
      return this._shutdownPromise;
    }
    this.shuttingDown = true;
    const states = new Set([...(this.activeState ? [this.activeState] : []), ...this.drainingStates]);
    if (states.size === 0) {
      if (this.lastSpawnedPid) killProcessGroup(this.lastSpawnedPid, "SIGKILL");
      this._shutdownPromise = Promise.resolve();
      return this._shutdownPromise;
    }
    this._shutdownPromise = Promise.all(Array.from(states, (st) => this._shutdownOneState(st))).then(() => {});
    return this._shutdownPromise;
  }
}
