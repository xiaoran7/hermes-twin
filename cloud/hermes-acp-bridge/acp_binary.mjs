/**
 * Low-level binary discovery, version probing, process-group termination,
 * and UTF-8 NDJSON framing helpers shared by `acp_proxy.mjs` and `index.mjs`.
 */

import { spawn } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { StringDecoder } from "node:string_decoder";

const DEFAULT_VERSION_PROBE_TIMEOUT_MS = 3000;
export const MAX_NDJSON_LINE_BYTES = 16 * 1024 * 1024;

export function hasJsonRpcId(msg) {
  if (
    msg === null ||
    typeof msg !== "object" ||
    !Object.prototype.hasOwnProperty.call(msg, "id")
  ) {
    return false;
  }
  return typeof msg.id === "string" || (typeof msg.id === "number" && Number.isFinite(msg.id));
}

export function idKey(id) {
  return `${typeof id}:${String(id)}`;
}

/**
 * Stateful NDJSON line splitter using UTF-8 `StringDecoder` to preserve multi-byte
 * characters across arbitrary chunk boundaries and enforce `maxLineBytes` (16 MiB default).
 */
export function createNdjsonLineParser(
  onLine,
  { maxLineBytes = MAX_NDJSON_LINE_BYTES, onOverflow = null } = {},
) {
  const decoder = new StringDecoder("utf8");
  let buffer = "";
  let bufferBytes = 0;
  let discarding = false;

  const consumeDecoded = (decoded) => {
    if (!decoded) {
      return;
    }
    let pos = 0;
    while (pos < decoded.length) {
      const nlIdx = decoded.indexOf("\n", pos);
      if (discarding) {
        if (nlIdx === -1) {
          return;
        }
        discarding = false;
        pos = nlIdx + 1;
        continue;
      }

      if (nlIdx === -1) {
        const tail = decoded.slice(pos);
        const tailBytes = Buffer.byteLength(tail, "utf8");
        if (bufferBytes + tailBytes > maxLineBytes) {
          buffer = "";
          bufferBytes = 0;
          discarding = true;
          onOverflow?.(maxLineBytes);
          return;
        }
        buffer += tail;
        bufferBytes += tailBytes;
        return;
      }

      const segment = decoded.slice(pos, nlIdx);
      const segBytes = Buffer.byteLength(segment, "utf8");
      if (bufferBytes + segBytes > maxLineBytes) {
        buffer = "";
        bufferBytes = 0;
        pos = nlIdx + 1;
        onOverflow?.(maxLineBytes);
        continue;
      }

      const rawLine = buffer + segment;
      buffer = "";
      bufferBytes = 0;
      pos = nlIdx + 1;
      const line = rawLine.endsWith("\r") ? rawLine.slice(0, -1) : rawLine;
      if (line.trim().length > 0) {
        onLine(line);
      }
    }
  };

  return {
    push(chunk) {
      if (chunk === null || chunk === undefined) {
        return;
      }
      const decoded = typeof chunk === "string" ? chunk : decoder.write(chunk);
      consumeDecoded(decoded);
    },
    flush() {
      const remainder = decoder.end();
      if (remainder) {
        consumeDecoded(remainder);
      }
      if (discarding) {
        discarding = false;
        buffer = "";
        bufferBytes = 0;
        return;
      }
      const line = buffer.endsWith("\r") ? buffer.slice(0, -1) : buffer;
      buffer = "";
      bufferBytes = 0;
      if (line.trim().length > 0) {
        onLine(line);
      }
    },
  };
}

function parseExtraArgs(raw) {
  if (typeof raw !== "string") {
    return [];
  }
  const trimmed = raw.trim();
  if (!trimmed) {
    return [];
  }
  if (trimmed.startsWith("[")) {
    try {
      const parsed = JSON.parse(trimmed);
      if (Array.isArray(parsed)) {
        return parsed.map((v) => String(v));
      }
    } catch {
      // Fall through to whitespace splitting if not valid JSON.
    }
  }
  return trimmed.split(/\s+/).filter(Boolean);
}

function isExecutableFile(candidatePath) {
  try {
    const stat = fs.statSync(candidatePath);
    if (!stat.isFile()) {
      return false;
    }
    if (process.platform !== "win32") {
      fs.accessSync(candidatePath, fs.constants.X_OK);
    }
    return true;
  } catch {
    return false;
  }
}

