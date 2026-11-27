/**
 * HTTP client for the Hermes Gateway API server (default http://127.0.0.1:8642)
 * with optional configurable Hermes Dashboard fallback URL and Bearer auth.
 */

import { normalizeTimestamp } from "./history_mapper.mjs";

export const DEFAULT_HERMES_GATEWAY_URL = "http://127.0.0.1:8642";
export const DEFAULT_API_TIMEOUT_MS = 5000;
export const MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
export const MAX_SESSIONS_LIMIT = 500;
export const MAX_MESSAGES_LIMIT = 1000;
const MAX_PROVIDERS = 100;
const MAX_MODELS_PER_PROVIDER = 200;
const MAX_TOTAL_MODELS = 1000;

export class HermesApiError extends Error {
  constructor(message, { status = null, url = null, body = null, cause = null } = {}) {
    super(message, cause ? { cause } : undefined);
    this.name = "HermesApiError";
    this.status = status;
    this.url = url;
    this.body = body;
  }
}

/**
 * Strip AgentHub's optional `hermes:` or `hermes_` plugin prefix while preserving
 * internal colons and underscores inside the session ID.
 */
export function stripSessionPrefix(sessionId) {
  if (typeof sessionId !== "string") {
    return "";
  }
  const trimmed = sessionId.trim();
  if (trimmed.startsWith("hermes:")) {
    return trimmed.slice("hermes:".length).trim();
  }
  if (trimmed.startsWith("hermes_")) {
    return trimmed.slice("hermes_".length).trim();
  }
  return trimmed;
}

function validateAndNormalizeBaseUrl(raw, { required = false, fieldName = "URL" } = {}) {
  if (raw === undefined || raw === null) {
    if (required) {
      throw new HermesApiError(`Missing ${fieldName}`);
    }
    return "";
  }
  if (typeof raw !== "string") {
    throw new HermesApiError(`Invalid ${fieldName}: must be a string`);
  }
  const trimmed = raw.trim();
  if (!trimmed || trimmed.toLowerCase() === "none") {
    if (required) {
      throw new HermesApiError(`Missing ${fieldName}`);
    }
    return "";
  }
  let parsed;
  try {
    parsed = new URL(trimmed);
  } catch (err) {
    throw new HermesApiError(`Invalid ${fieldName}: malformed URL`, { cause: err });
  }
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new HermesApiError(`Unsupported URL scheme for ${fieldName}: ${parsed.protocol}`);
  }
  if (parsed.username || parsed.password) {
    throw new HermesApiError(`Invalid ${fieldName}: embedded credentials are not allowed`);
  }
  parsed.search = "";
  parsed.hash = "";
  const normalizedPath = parsed.pathname.replace(/\/+$/, "");
  return `${parsed.origin}${normalizedPath}`;
}

function joinBaseAndPath(baseUrl, relPath) {
  const baseParsed = new URL(baseUrl);
  const baseWithSlash = `${baseParsed.origin}${baseParsed.pathname.replace(/\/+$/, "")}/`;
  const cleanRel = String(relPath ?? "").replace(/^\/+/, "");
  const resolved = new URL(cleanRel, baseWithSlash);
  if (resolved.origin !== baseParsed.origin) {
    throw new HermesApiError("Resolved request URL escaped configured origin");
  }
  const expectedPrefix = baseParsed.pathname.replace(/\/+$/, "");
  if (expectedPrefix && !resolved.pathname.startsWith(`${expectedPrefix}/`) && resolved.pathname !== expectedPrefix) {
    throw new HermesApiError("Resolved request URL escaped configured base path");
  }
  return resolved;
}

function nonEmptyString(value) {
  if (typeof value !== "string") {
    return undefined;
  }
  const trimmed = value.trim();
  return trimmed.length > 0 ? trimmed : undefined;
}

/** Extracts a non-empty string strictly from string or finite number primitives (never `[object Object]`). */
function primitiveIdString(value) {
  if (typeof value === "string") {
    const trimmed = value.trim();
    return trimmed.length > 0 ? trimmed : undefined;
  }
  if (typeof value === "number" && Number.isFinite(value)) {
    return String(value);
  }
  return undefined;
}

function parseBoundedInt(raw, fallback, { min = 1, max = Number.MAX_SAFE_INTEGER } = {}) {
  const n = Number(raw);
  if (!Number.isFinite(n)) {
    return fallback;
  }
  const floored = Math.floor(n);
  if (floored < min) {
    return fallback >= min ? Math.min(fallback, max) : min;
  }
  return Math.min(floored, max);
}

