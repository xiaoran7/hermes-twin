/**
 * Maps Hermes persisted session transcript rows into AgentHub normalized history items.
 *
 * Supported AgentHub item types:
 * - userMessage
 * - agentMessage
 * - thinking
 * - commandExecution
 */

export const DEFAULT_MAX_TOOL_OUTPUT_CHARS = 4096;
export const DEFAULT_MAX_MESSAGE_CHARS = 32768;
export const DEFAULT_MAX_THINKING_CHARS = 8192;
export const DEFAULT_MAX_COMMAND_CHARS = 512;
export const DEFAULT_MAX_HISTORY_ITEMS = 500;

const TEXT_PART_TYPES = new Set(["text", "input_text", "output_text"]);
const IMAGE_PART_TYPES = new Set(["image_url", "input_image"]);
const THINKING_PART_TYPES = new Set(["thinking", "reasoning"]);
const SHELL_TOOL_NAMES = new Set(["terminal", "bash", "shell", "exec", "run_command", "execute_command"]);

function isHighSurrogate(code) {
  return code >= 0xd800 && code <= 0xdbff;
}

function isLowSurrogate(code) {
  return code >= 0xdc00 && code <= 0xdfff;
}

/** Slices from start without splitting a UTF-16 surrogate pair. */
function safeSliceStart(str, maxLen) {
  if (maxLen <= 0) {
    return "";
  }
  if (maxLen >= str.length) {
    return str;
  }
  let end = maxLen;
  if (end > 0 && isHighSurrogate(str.charCodeAt(end - 1))) {
    end -= 1;
  }
  return str.slice(0, end);
}

/** Slices from end without splitting a UTF-16 surrogate pair. */
function safeSliceEnd(str, maxLen) {
  if (maxLen <= 0) {
    return "";
  }
  if (maxLen >= str.length) {
    return str;
  }
  let start = str.length - maxLen;
  if (start > 0 && isLowSurrogate(str.charCodeAt(start))) {
    start += 1;
  }
  return str.slice(start);
}

function safeIdString(value) {
  if (typeof value === "string") {
    return value.trim();
  }
  if (typeof value === "number" && Number.isFinite(value)) {
    return String(value);
  }
  return "";
}

/**
 * Bound arbitrary text to `maxChars` without splitting surrogate pairs,
 * optionally preserving both head and tail (useful for shell/tool outputs
 * where exit diagnostics appear at the end).
 */
export function boundText(text, maxChars, { preserveTail = false } = {}) {
  if (typeof text !== "string") {
    return { text: "", truncated: false };
  }
  if (!Number.isFinite(maxChars) || maxChars <= 0 || text.length <= maxChars) {
    return { text, truncated: false };
  }

  const limit = Math.floor(maxChars);
  const omitted = text.length - limit;
  if (!preserveTail || limit < 128) {
    const marker = `\n... [truncated ${omitted} chars]`;
    const sliceLen = Math.max(0, limit - marker.length);
    if (sliceLen === 0) {
      return { text: safeSliceStart(text, limit), truncated: true };
    }
    const kept = safeSliceStart(text, sliceLen);
    const actualOmitted = Math.max(1, text.length - kept.length);
    const finalMarker = `\n... [truncated ${actualOmitted} chars]`;
    const adjustedHead = safeSliceStart(text, Math.max(0, limit - finalMarker.length));
    const combined = `${adjustedHead}${finalMarker}`;
    return {
      text: combined.length <= limit ? combined : safeSliceStart(combined, limit),
      truncated: true,
    };
  }

  const probeMarker = `\n... [truncated ${text.length} chars] ...\n`;
  const budget = Math.max(0, limit - probeMarker.length);
  const headBudget = Math.floor(budget * 0.7);
  const tailBudget = budget - headBudget;
  const head = safeSliceStart(text, headBudget);
  const tail = safeSliceEnd(text, tailBudget);
  const actualOmitted = Math.max(1, text.length - head.length - tail.length);
  const marker = `\n... [truncated ${actualOmitted} chars] ...\n`;
  const combined = `${head}${marker}${tail}`;
  return {
    text: combined.length <= limit ? combined : safeSliceStart(combined, limit),
    truncated: true,
  };
}

/**
 * Flatten Hermes message content (plain string or OpenAI/Anthropic typed part list).
 * Thinking blocks are extracted separately via `extractReasoningText`.
 */
export function extractTextContent(content) {
  if (content === null || content === undefined) {
    return "";
  }
  if (typeof content === "string") {
    return content;
  }
  if (Array.isArray(content)) {
    const parts = [];
    for (const part of content) {
      if (typeof part === "string") {
        if (part.length > 0) {
          parts.push(part);
        }
        continue;
      }
      if (!part || typeof part !== "object") {
        continue;
      }
      const partType = String(part.type ?? "").trim().toLowerCase();
      if (TEXT_PART_TYPES.has(partType) || (!partType && typeof part.text === "string")) {
        const text = typeof part.text === "string" ? part.text : "";
        if (text.length > 0) {
          parts.push(text);
        }
      } else if (IMAGE_PART_TYPES.has(partType)) {
        parts.push("[image]");
      }
    }
    return parts.join("\n");
  }
  if (typeof content === "object" && typeof content.text === "string") {
    return content.text;
  }
  return String(content);
}