function findOnPath(commandName, env = process.env) {
  const rawPath = env.PATH ?? env.Path ?? "";
  if (!rawPath) {
    return null;
  }
  const dirs = rawPath.split(path.delimiter).filter(Boolean);
  const isWin = process.platform === "win32";
  const hasExt = path.extname(commandName).length > 0;
  const exts =
    isWin && !hasExt
      ? (env.PATHEXT ?? ".COM;.EXE;.BAT;.CMD")
          .split(";")
          .map((e) => e.trim())
          .filter(Boolean)
      : [""];

  for (const dir of dirs) {
    for (const ext of exts) {
      const candidate = path.join(dir, `${commandName}${ext}`);
      if (isExecutableFile(candidate)) {
        return candidate;
      }
    }
    if (isWin && !hasExt) {
      const bare = path.join(dir, commandName);
      if (isExecutableFile(bare)) {
        return bare;
      }
    }
  }
  return null;
}

function wellKnownCandidates(binaryName, env = process.env) {
  if (process.platform === "win32") {
    return [];
  }
  const home = env.HOME || os.homedir() || "";
  const candidates = [`/usr/local/bin/${binaryName}`, `/opt/hermes/venv/bin/${binaryName}`];
  if (home) {
    candidates.push(
      path.join(home, ".local", "bin", binaryName),
      path.join(home, ".hermes", "hermes-agent", "venv", "bin", binaryName),
    );
  }
  return candidates;
}

/**
 * Resolve the `hermes-acp` (or `hermes acp`) command to launch.
 */
export function resolveHermesAcpCommand(env = process.env) {
  const extraArgs = parseExtraArgs(env.HERMES_ACP_ARGS);
  const explicitBin = typeof env.HERMES_ACP_BIN === "string" ? env.HERMES_ACP_BIN.trim() : "";

  if (explicitBin) {
    const looksLikePath =
      explicitBin.includes("/") || explicitBin.includes("\\") || explicitBin.startsWith(".");
    if (looksLikePath) {
      const resolved = path.resolve(explicitBin);
      if (isExecutableFile(resolved)) {
        return { command: resolved, args: extraArgs, binaryPath: resolved, source: "env", error: null };
      }
      return {
        command: null,
        args: [],
        binaryPath: null,
        source: "env",
        error: `HERMES_ACP_BIN not found or not executable: ${explicitBin}`,
      };
    }

    const found = findOnPath(explicitBin, env);
    if (found) {
      return { command: found, args: extraArgs, binaryPath: found, source: "env", error: null };
    }
    return {
      command: null,
      args: [],
      binaryPath: null,
      source: "env",
      error: `HERMES_ACP_BIN command not found on PATH: ${explicitBin}`,
    };
  }

  const pathAcp = findOnPath("hermes-acp", env);
  if (pathAcp) {
    return { command: pathAcp, args: extraArgs, binaryPath: pathAcp, source: "path", error: null };
  }

  for (const candidate of wellKnownCandidates("hermes-acp", env)) {
    if (isExecutableFile(candidate)) {
      return { command: candidate, args: extraArgs, binaryPath: candidate, source: "well-known", error: null };
    }
  }

  const pathHermes = findOnPath("hermes", env);
  if (pathHermes) {
    return {
      command: pathHermes,
      args: ["acp", ...extraArgs],
      binaryPath: pathHermes,
      source: "path-hermes",
      error: null,
    };
  }

  for (const candidate of wellKnownCandidates("hermes", env)) {
    if (isExecutableFile(candidate)) {
      return {
        command: candidate,
        args: ["acp", ...extraArgs],
        binaryPath: candidate,
        source: "well-known-hermes",
        error: null,
      };
    }
  }

  return {
    command: null,
    args: [],
    binaryPath: null,
    source: "auto",
    error: "hermes-acp binary not found (install hermes-acp / hermes on PATH or set HERMES_ACP_BIN)",
  };
}

const UNSAFE_WIN_BATCH_RE = /[\0\r\n&|<>^%!]/;
const UNSAFE_CONTROL_RE = /[\0\r\n]/;

function quoteWindowsBatchToken(token) {
  const str = String(token ?? "");
  if (UNSAFE_WIN_BATCH_RE.test(str)) {
    throw new Error("Unsafe metacharacter in Windows batch command or argument");
  }
  return `"${str.replace(/"/g, '""')}"`;
}