function parseNonNegativeInt(raw, fallback = 0) {
  const n = Number(raw);
  return Number.isFinite(n) && n >= 0 ? Math.min(Math.floor(n), Number.MAX_SAFE_INTEGER) : fallback;
}

function shouldFallbackToDashboard(err) {
  if (!err || !(err instanceof HermesApiError)) {
    return true;
  }
  // Network/timeout errors have status === null; 5xx errors are transient server failures.
  // Never mask 4xx auth/validation/not-found errors by falling back to dashboard.
  if (err.status === null || err.status === undefined) {
    return true;
  }
  return typeof err.status === "number" && err.status >= 500;
}

async function readBoundedResponseText(response, maxBytes, urlForError) {
  const contentLengthHeader = response.headers?.get?.("content-length");
  if (contentLengthHeader !== null && contentLengthHeader !== undefined) {
    const declared = Number(contentLengthHeader);
    if (Number.isFinite(declared) && declared > maxBytes) {
      try {
        await response.body?.cancel?.();
      } catch {
        // Ignore cancellation failures on already-closed streams.
      }
      throw new HermesApiError(`Hermes response exceeded ${maxBytes} byte limit`, {
        status: response.status ?? null,
        url: urlForError,
      });
    }
  }

  if (response.body && typeof response.body.getReader === "function") {
    const reader = response.body.getReader();
    const chunks = [];
    let totalBytes = 0;
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) {
          break;
        }
        if (value) {
          totalBytes += value.byteLength;
          if (totalBytes > maxBytes) {
            try {
              await reader.cancel();
            } catch {
              // Ignore cancel errors.
            }
            throw new HermesApiError(`Hermes response exceeded ${maxBytes} byte limit`, {
              status: response.status ?? null,
              url: urlForError,
            });
          }
          chunks.push(Buffer.from(value.buffer, value.byteOffset, value.byteLength));
        }
      }
    } finally {
      reader.releaseLock?.();
    }
    return Buffer.concat(chunks, totalBytes).toString("utf8");
  }

  const text = await response.text();
  if (Buffer.byteLength(text, "utf8") > maxBytes) {
    throw new HermesApiError(`Hermes response exceeded ${maxBytes} byte limit`, {
      status: response.status ?? null,
      url: urlForError,
    });
  }
  return text;
}

function extractSessionCwd(row, defaultCwd) {
  const direct = nonEmptyString(row.cwd);
  if (direct) {
    return direct;
  }
  let modelConfig = row.model_config;
  if (typeof modelConfig === "string") {
    try {
      modelConfig = JSON.parse(modelConfig);
    } catch {
      modelConfig = null;
    }
  }
  if (modelConfig && typeof modelConfig === "object") {
    const nested = nonEmptyString(modelConfig.cwd);
    if (nested) {
      return nested;
    }
  }
  return defaultCwd;
}

function deriveSessionStatus(row) {
  if (row.status && typeof row.status === "object") {
    const t = nonEmptyString(row.status.type)?.toLowerCase() ?? "";
    if (t === "running" || t === "active" || t === "busy") {
      return "running";
    }
  }
  if (typeof row.status === "string") {
    const s = row.status.trim().toLowerCase();
    if (s === "running" || s === "active" || s === "busy") {
      return "running";
    }
  }
  if (
    row.is_running === true ||
    row.running === true ||
    row.busy === true ||
    row.active_turn === true ||
    row.is_active_turn === true
  ) {
    return "running";
  }
  return "idle";
}

function mapSessionRow(row, defaultCwd) {
  if (!row || typeof row !== "object") {
    return null;
  }
  if (row.hidden === true || row.archived === true || row.is_internal_child === true) {
    return null;
  }
  const id = primitiveIdString(row.id) ?? primitiveIdString(row.session_id);
  if (!id) {
    return null;
  }
  const title = nonEmptyString(row.title) ?? nonEmptyString(row.preview);
  const updatedAt = normalizeTimestamp(row.last_active ?? row.updated_at ?? row.started_at);
  const model = nonEmptyString(row.model);
  return {
    id,
    ...(title ? { title } : {}),
    cwd: extractSessionCwd(row, defaultCwd),
    ...(updatedAt ? { updated_at: updatedAt } : {}),
    status: { type: deriveSessionStatus(row) },
    resumable: true,
    ...(model ? { model } : {}),
  };
}