/**
 * Normalize epoch seconds, epoch milliseconds, or ISO timestamp strings to RFC3339 UTC.
 */
export function normalizeTimestamp(raw) {
  if (raw === null || raw === undefined || raw === "") {
    return undefined;
  }
  if (typeof raw === "number" && Number.isFinite(raw) && raw > 0) {
    const ms = raw > 1e12 ? raw : raw * 1000;
    const d = new Date(ms);
    return Number.isNaN(d.getTime()) ? undefined : d.toISOString();
  }
  if (typeof raw === "string") {
    const trimmed = raw.trim();
    if (!trimmed) {
      return undefined;
    }
    const asNumber = Number(trimmed);
    if (Number.isFinite(asNumber) && asNumber > 0) {
      return normalizeTimestamp(asNumber);
    }
    const d = new Date(trimmed);
    return Number.isNaN(d.getTime()) ? trimmed : d.toISOString();
  }
  return undefined;
}

function parseToolArgs(rawArgs) {
  if (rawArgs === null || rawArgs === undefined) {
    return { parsed: null, rawText: "" };
  }
  if (typeof rawArgs === "object") {
    return { parsed: rawArgs, rawText: JSON.stringify(rawArgs) };
  }
  if (typeof rawArgs === "string") {
    const trimmed = rawArgs.trim();
    if (!trimmed) {
      return { parsed: null, rawText: "" };
    }
    try {
      const parsed = JSON.parse(trimmed);
      if (parsed && typeof parsed === "object") {
        return { parsed, rawText: trimmed };
      }
    } catch {
      // Malformed/partial JSON tool args in older transcripts: fall back to raw text.
    }
    return { parsed: null, rawText: trimmed };
  }
  return { parsed: null, rawText: String(rawArgs) };
}

function formatToolCommand(toolName, rawArgs, maxCommandChars) {
  const { parsed, rawText } = parseToolArgs(rawArgs);
  const normalizedName = safeIdString(toolName) || "tool";
  if (
    SHELL_TOOL_NAMES.has(normalizedName.toLowerCase()) &&
    parsed &&
    typeof parsed.command === "string" &&
    parsed.command.trim()
  ) {
    return boundText(parsed.command.trim(), maxCommandChars).text;
  }
  if (parsed && !Array.isArray(parsed)) {
    const entries = Object.entries(parsed);
    if (entries.length === 0) {
      return normalizedName;
    }
    const compact = entries
      .map(([k, v]) => `${k}=${JSON.stringify(v) ?? "null"}`)
      .join(", ");
    return boundText(`${normalizedName}(${compact})`, maxCommandChars).text;
  }
  if (rawText) {
    return boundText(`${normalizedName}(${rawText})`, maxCommandChars).text;
  }
  return normalizedName;
}

function extractThinkingBlocksFromContent(content) {
  if (!Array.isArray(content)) {
    return [];
  }
  const blocks = [];
  for (const part of content) {
    if (!part || typeof part !== "object") {
      continue;
    }
    const partType = String(part.type ?? "").trim().toLowerCase();
    if (!THINKING_PART_TYPES.has(partType)) {
      continue;
    }
    const thinkingText =
      typeof part.thinking === "string"
        ? part.thinking.trim()
        : typeof part.text === "string"
          ? part.text.trim()
          : "";
    if (thinkingText) {
      blocks.push(thinkingText);
    }
  }
  return blocks;
}

function extractReasoningText(row) {
  const collected = [];
  for (const key of ["reasoning_content", "reasoning", "thinking"]) {
    const text = extractTextContent(row[key]).trim();
    if (text) {
      collected.push(text);
      break;
    }
  }
  const contentSource = Array.isArray(row.display_content) ? row.display_content : row.content;
  for (const block of extractThinkingBlocksFromContent(contentSource)) {
    if (!collected.includes(block)) {
      collected.push(block);
    }
  }
  return collected.join("\n\n");
}

function detectToolError(row, outputText) {
  if (row.is_error === true || row.error === true) {
    return true;
  }
  const trimmed = outputText.trim();
  if (!trimmed.startsWith("{")) {
    return false;
  }
  try {
    const parsed = JSON.parse(trimmed);
    if (parsed && typeof parsed === "object") {
      if (parsed.ok === false || parsed.is_error === true) {
        return true;
      }
      if (typeof parsed.exit_code === "number" && parsed.exit_code !== 0) {
        return true;
      }
      if (typeof parsed.error === "string" && parsed.error.trim()) {
        return true;
      }
    }
  } catch {
    // Non-JSON tool output is normal; ignore parse error.
  }
  return false;
}

function formatCommandExecutionText(command, output) {
  if (!output) {
    return command;
  }
  return `${command}\n${output}`;
}

/**
 * Convert Hermes session transcript rows into normalized AgentHub history items.
 * Bounds output to at most `maxItems` (default 500), keeping the most recent items.
 */
