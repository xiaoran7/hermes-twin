/**
 * ACP session-level protocol translation for AgentHub <-> `hermes-acp`:
 * - Strips `hermes:` / `hermes_` prefixes on inbound session-scoped RPCs and restores
 *   the caller's exact sessionId prefix on outbound `session/update` and `session/request_permission`.
 * - Resolves missing or `"."` `cwd` on `session/load`, `session/resume`, and `fork_session`
 *   via `session/list` on the child (with `HERMES_DEFAULT_CWD` / `os.homedir()` / `process.cwd()` fallback).
 * - Applies AgentHub `params._meta.model` and `params._meta.permissionMode` on `session/new`
 *   and `session/prompt`, tolerating `-32601` on older or mock ACP binaries.
 */

import os from "node:os";

import { idKey } from "./acp_binary.mjs";
import { stripSessionPrefix } from "./hermes_api.mjs";

const MAX_SESSION_LIST_PAGES = 5;

export const CWD_RESOLVE_METHODS = new Set([
  "session/load",
  "load_session",
  "session/resume",
  "resume_session",
  "session/fork",
  "fork_session",
]);
export const NEW_SESSION_METHODS = new Set(["session/new", "new_session"]);
export const PROMPT_METHODS = new Set(["session/prompt", "prompt"]);
export const CANCEL_METHODS = new Set(["cancel", "session/cancel"]);

export function nonEmptyNonDot(value) {
  if (typeof value !== "string") {
    return "";
  }
  const trimmed = value.trim();
  return trimmed && trimmed !== "." ? trimmed : "";
}

export function normalizeAcpModeId(rawMode) {
  if (typeof rawMode !== "string") {
    return "";
  }
  const trimmed = rawMode.trim();
  if (!trimmed) {
    return "";
  }
  switch (trimmed) {
    case "default":
    case "ask":
    case "plan":
      return "default";
    case "acceptEdits":
    case "accept_edits":
    case "autoEdit":
    case "auto_edit":
    case "workspace_session":
      return "accept_edits";
    case "bypassPermissions":
    case "bypass_permissions":
    case "dontAsk":
    case "dont_ask":
    case "yolo":
    case "never":
    case "session":
      return "dont_ask";
    default:
      return trimmed;
  }
}

export class AcpSessionRouter {
  constructor({ env = process.env, onLog = () => {} } = {}) {
    this.env = env;
    this.onLog = onLog;
    this.sessionIdAliases = new Map();
    this.knownSessionCwds = new Map();
  }

  normalizeInboundMessage(message) {
    if (!message?.params || typeof message.params !== "object" || Array.isArray(message.params)) {
      return { message, rawSessionId: "" };
    }
    const params = { ...message.params };
    let rawSessionId = "";

    if (typeof params.sessionId === "string" && params.sessionId.trim()) {
      const clientSid = params.sessionId.trim();
      rawSessionId = stripSessionPrefix(clientSid);
      if (rawSessionId) {
        this.sessionIdAliases.set(rawSessionId, clientSid);
        params.sessionId = rawSessionId;
        if (typeof params.session_id === "string") {
          params.session_id = rawSessionId;
        }
      }
    } else if (typeof params.session_id === "string" && params.session_id.trim()) {
      const clientSid = params.session_id.trim();
      rawSessionId = stripSessionPrefix(clientSid);
      if (rawSessionId) {
        this.sessionIdAliases.set(rawSessionId, clientSid);
        params.session_id = rawSessionId;
      }
    }

    const explicitCwd = nonEmptyNonDot(params.cwd);
    if (rawSessionId && explicitCwd) {
      this.knownSessionCwds.set(rawSessionId, explicitCwd);
    }

    return { message: { ...message, params }, rawSessionId };
  }