function extractModelsFromOptionsPayload(payload) {
  if (!payload || typeof payload !== "object") {
    return [];
  }
  const models = [];
  const seen = new Set();

  const pushModel = (entry) => {
    if (!entry.id || seen.has(entry.id) || models.length >= MAX_TOTAL_MODELS) {
      return;
    }
    seen.add(entry.id);
    models.push(entry);
  };

  const providers = Array.isArray(payload.providers) ? payload.providers.slice(0, MAX_PROVIDERS) : [];
  for (const row of providers) {
    if (!row || typeof row !== "object") {
      continue;
    }
    if (row.authenticated === false || row.configured === false) {
      continue;
    }
    const providerSlug = primitiveIdString(row.slug) ?? primitiveIdString(row.provider) ?? "";
    const providerLabel = nonEmptyString(row.name) ?? providerSlug;
    const rawModels = Array.isArray(row.models) ? row.models.slice(0, MAX_MODELS_PER_PROVIDER) : [];

    for (const item of rawModels) {
      let modelName = "";
      let explicitDisplay = "";
      let itemProvider = providerSlug;
      if (typeof item === "string") {
        modelName = item.trim();
      } else if (item && typeof item === "object") {
        modelName =
          primitiveIdString(item.id) ??
          primitiveIdString(item.model) ??
          primitiveIdString(item.name) ??
          "";
        explicitDisplay = nonEmptyString(item.display_name) ?? nonEmptyString(item.label) ?? "";
        const overrideProvider = primitiveIdString(item.provider);
        if (overrideProvider) {
          itemProvider = overrideProvider;
        }
      }
      if (!modelName) {
        continue;
      }
      const id =
        itemProvider && !modelName.startsWith(`${itemProvider}:`)
          ? `${itemProvider}:${modelName}`
          : modelName;
      const displayName =
        explicitDisplay || (providerLabel ? `${providerLabel} · ${modelName}` : modelName);

      pushModel({
        id,
        name: modelName,
        display_name: displayName,
        ...(itemProvider ? { provider: itemProvider } : {}),
      });
    }
  }

  // Ensure the configured current model is represented even if provider catalogs were empty.
  const currentModel = primitiveIdString(payload.model);
  const currentProvider = primitiveIdString(payload.provider);
  if (currentModel) {
    const id =
      currentProvider && !currentModel.startsWith(`${currentProvider}:`)
        ? `${currentProvider}:${currentModel}`
        : currentModel;
    pushModel({
      id,
      name: currentModel,
      display_name: currentProvider ? `${currentProvider} · ${currentModel}` : currentModel,
      ...(currentProvider ? { provider: currentProvider } : {}),
    });
  }

  return models;
}

function extractModelsFromV1Payload(payload) {
  const rows = Array.isArray(payload?.data)
    ? payload.data.slice(0, MAX_TOTAL_MODELS)
    : Array.isArray(payload)
      ? payload.slice(0, MAX_TOTAL_MODELS)
      : [];
  const models = [];
  const seen = new Set();

  for (const row of rows) {
    if (!row || typeof row !== "object") {
      continue;
    }
    const id = primitiveIdString(row.id);
    if (!id || seen.has(id)) {
      continue;
    }
    seen.add(id);
    const root = primitiveIdString(row.root);
    const name = root ?? id;
    const displayName =
      nonEmptyString(row.display_name) ??
      (root && root !== id ? `${id} (${root})` : id);
    const provider = primitiveIdString(row.provider) ?? primitiveIdString(row.owned_by);
    models.push({
      id,
      name,
      display_name: displayName,
      ...(provider ? { provider } : {}),
    });
  }
  return models;
}

function sortableOrderValue(row) {
  if (!row || typeof row !== "object") {
    return null;
  }
  if (typeof row.id === "number" && Number.isFinite(row.id)) {
    return row.id;
  }
  if (typeof row.timestamp === "number" && Number.isFinite(row.timestamp)) {
    return row.timestamp > 1e12 ? row.timestamp : row.timestamp * 1000;
  }
  if (typeof row.timestamp === "string" && row.timestamp.trim()) {
    const ms = Date.parse(row.timestamp.trim());
    if (Number.isFinite(ms)) {
      return ms;
    }
  }
  return null;
}

function rowsLookChronologicallyDescending(rows) {
  if (rows.length < 2) {
    return false;
  }
  const first = sortableOrderValue(rows[0]);
  const last = sortableOrderValue(rows[rows.length - 1]);
  return first !== null && last !== null && first > last;
}