export function mapTranscriptToItems(rows, options = {}) {
  if (!Array.isArray(rows)) {
    return [];
  }
  const maxToolOutputChars =
    Number.isFinite(options.maxToolOutputChars) && options.maxToolOutputChars > 0
      ? options.maxToolOutputChars
      : DEFAULT_MAX_TOOL_OUTPUT_CHARS;
  const maxMessageChars =
    Number.isFinite(options.maxMessageChars) && options.maxMessageChars > 0
      ? options.maxMessageChars
      : DEFAULT_MAX_MESSAGE_CHARS;
  const maxThinkingChars =
    Number.isFinite(options.maxThinkingChars) && options.maxThinkingChars > 0
      ? options.maxThinkingChars
      : DEFAULT_MAX_THINKING_CHARS;
  const maxCommandChars =
    Number.isFinite(options.maxCommandChars) && options.maxCommandChars > 0
      ? options.maxCommandChars
      : DEFAULT_MAX_COMMAND_CHARS;
  const maxItems =
    Number.isFinite(options.maxItems) && options.maxItems > 0
      ? Math.floor(options.maxItems)
      : DEFAULT_MAX_HISTORY_ITEMS;

  const items = [];
  const pendingCalls = new Map();

  for (const row of rows) {
    if (!row || typeof row !== "object") {
      continue;
    }
    if (row.display_kind === "hidden") {
      continue;
    }
    const role = String(row.role ?? "").trim().toLowerCase();
    const timestamp = normalizeTimestamp(row.timestamp);

    if (role === "user") {
      const rawContent = row.display_content ?? row.content;
      const text = extractTextContent(rawContent).trim();
      if (!text) {
        continue;
      }
      const bounded = boundText(text, maxMessageChars);
      items.push({
        type: "userMessage",
        text: bounded.text,
        ...(bounded.truncated ? { truncated: true } : {}),
        ...(timestamp ? { timestamp } : {}),
      });
      continue;
    }

    if (role === "assistant") {
      const reasoning = extractReasoningText(row);
      if (reasoning) {
        const boundedThinking = boundText(reasoning, maxThinkingChars);
        items.push({
          type: "thinking",
          text: boundedThinking.text,
          ...(boundedThinking.truncated ? { truncated: true } : {}),
          ...(timestamp ? { timestamp } : {}),
        });
      }

      const rawContent = row.display_content ?? row.content;
      const assistantText = extractTextContent(rawContent).trim();
      if (assistantText) {
        const boundedMessage = boundText(assistantText, maxMessageChars);
        items.push({
          type: "agentMessage",
          text: boundedMessage.text,
          ...(boundedMessage.truncated ? { truncated: true } : {}),
          ...(timestamp ? { timestamp } : {}),
        });
      }

      if (Array.isArray(row.tool_calls)) {
        for (const tc of row.tool_calls) {
          if (!tc || typeof tc !== "object") {
            continue;
          }
          const fn = tc.function && typeof tc.function === "object" ? tc.function : {};
          const callId = safeIdString(tc.id) || safeIdString(tc.call_id) || safeIdString(tc.tool_call_id);
          const toolName = safeIdString(fn.name) || safeIdString(tc.name) || "tool";
          const rawArgs = fn.arguments ?? tc.arguments ?? tc.args ?? "";
          const command = formatToolCommand(toolName, rawArgs, maxCommandChars);
          const item = {
            type: "commandExecution",
            command,
            toolName,
            ...(callId ? { callId } : {}),
            output: "",
            status: "pending",
            text: command,
            ...(timestamp ? { timestamp } : {}),
          };
          items.push(item);
          if (callId) {
            pendingCalls.set(callId, item);
          }
        }
      }
      continue;
    }

    if (role === "tool") {
      const callId = safeIdString(row.tool_call_id) || safeIdString(row.call_id);
      const rawOutput = extractTextContent(row.content);
      const boundedOutput = boundText(rawOutput, maxToolOutputChars, { preserveTail: true });
      const isError = detectToolError(row, rawOutput);
      const status = isError ? "failed" : "completed";

      if (callId && pendingCalls.has(callId)) {
        const existing = pendingCalls.get(callId);
        pendingCalls.delete(callId);
        existing.output = boundedOutput.text;
        existing.status = status;
        existing.text = formatCommandExecutionText(existing.command, boundedOutput.text);
        if (boundedOutput.truncated) {
          existing.truncated = true;
        }
      } else {
        const toolName = safeIdString(row.tool_name) || safeIdString(row.name) || "tool";
        items.push({
          type: "commandExecution",
          command: toolName,
          toolName,
          ...(callId ? { callId } : {}),
          output: boundedOutput.text,
          status,
          text: formatCommandExecutionText(toolName, boundedOutput.text),
          ...(boundedOutput.truncated ? { truncated: true } : {}),
          ...(timestamp ? { timestamp } : {}),
        });
      }
    }
  }

  return items.length > maxItems ? items.slice(items.length - maxItems) : items;
}