  restoreOutboundSessionId(msg) {
    if (!msg || typeof msg !== "object") {
      return msg;
    }
    if (!msg.method && msg.result && typeof msg.result === "object" && typeof msg.result.sessionId === "string") {
      const cwd = nonEmptyNonDot(msg.result.cwd);
      const rawSid = stripSessionPrefix(msg.result.sessionId);
      if (rawSid && cwd) {
        this.knownSessionCwds.set(rawSid, cwd);
      }
    }
    if (
      (msg.method === "session/update" || msg.method === "session/request_permission") &&
      msg.params &&
      typeof msg.params === "object"
    ) {
      let updatedParams = null;
      if (typeof msg.params.sessionId === "string") {
        const mapped = this.sessionIdAliases.get(msg.params.sessionId);
        if (mapped && mapped !== msg.params.sessionId) {
          updatedParams = { ...(updatedParams ?? msg.params), sessionId: mapped };
        }
      }
      if (typeof msg.params.session_id === "string") {
        const mapped = this.sessionIdAliases.get(msg.params.session_id);
        if (mapped && mapped !== msg.params.session_id) {
          updatedParams = { ...(updatedParams ?? msg.params), session_id: mapped };
        }
      }
      if (updatedParams) {
        return { ...msg, params: updatedParams };
      }
    }
    return msg;
  }

  async resolveSessionCwd(sendInternalRpc, rawSessionId) {
    if (!rawSessionId) {
      return nonEmptyNonDot(this.env.HERMES_DEFAULT_CWD) || nonEmptyNonDot(os.homedir()) || process.cwd();
    }

    let cursor = undefined;
    for (let page = 0; page < MAX_SESSION_LIST_PAGES; page++) {
      const res = await sendInternalRpc("session/list", cursor ? { cursor } : {});
      if (res?.error || !res?.result || typeof res.result !== "object") {
        break;
      }
      const sessions = Array.isArray(res.result.sessions) ? res.result.sessions : [];
      for (const item of sessions) {
        if (!item || typeof item !== "object") {
          continue;
        }
        const itemSid = stripSessionPrefix(String(item.sessionId ?? item.session_id ?? item.id ?? ""));
        const itemCwd = nonEmptyNonDot(item.cwd);
        if (itemSid && itemCwd) {
          this.knownSessionCwds.set(itemSid, itemCwd);
        }
        if (itemSid === rawSessionId && itemCwd) {
          return itemCwd;
        }
      }
      const nextCursor = nonEmptyNonDot(res.result.nextCursor ?? res.result.next_cursor);
      if (!nextCursor || nextCursor === cursor) {
        break;
      }
      cursor = nextCursor;
    }

    return (
      nonEmptyNonDot(this.knownSessionCwds.get(rawSessionId)) ||
      nonEmptyNonDot(this.env.HERMES_DEFAULT_CWD) ||
      nonEmptyNonDot(os.homedir()) ||
      process.cwd()
    );
  }

  async applySessionMeta(state, sendInternalRpc, rawSessionId, meta, { onlyIfChanged = false } = {}) {
    if (!rawSessionId || !meta || typeof meta !== "object") {
      return { appliedModel: "", appliedMode: "" };
    }
    const requestedModel = typeof meta.model === "string" ? meta.model.trim() : "";
    const requestedMode = normalizeAcpModeId(meta.permissionMode);
    let appliedModel = "";
    let appliedMode = "";

    if (requestedModel && (!onlyIfChanged || state.appliedModel.get(rawSessionId) !== requestedModel)) {
      const res = await sendInternalRpc("session/set_model", {
        sessionId: rawSessionId,
        modelId: requestedModel,
      });
      if (!res?.error) {
        state.appliedModel.set(rawSessionId, requestedModel);
        appliedModel = requestedModel;
      } else if (res.error.code === -32601) {
        this.onLog("debug", "hermes-acp does not implement session/set_model (-32601); ignoring _meta.model");
        state.appliedModel.set(rawSessionId, requestedModel);
      } else {
        this.onLog("warn", `session/set_model (${requestedModel}) returned ${res.error.code}: ${res.error.message || ""}`);
      }
    }

    if (requestedMode && (!onlyIfChanged || state.appliedMode.get(rawSessionId) !== requestedMode)) {
      const res = await sendInternalRpc("session/set_mode", {
        sessionId: rawSessionId,
        modeId: requestedMode,
      });
      if (!res?.error) {
        state.appliedMode.set(rawSessionId, requestedMode);
        appliedMode = requestedMode;
      } else if (res.error.code === -32601) {
        this.onLog("debug", "hermes-acp does not implement session/set_mode (-32601); ignoring _meta.permissionMode");
        state.appliedMode.set(rawSessionId, requestedMode);
      } else {
        this.onLog("warn", `session/set_mode (${requestedMode}) returned ${res.error.code}: ${res.error.message || ""}`);
      }
    }

    return { appliedModel, appliedMode };
  }