export class HermesApiClient {
  constructor(options = {}) {
    const rawGateway = options.gatewayUrl ?? DEFAULT_HERMES_GATEWAY_URL;
    this.gatewayUrl =
      validateAndNormalizeBaseUrl(rawGateway, { required: false, fieldName: "gatewayUrl" }) ||
      DEFAULT_HERMES_GATEWAY_URL;
    this.dashboardUrl = validateAndNormalizeBaseUrl(options.dashboardUrl ?? "", {
      required: false,
      fieldName: "dashboardUrl",
    });
    this.apiKey = nonEmptyString(options.apiKey) ?? "";
    this.timeoutMs = parseBoundedInt(options.timeoutMs, DEFAULT_API_TIMEOUT_MS, { min: 50, max: 120_000 });
    this.maxResponseBytes = parseBoundedInt(options.maxResponseBytes, MAX_RESPONSE_BYTES, {
      min: 1024,
      max: MAX_RESPONSE_BYTES,
    });
    this.defaultCwd = nonEmptyString(options.defaultCwd) ?? ".";
    this.fetchImpl = options.fetchImpl ?? globalThis.fetch;
  }

  _hasDistinctDashboard() {
    return Boolean(this.dashboardUrl && this.dashboardUrl !== this.gatewayUrl);
  }

  async _fetchJsonOnce(baseUrl, relPath, query) {
    const url = joinBaseAndPath(baseUrl, relPath);
    if (query && typeof query === "object") {
      for (const [k, v] of Object.entries(query)) {
        if (v !== undefined && v !== null && v !== "") {
          url.searchParams.set(k, String(v));
        }
      }
    }

    const headers = { Accept: "application/json" };
    if (this.apiKey) {
      headers.Authorization = `Bearer ${this.apiKey}`;
    }

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(new Error("Request timed out")), this.timeoutMs);
    if (typeof timer.unref === "function") {
      timer.unref();
    }

