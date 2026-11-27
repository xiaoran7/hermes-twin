#!/usr/bin/env node
/**
 * Mock stdio JSON-RPC 2.0 `hermes-acp` server used by bridge E2E tests.
 *
 * Enforces integer `protocolVersion` during `initialize` (matching real `hermes-acp`),
 * tracks initialization count, and supports session RPCs, streaming updates,
 * bidirectional permissions, cancellation (`WAIT_CANCEL`), and crash (`CRASH_NOW`).
 */

import { spawn } from "node:child_process";
import fs from "node:fs";

function runMockServer() {
  if (process.env.MOCK_ACP_PID_FILE) {
    fs.writeFileSync(process.env.MOCK_ACP_PID_FILE, String(process.pid), "utf8");
  }

  const ignoreEof = process.env.MOCK_ACP_IGNORE_EOF === "1";

  const write = (msg) => {
    process.stdout.write(`${JSON.stringify(msg)}\n`);
  };

  let initCount = 0;
  let lastInitProtocolVersion = null;
  let currentModel = "anthropic:claude-sonnet-4";
  let currentMode = "default";
  const methodLog = [];
  const pendingApprovals = new Map();
  const cancellablePrompts = new Map();
  const noSetMethods = process.env.MOCK_ACP_NO_SET_METHODS === "1";
  const knownSessions = [
    { sessionId: "sess_42", cwd: "/srv/workspace/app", title: "Investigate deploy pipeline" },
    { sessionId: "sess_acp_1", cwd: "/srv/workspace", title: "ACP Session 1" },
  ];

  function promptTextOf(params) {
    const p = params?.prompt;
    if (typeof p === "string") {
      return p;
    }
    if (Array.isArray(p)) {
      return p.map((part) => (typeof part === "string" ? part : part?.text ?? "")).join(" ");
    }
    return "";
  }

  function handleMessage(msg) {
    // Response from client to one of our server-initiated requests.
    if (typeof msg.method !== "string" && Object.prototype.hasOwnProperty.call(msg, "id")) {
      const key = `${typeof msg.id}:${String(msg.id)}`;
      const resolver = pendingApprovals.get(key);
      if (resolver) {
        pendingApprovals.delete(key);
        resolver(msg);
      }
      return;
    }

    const method = msg.method;
    const params = msg.params ?? {};
    const id = msg.id;
    methodLog.push({ method, params });

    if (method === "initialized" || method === "notifications/initialized") {
      return;
    }

    if (method === "cancel" || method === "session/cancel") {
      const sid = params.sessionId ?? params.session_id ?? "sess_acp_1";
      const entry = cancellablePrompts.get(sid);
      if (entry) {
        cancellablePrompts.delete(sid);
        write({
          jsonrpc: "2.0",
          method: "session/update",
          params: {
            sessionId: sid,
            update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "Cancelled." } },
          },
        });
        write({ jsonrpc: "2.0", id: entry.promptId, result: { stopReason: "cancelled" } });
      }
      if (id !== undefined && id !== null) {
        write({ jsonrpc: "2.0", id, result: { cancelled: true } });
      }
      return;
    }

    switch (method) {
      case "initialize": {
        if (typeof params.protocolVersion !== "number" || !Number.isInteger(params.protocolVersion)) {
          write({
            jsonrpc: "2.0",
            id,
            error: {
              code: -32602,
              message: `protocolVersion must be an integer, got ${typeof params.protocolVersion}`,
            },
          });
          return;
        }
        initCount += 1;
        lastInitProtocolVersion = params.protocolVersion;
        write({
          jsonrpc: "2.0",
          id,
          result: {
            protocolVersion: params.protocolVersion,
            agentInfo: { name: "hermes-agent", version: "0.10.2-mock" },
            agentCapabilities: { loadSession: true },
          },
        });
        return;
      }

      case "new_session":
      case "session/new":
        if (initCount === 0) {
          write({
            jsonrpc: "2.0",
            id,
            error: { code: -32002, message: "Server not initialized" },
          });
          return;
        }
        write({
          jsonrpc: "2.0",
          id,
          result: {
            sessionId: "sess_acp_1",
            cwd: params.cwd ?? "/srv/workspace",
            models: { currentModelId: currentModel },
            modes: { currentModeId: currentMode },
            childInitCount: initCount,
            childInitProtocolVersion: lastInitProtocolVersion,
          },
        });
        return;

      case "session/list":
        if (initCount === 0) {
          write({ jsonrpc: "2.0", id, error: { code: -32002, message: "Server not initialized" } });
          return;
        }
        write({
          jsonrpc: "2.0",
          id,
          result: { sessions: knownSessions, nextCursor: null },
        });
        return;

      case "session/set_model":
        if (noSetMethods) {
          write({ jsonrpc: "2.0", id, error: { code: -32601, message: "Method not found: session/set_model" } });
          return;
        }
        currentModel = params.modelId ?? currentModel;
        write({ jsonrpc: "2.0", id, result: {} });
        return;

      case "session/set_mode":
        if (noSetMethods) {
          write({ jsonrpc: "2.0", id, error: { code: -32601, message: "Method not found: session/set_mode" } });
          return;
        }
        currentMode = params.modeId ?? currentMode;
        write({ jsonrpc: "2.0", id, result: {} });
        return;

      case "load_session":
      case "session/load":
      case "resume_session":
      case "session/resume":
      case "fork_session":
      case "session/fork":
      case "list_sessions":
      case "set_session_model":
      case "set_session_mode":
      case "set_config_option":
        if (initCount === 0) {
          write({
            jsonrpc: "2.0",
            id,
            error: { code: -32002, message: "Server not initialized" },
          });
          return;
        }
        if (method === "session/load" && params.sessionId === "sess_42") {
          write({
            jsonrpc: "2.0",
            method: "session/update",
            params: {
              sessionId: "sess_42",
              update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "Replayed sess_42" } },
            },
          });
        }
        write({
          jsonrpc: "2.0",
          id,
          result: { ok: true, echoedMethod: method, echoedParams: params, childInitCount: initCount },
        });
        return;

      case "prompt":
      case "session/prompt": {
        const sid = params.sessionId ?? params.session_id ?? "sess_acp_1";
        const text = promptTextOf(params);

        if (text.includes("CRASH_NOW")) {
          process.stderr.write("fatal mock acp crash triggered\n");
          process.exit(42);
        }

        if (text.includes("WAIT_CANCEL")) {
          cancellablePrompts.set(sid, { promptId: id });
          write({
            jsonrpc: "2.0",
            method: "session/update",
            params: {
              sessionId: sid,
              update: { sessionUpdate: "agent_thought_chunk", content: { type: "text", text: "Working..." } },
            },
          });
          return;
        }

        if (text.includes("NEED_APPROVAL")) {
          // Deliberately use numeric server id `1` to verify zero collision with client ids.
          const serverReqId = 1;
          write({
            jsonrpc: "2.0",
            method: "session/update",
            params: {
              sessionId: sid,
              update: { sessionUpdate: "agent_thought_chunk", content: { type: "text", text: "Need permission" } },
            },
          });
          pendingApprovals.set(`number:${serverReqId}`, (clientResponse) => {
            write({
              jsonrpc: "2.0",
              method: "session/update",
              params: {
                sessionId: sid,
                update: {
                  sessionUpdate: "agent_message_chunk",
                  content: { type: "text", text: `Permission outcome: ${clientResponse.result?.outcome?.optionId}` },
                },
              },
            });
            write({
              jsonrpc: "2.0",
              id,
              result: {
                stopReason: "end_turn",
                permissionOutcome: clientResponse.result?.outcome ?? null,
              },
            });
          });
          write({
            jsonrpc: "2.0",
            id: serverReqId,
            method: "session/request_permission",
            params: {
              sessionId: sid,
              toolCall: { toolCallId: "tc_perm_1", title: "Run rm -rf /tmp/demo" },
              options: [
                { optionId: "allow_once", kind: "allow_once", name: "Allow once" },
                { optionId: "deny", kind: "reject_once", name: "Deny" },
              ],
            },
          });
          return;
        }

        if (text.includes("EXIT_WITH_PIPE_HOLDER")) {
          const holder = spawn(
            process.execPath,
            [
              "-e",
              `const fs=require('node:fs'); if(process.env.MOCK_HOLDER_PID_FILE){fs.writeFileSync(process.env.MOCK_HOLDER_PID_FILE,String(process.pid));} process.on('SIGTERM',()=>{}); setInterval(()=>{},60000);`,
            ],
            { stdio: ["ignore", "inherit", "inherit"], windowsHide: true },
          );
          holder.unref();
          write({
            jsonrpc: "2.0",
            id,
            result: { stopReason: "end_turn", holderPid: holder.pid },
          });
          setTimeout(() => process.exit(0), 25);
          return;
        }

        write({
          jsonrpc: "2.0",
          method: "session/update",
          params: {
            sessionId: sid,
            update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: `Echo: ${text}` } },
          },
        });
        write({
          jsonrpc: "2.0",
          id,
          result: {
            stopReason: "end_turn",
            activeModel: currentModel,
            activeMode: currentMode,
            seenSetCalls: methodLog
              .filter((m) => m.method === "session/set_model" || m.method === "session/set_mode")
              .map((m) => ({ method: m.method, ...m.params })),
          },
        });
        return;
      }

      default:
        write({
          jsonrpc: "2.0",
          id,
          error: { code: -32601, message: `Unknown method: ${method}` },
        });
    }
  }

  let buffer = "";
  process.stdin.setEncoding("utf8");
  process.stdin.on("data", (chunk) => {
    buffer += chunk;
    let idx;
    while ((idx = buffer.indexOf("\n")) !== -1) {
      const line = buffer.slice(0, idx).replace(/\r$/, "");
      buffer = buffer.slice(idx + 1);
      if (!line.trim()) {
        continue;
      }
      handleMessage(JSON.parse(line));
    }
  });

  let keepAliveTimer = null;
  if (ignoreEof) {
    keepAliveTimer = setInterval(() => {}, 60_000);
  }

  process.stdin.on("end", () => {
    if (!ignoreEof) {
      process.exit(0);
    }
  });

  process.on("SIGTERM", () => {
    if (keepAliveTimer) {
      clearInterval(keepAliveTimer);
    }
    process.exit(0);
  });
}

if (process.argv.includes("--version")) {
  process.stdout.write("hermes-acp 0.10.2-mock\n");
  process.exit(0);
}

if (process.argv.includes("--serve")) {
  runMockServer();
}