  async prepareDispatch({ state, item, reqEntry, sendInternalRpc, onSettledResponse }) {
    const { message, rawSessionId } = item;
    const method = message.method;
    let outgoing = message;
    const params = outgoing.params && typeof outgoing.params === "object" ? outgoing.params : {};
    const meta = params._meta && typeof params._meta === "object" ? params._meta : null;

    if (CWD_RESOLVE_METHODS.has(method)) {
      const givenCwd = typeof params.cwd === "string" ? params.cwd.trim() : "";
      if (!givenCwd || givenCwd === ".") {
        const resolvedCwd = await this.resolveSessionCwd(sendInternalRpc, rawSessionId);
        if (state.settled) {
          return null;
        }
        outgoing = { ...outgoing, params: { ...params, cwd: resolvedCwd } };
      }
    }

    if (PROMPT_METHODS.has(method) && meta && rawSessionId) {
      await this.applySessionMeta(state, sendInternalRpc, rawSessionId, meta, { onlyIfChanged: true });
      if (state.settled) {
        return null;
      }
    }

    if (
      (method === "session/set_model" || method === "set_session_model") &&
      rawSessionId &&
      typeof (params.modelId ?? params.model) === "string"
    ) {
      state.appliedModel.set(rawSessionId, String(params.modelId ?? params.model).trim());
    } else if (
      (method === "session/set_mode" || method === "set_session_mode") &&
      rawSessionId &&
      typeof (params.modeId ?? params.mode) === "string"
    ) {
      state.appliedMode.set(rawSessionId, normalizeAcpModeId(params.modeId ?? params.mode));
    }

    if (NEW_SESSION_METHODS.has(method) && reqEntry && meta && (meta.model || meta.permissionMode)) {
      const key = idKey(outgoing.id);
      reqEntry.onResponse = async (rawResp) => {
        let finalResp = this.restoreOutboundSessionId(rawResp);
        if (!finalResp.error && finalResp.result && typeof finalResp.result === "object") {
          const createdSid = stripSessionPrefix(
            String(finalResp.result.sessionId ?? finalResp.result.session_id ?? ""),
          );
          if (createdSid) {
            const { appliedModel, appliedMode } = await this.applySessionMeta(
              state,
              sendInternalRpc,
              createdSid,
              meta,
              { onlyIfChanged: false },
            );
            if (state.settled) {
              return;
            }
            let updatedResult = finalResp.result;
            if (appliedModel && updatedResult.models && typeof updatedResult.models === "object") {
              updatedResult = {
                ...updatedResult,
                models: { ...updatedResult.models, currentModelId: appliedModel },
              };
            }
            if (appliedMode && updatedResult.modes && typeof updatedResult.modes === "object") {
              updatedResult = {
                ...updatedResult,
                modes: { ...updatedResult.modes, currentModeId: appliedMode },
              };
            }
            if (updatedResult !== finalResp.result) {
              finalResp = { ...finalResp, result: updatedResult };
            }
          }
        }
        if (state.settled) {
          return;
        }
        onSettledResponse(key, finalResp);
      };
    }

    return outgoing;
  }
}