    try {
      const response = await this.fetchImpl(url.toString(), {
        method: "GET",
        headers,
        redirect: "error",
        signal: controller.signal,
      });
      const rawText = await readBoundedResponseText(response, this.maxResponseBytes, url.toString());
      if (!response.ok) {
        throw new HermesApiError(
          `Hermes HTTP ${response.status} on ${url.pathname}`,
          { status: response.status, url: url.toString(), body: rawText.slice(0, 512) },
        );
      }
      try {
        return { data: rawText ? JSON.parse(rawText) : {}, baseUrl };
      } catch (parseErr) {
        throw new HermesApiError(
          `Invalid JSON response on ${url.pathname}`,
          { status: response.status, url: url.toString(), body: rawText.slice(0, 512), cause: parseErr },
        );
      }
    } catch (err) {
      if (err instanceof HermesApiError) {
        throw err;
      }
      const reason = err?.name === "AbortError" ? `timed out after ${this.timeoutMs}ms` : err?.message || String(err);
      throw new HermesApiError(`Failed to reach Hermes on ${url.pathname}: ${reason}`, {
        url: url.toString(),
        cause: err,
      });
    } finally {
      clearTimeout(timer);
    }
  }

  async requestJson(path, { query = null, allowDashboardFallback = true, dashboardPath = null } = {}) {
    try {
      return await this._fetchJsonOnce(this.gatewayUrl, path, query);
    } catch (primaryErr) {
      if (!allowDashboardFallback || !this._hasDistinctDashboard() || !shouldFallbackToDashboard(primaryErr)) {
        throw primaryErr;
      }
      try {
        return await this._fetchJsonOnce(this.dashboardUrl, dashboardPath ?? path, query);
      } catch {
        throw primaryErr;
      }
    }
  }

  async checkHealth() {
    const evaluateHealthPayload = (data, baseUrl) => {
      const status = nonEmptyString(data?.status) ?? (data?.ok === true ? "ok" : null);
      const ok = status === "ok" || status === "healthy" || data?.ok === true;
      return {
        ok,
        version: nonEmptyString(data?.version) ?? null,
        status,
        baseUrl,
        error: ok ? null : `Unexpected health payload: ${JSON.stringify(data).slice(0, 200)}`,
      };
    };

    try {
      const { data, baseUrl } = await this._fetchJsonOnce(this.gatewayUrl, "/health", null);
      return evaluateHealthPayload(data, baseUrl);
    } catch (primaryErr) {
      if (this._hasDistinctDashboard() && shouldFallbackToDashboard(primaryErr)) {
        try {
          const { data, baseUrl } = await this._fetchJsonOnce(this.dashboardUrl, "/api/health", null);
          return evaluateHealthPayload(data, baseUrl);
        } catch (dashApiErr) {
          if (dashApiErr instanceof HermesApiError && dashApiErr.status === 404) {
            try {
              const { data, baseUrl } = await this._fetchJsonOnce(this.dashboardUrl, "/health", null);
              return evaluateHealthPayload(data, baseUrl);
            } catch {
              // Fall through to report primaryErr.
            }
          }
        }
      }
      return {
        ok: false,
        version: null,
        status: null,
        baseUrl: null,
        error: primaryErr?.message || String(primaryErr),
      };
    }
  }

  async listSessions({ limit = 50, offset = 0, source } = {}) {
    const boundedLimit = parseBoundedInt(limit, 50, { min: 1, max: MAX_SESSIONS_LIMIT });
    const boundedOffset = parseNonNegativeInt(offset, 0);
    const { data } = await this.requestJson("/api/sessions", {
      query: {
        limit: boundedLimit,
        offset: boundedOffset,
        ...(typeof source === "string" && source.trim() ? { source: source.trim() } : {}),
      },
    });
    const rawRows = Array.isArray(data?.data)
      ? data.data
      : Array.isArray(data?.sessions)
        ? data.sessions
        : Array.isArray(data)
          ? data
          : [];
    return rawRows
      .slice(0, MAX_SESSIONS_LIMIT)
      .map((row) => mapSessionRow(row, this.defaultCwd))
      .filter((item) => item !== null);
  }

  async getSessionMessages(rawSessionId, { limit = 500, offset = 0, order = "latest" } = {}) {
    const sessionId = stripSessionPrefix(rawSessionId);
    if (!sessionId) {
      throw new HermesApiError("Missing sessionId", { status: 400 });
    }
    const boundedLimit = parseBoundedInt(limit, 500, { min: 1, max: MAX_MESSAGES_LIMIT });
    const boundedOffset = parseNonNegativeInt(offset, 0);
    const normalizedOrder = order === "oldest" ? "oldest" : "latest";
    const encodedId = encodeURIComponent(sessionId);
    const { data } = await this.requestJson(`/api/sessions/${encodedId}/messages`, {
      query: {
        limit: boundedLimit,
        offset: boundedOffset,
        order: normalizedOrder,
        include_compacted: "1",
      },
    });
    const rawRows = Array.isArray(data?.data)
      ? data.data
      : Array.isArray(data?.messages)
        ? data.messages
        : Array.isArray(data)
          ? data
          : [];
    const boundedRows = rawRows.slice(0, MAX_MESSAGES_LIMIT);

    if (normalizedOrder === "latest") {
      const responseOrder = nonEmptyString(data?.pagination?.order)?.toLowerCase();
      if (responseOrder === "oldest" || responseOrder === "asc" || responseOrder === "ascending") {
        return boundedRows;
      }
      if (
        responseOrder === "desc" ||
        responseOrder === "descending" ||
        rowsLookChronologicallyDescending(boundedRows)
      ) {
        return boundedRows.slice().reverse();
      }
    }
    return boundedRows;
  }

  async listModels() {
    let optionsError = null;
    try {
      const { data } = await this.requestJson("/api/model/options");
      const models = extractModelsFromOptionsPayload(data);
      if (models.length > 0) {
        return models;
      }
    } catch (err) {
      optionsError = err;
    }

    try {
      const { data } = await this.requestJson("/v1/models");
      return extractModelsFromV1Payload(data);
    } catch (fallbackErr) {
      if (optionsError) {
        throw new HermesApiError(
          `Failed to query /api/model/options (${optionsError.message}) and /v1/models (${fallbackErr.message})`,
          { status: fallbackErr.status ?? optionsError.status, cause: fallbackErr },
        );
      }
      throw fallbackErr;
    }
  }
}

export function createHermesApiClient(env = process.env, overrides = {}) {
  return new HermesApiClient({
    gatewayUrl: overrides.gatewayUrl ?? env.HERMES_GATEWAY_URL ?? DEFAULT_HERMES_GATEWAY_URL,
    dashboardUrl: overrides.dashboardUrl ?? env.HERMES_DASHBOARD_URL ?? "",
    apiKey: overrides.apiKey ?? env.HERMES_API_KEY ?? env.API_SERVER_KEY ?? "",
    timeoutMs: overrides.timeoutMs ?? env.HERMES_API_TIMEOUT_MS ?? DEFAULT_API_TIMEOUT_MS,
    defaultCwd: overrides.defaultCwd ?? env.HERMES_DEFAULT_CWD ?? ".",
    fetchImpl: overrides.fetchImpl,
  });
}