export function spawnOptionsFor(command, env, { stdio = ["pipe", "pipe", "pipe"] } = {}) {
  const isWin = process.platform === "win32";
  return {
    stdio,
    env: { ...env },
    detached: !isWin,
    windowsHide: true,
    shell: false,
  };
}

/**
 * Spawn an ACP binary safely without `shell: true` command injection or space-splitting breakage.
 * On Windows `.cmd`/`.bat` shims, invokes `cmd.exe /d /s /c ""..." "..." "` with `windowsVerbatimArguments`.
 */
export function spawnAcpProcess(command, args = [], env = process.env, { stdio = ["pipe", "pipe", "pipe"] } = {}) {
  const cmdStr = String(command ?? "");
  const argList = Array.isArray(args) ? args.map((a) => String(a)) : [];
  if (!cmdStr || UNSAFE_CONTROL_RE.test(cmdStr) || argList.some((a) => UNSAFE_CONTROL_RE.test(a))) {
    throw new Error("Invalid control character in command or arguments");
  }
  const baseOptions = spawnOptionsFor(cmdStr, env, { stdio });
  if (process.platform === "win32" && /\.(cmd|bat)$/i.test(cmdStr)) {
    const quotedLine = [cmdStr, ...argList].map(quoteWindowsBatchToken).join(" ");
    const comspec = env.ComSpec || env.COMSPEC || process.env.ComSpec || "cmd.exe";
    return spawn(comspec, ["/d", "/s", "/c", `"${quotedLine}"`], {
      ...baseOptions,
      windowsVerbatimArguments: true,
    });
  }
  return spawn(cmdStr, argList, baseOptions);
}

export function killProcessGroup(childOrPid, signal) {
  const pid = typeof childOrPid === "number" ? childOrPid : childOrPid?.pid;
  const child = typeof childOrPid === "object" && childOrPid !== null ? childOrPid : null;
  if (!pid || !Number.isInteger(pid) || pid <= 0) {
    return;
  }
  if (process.platform === "win32") {
    if (signal === "SIGKILL") {
      try {
        const killer = spawn("taskkill", ["/T", "/F", "/PID", String(pid)], {
          stdio: "ignore",
          windowsHide: true,
        });
        killer.on("error", () => {
          try {
            child?.kill?.();
          } catch {
            // Process already exited.
          }
        });
        killer.unref?.();
        return;
      } catch {
        // Fall through to direct kill.
      }
    }
    try {
      if (child) {
        child.kill(signal);
      } else {
        process.kill(pid, signal);
      }
    } catch {
      // Process already exited.
    }
    return;
  }

  try {
    process.kill(-pid, signal);
  } catch (err) {
    if (err?.code === "ESRCH") {
      return;
    }
    try {
      process.kill(pid, signal);
    } catch {
      // Process already exited.
    }
  }
}

/**
 * Best-effort `<binary> --version` probe with strict timeout, UTF-8 decoding, and process-group cleanup.
 */
export function probeBinaryVersion(resolved, { env = process.env, timeoutMs = DEFAULT_VERSION_PROBE_TIMEOUT_MS } = {}) {
  if (!resolved?.command) {
    return Promise.resolve(null);
  }
  return new Promise((resolve) => {
    let settled = false;
    let stdout = "";
    const decoder = new StringDecoder("utf8");
    const finish = (value) => {
      if (settled) {
        return;
      }
      settled = true;
      clearTimeout(timer);
      resolve(value);
    };

    let child;
    try {
      child = spawnAcpProcess(resolved.command, [...resolved.args, "--version"], env, {
        stdio: ["ignore", "pipe", "ignore"],
      });
    } catch {
      finish(null);
      return;
    }

    const timer = setTimeout(() => {
      killProcessGroup(child, "SIGKILL");
      finish(null);
    }, timeoutMs);
    if (typeof timer.unref === "function") {
      timer.unref();
    }

    child.stdout?.on("data", (chunk) => {
      if (stdout.length < 1024) {
        stdout += typeof chunk === "string" ? chunk : decoder.write(chunk);
      }
    });
    child.on("error", () => finish(null));
    child.on("close", (code) => {
      if (stdout.length < 1024) {
        stdout += decoder.end();
      }
      if (code !== 0) {
        finish(null);
        return;
      }
      const firstLine = stdout
        .split(/\r?\n/)
        .map((line) => line.trim())
        .find((line) => line.length > 0);
      finish(firstLine || null);
    });
  });
}
