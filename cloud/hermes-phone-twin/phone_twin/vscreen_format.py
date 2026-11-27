"""Formatting, redaction, screenshot validation, and argv builders for Agent-VScreen tools."""

from __future__ import annotations

import base64
import binascii
import hashlib
import json
import re
from typing import Any, Dict, List, Optional, Tuple

from .hermes_compat import clamp_text, redact_text

MAX_SCREENSHOT_BYTES = 3 * 1024 * 1024
MAX_B64_CHARS = ((MAX_SCREENSHOT_BYTES + 2) // 3) * 4 + 128
MAX_SHOT_SESSIONS = 64
MAX_PASSTHROUGH_CHARS = 8000
MAX_ELEMENTS = 60
MAX_STEPS = 20
MAX_NOTES = 12
_SESSION_RE = re.compile(r"^[A-Za-z0-9_.:-]{1,64}$")
_DATA_URL_RE = re.compile(r"^data:(image/(?:jpeg|png|webp));base64,([A-Za-z0-9+/=]+)$", re.IGNORECASE)

# Recoverable UI outcomes MUST stay non-fatal and preserve their screenshots.
# Synced with Android ShizukuScreenExecutor.kt, NativeShizukuBridge.kt, and VScreenModels.kt.
RECOVERABLE_UI_CODES = frozenset({
    "NOT_FOUND",
    "AMBIGUOUS",
    "STALE_ELEMENT",
    "STEP_MISSED",
    "NO_CHANGE",
    "USER_TAKEOVER",
    "APP_PARKED",
    "BUSY",
    "APP_WITH_USER",
    "TYPE_FAILED",
    "FOCUS_ELSEWHERE",
    "CONTROL_CHANGED",
    "REREAD_REQUIRED",
    "CONFIRM_PENDING",
    "CONFIRM_REQUIRED",
    "ASK_PENDING",
    "USER_DENIED",
    "USER_STOPPED",
    "ASK_DECLINED",
    "QUEUE_TIMEOUT",
    "CHECKPOINT",
    "UNPROVEN",
    "SCREEN_RESUMED",
    "APP_IN_USE",
    "APP_READ_ONLY",
    "USER_FEEDBACK",
    "NOT_AT_START",
    "NO_FRAME",
    "STALE_SCREEN",
    "LAUNCH_FAILED",
    "LAUNCH_NOT_ON_TOP",
    "INPUT_FAILED",
    "NO_SHOT",
    "PHONE_SCREEN_NOT_ARMED",
    "SHIZUKU_UNAVAILABLE",
    "SHIZUKU_PERMISSION_DENIED",
    "VIRTUAL_DISPLAY_FAILED",
    "VIRTUAL_DISPLAY_INPUT_FAILED",
    "HANDOFF_UNSUPPORTED",
    "UNSUPPORTED_ACTION",
    "DISARMED",
    "ELEMENT_NOT_FOUND",
    "APP_NOT_FOUND",
    "SCREEN_LOCKED",
    "INVALID_PARAMS",
    "TIMEOUT",
})

BENIGN_DISARMED_ACTIONS = frozenset({"stop", "release", "done"})

PHONE_SCREEN_NOT_ARMED_MESSAGE = (
    "Your paired phone has not enabled Shizuku screen control yet — "
    "open Phone Control in Hermes Twin, grant Shizuku permission, and tap Arm."
)

# All 15 fatal auth/scope/server codes that indicate transport or permission misconfiguration.
FATAL_VSCREEN_CODES = frozenset({
    "UNAUTHORIZED",
    "AUTH_FAILED",
    "BAD_TOKEN",
    "BAD_SIGNATURE",
    "FORBIDDEN",
    "PEER_DENIED",
    "SCOPE_DENIED",
    "SERVER_BUSY",
    "RATE_LIMITED",
    "SIGNATURE_REQUIRED",
    "NOT_ALLOWED",
    "NOT_READY",
    "NOT_CONNECTED",
    "CONNECTION_LOST",
    "DISABLED",
})


def _redact_secret(text: str, token: str = "") -> str:
    cleaned = redact_text(text)
    if token and token in cleaned:
        cleaned = cleaned.replace(token, "[REDACTED]")
    return cleaned


def _clamp_redacted(value: Any, max_chars: int, token: str = "") -> str:
    """Strip control chars, redact secrets FIRST, and only then clamp to ``max_chars``."""
    text = "" if value is None else str(value)
    text = "".join(ch for ch in text if ch.isprintable() or ch in ("\n", "\t")).strip()
    text = _redact_secret(text, token)
    if len(text) <= max_chars:
        return text
    return text[: max(0, max_chars - 1)].rstrip() + "…"


def _transport_error(code: str, message: str, *, session: str = "default", token: str = "") -> str:
    err_text = _clamp_redacted(message, 600, token)
    return json.dumps(
        {
            "ok": False,
            "transport_error": True,
            "code": code,
            "session": session,
            "error": err_text,
        },
        ensure_ascii=False,
        separators=(",", ":"),
    )


def _not_armed_response(session: str = "default") -> str:
    """Recoverable non-fatal guidance when the paired phone has not armed Shizuku screen control yet."""
    return json.dumps(
        {
            "ok": False,
            "recoverable": True,
            "code": "PHONE_SCREEN_NOT_ARMED",
            "session": session,
            "next": "ask_user",
            "message": PHONE_SCREEN_NOT_ARMED_MESSAGE,
        },
        ensure_ascii=False,
        separators=(",", ":"),
    )


def _already_disarmed_response(session: str = "default") -> str:
    """Benign idempotent outcome for stop/release/done when screen control is already disarmed."""
    return json.dumps(
        {
            "ok": True,
            "recoverable": False,
            "code": "OK",
            "status": "already_disarmed",
            "session": session,
            "message": "Phone screen control is already disarmed; nothing to stop.",
        },
        ensure_ascii=False,
        separators=(",", ":"),
    )


def _is_not_armed_error(err: Optional[str]) -> bool:
    """True when a bridge refusal/error indicates the routed phone is not armed for screen control."""
    if not err:
        return False
    upper = err.upper()
    if "PHONE_SCREEN_NOT_ARMED" in upper or "DISARMED" in upper:
        return True
    lower = err.lower()
    return any(
        phrase in lower
        for phrase in (
            "phone screen control is not armed",
            "screen control is not armed",
            "has this tool off",
            "turned this tool off",
            "no phone offers this tool",
        )
    )


def _clean_session(raw: Any, default: str) -> str:
    val = str(raw or "").strip()
    return val if _SESSION_RE.match(val) else default


def _sanitize_passthrough(value: Any, *, token: str = "", max_str: int = 600, depth: int = 0) -> Any:
    if depth > 6:
        return "[truncated]"
    if isinstance(value, str):
        return _clamp_redacted(value, max_str, token)
    if isinstance(value, list):
        return [_sanitize_passthrough(v, token=token, max_str=max_str, depth=depth + 1) for v in value[:50]]
    if isinstance(value, dict):
        return {
            str(k)[:80]: _sanitize_passthrough(v, token=token, max_str=max_str, depth=depth + 1)
            for k, v in list(value.items())[:40]
        }
    return value


def _bounded_passthrough(value: Any, *, token: str = "") -> Any:
    sanitized = _sanitize_passthrough(value, token=token)
    encoded = json.dumps(sanitized, ensure_ascii=False, separators=(",", ":"))
    if len(encoded) <= MAX_PASSTHROUGH_CHARS:
        return sanitized
    if isinstance(sanitized, list):
        items = sanitized
        while len(items) > 1:
            items = items[: len(items) // 2]
            if len(json.dumps(items, ensure_ascii=False, separators=(",", ":"))) <= MAX_PASSTHROUGH_CHARS:
                return items
        return items[:1] if len(json.dumps(items[:1], ensure_ascii=False, separators=(",", ":"))) <= MAX_PASSTHROUGH_CHARS else []
    return {"truncated": True, "preview": _redact_secret(encoded[: MAX_PASSTHROUGH_CHARS - 80], token)}


def _compact_elements(elements: Any) -> List[dict]:
    if not isinstance(elements, list):
        return []
    out: List[dict] = []
    for item in elements[:MAX_ELEMENTS]:
        if not isinstance(item, dict):
            continue
        compact: dict = {}
        for key in ("n", "x", "y", "clickable", "editable", "focused", "checked"):
            if key in item and item[key] is not None:
                compact[key] = item[key]
        raw_id = item.get("id")
        if isinstance(raw_id, int) and not isinstance(raw_id, bool):
            compact["id"] = raw_id
        elif isinstance(raw_id, str) and raw_id.strip():
            compact["id"] = clamp_text(raw_id, 120)
        for key in ("text", "desc", "label", "role"):
            if isinstance(item.get(key), str) and item[key].strip():
                compact[key] = clamp_text(item[key], 120)
        if compact:
            out.append(compact)
    return out


def _compact_screen(raw_screen: Any) -> Optional[dict]:
    if not isinstance(raw_screen, dict):
        return None
    out: dict = {}
    for key, limit in (
        ("app", 160),
        ("activity", 160),
        ("package", 160),
        ("mode", 64),
        ("ui_tree_note", 280),
        ("fallback_reason", 280),
    ):
        if isinstance(raw_screen.get(key), str) and raw_screen[key].strip():
            out[key] = clamp_text(raw_screen[key], limit)
    for key in ("display_id", "width", "height", "elements_total"):
        val = raw_screen.get(key)
        if isinstance(val, int) and not isinstance(val, bool):
            out[key] = val
    elements = _compact_elements(raw_screen.get("elements"))
    if elements:
        out["elements"] = elements
    return out or None


def _compact_steps(raw_steps: Any) -> List[dict]:
    if not isinstance(raw_steps, list):
        return []
    out: List[dict] = []
    for step in raw_steps[:MAX_STEPS]:
        if not isinstance(step, dict):
            continue
        row: dict = {}
        for key in ("n", "status", "code", "x", "y", "changed"):
            if key in step and step[key] is not None:
                row[key] = step[key]
        if isinstance(step.get("step"), str):
            row["step"] = clamp_text(step["step"], 160)
        if row:
            out.append(row)
    return out


def _compact_notes(raw_notes: Any) -> List[dict]:
    if not isinstance(raw_notes, list):
        return []
    out: List[dict] = []
    for note in raw_notes[:MAX_NOTES]:
        if isinstance(note, dict):
            row: dict = {}
            if isinstance(note.get("code"), str):
                row["code"] = note["code"]
            if isinstance(note.get("next"), str):
                row["next"] = note["next"]
            if isinstance(note.get("text"), str):
                row["text"] = clamp_text(note["text"], 280)
            if row:
                out.append(row)
        elif isinstance(note, str) and note.strip():
            out.append({"text": clamp_text(note, 280)})
    return out


def _detect_mime(raw_bytes: bytes, content_type: str = "") -> str:
    ct = content_type.split(";", 1)[0].strip().lower()
    if ct in ("image/jpeg", "image/png", "image/webp"):
        return ct
    if raw_bytes.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if raw_bytes.startswith(b"RIFF") and raw_bytes[8:12] == b"WEBP":
        return "image/webp"
    return "image/jpeg"


def _extract_inline_image(raw: dict) -> Optional[Tuple[str, str]]:
    """Strictly validate inline base64 or ``data:image/(jpeg|png|webp);base64,...`` and hash decoded bytes."""
    b64_val = raw.get("screenshot_b64") or raw.get("image_base64")
    if not isinstance(b64_val, str) or not b64_val.strip():
        return None
    cleaned = b64_val.strip()
    if len(cleaned) > MAX_B64_CHARS:
        return None
    declared_mime = str(raw.get("screenshot_mime") or raw.get("image_mime") or "")
    b64_payload = cleaned
    if cleaned.lower().startswith("data:"):
        match = _DATA_URL_RE.match(cleaned)
        if not match:
            return None
        declared_mime = match.group(1).lower()
        b64_payload = match.group(2)
    try:
        decoded = base64.b64decode(b64_payload, validate=True)
    except (ValueError, TypeError, binascii.Error):
        return None
    if not decoded or len(decoded) > MAX_SCREENSHOT_BYTES:
        return None
    mime = _detect_mime(decoded, declared_mime)
    digest = hashlib.sha256(decoded).hexdigest()
    return f"data:{mime};base64,{base64.b64encode(decoded).decode('ascii')}", digest


def _extract_image_url(raw: dict) -> Optional[str]:
    screen = raw.get("screen")
    if isinstance(screen, dict) and isinstance(screen.get("image"), str) and screen["image"].strip():
        return screen["image"].strip()
    images = raw.get("images")
    if isinstance(images, list):
        for item in images:
            if isinstance(item, dict) and isinstance(item.get("url"), str) and item["url"].strip():
                return item["url"].strip()
    return None


def build_act_argv(args: dict) -> Tuple[Optional[List[str]], Optional[str]]:
    """Build injection-safe Agent-VScreen argv from ``phone_screen_act`` arguments."""
    action = str(args.get("action") or "act").strip()
    if action == "act":
        argv = ["act"]
        steps = str(args.get("steps") or "").strip()
        if steps.startswith("-"):
            return None, "steps must not start with '-'"
        if steps:
            argv.append(steps)
        if args.get("fast") is True:
            argv.append("--fast")
        if args.get("bare") is True:
            argv.append("--bare")
        stop_cond = str(args.get("stop_condition") or "").strip()
        if stop_cond:
            argv.extend(["--stop", stop_cond])
        keep = str(args.get("keep") or "").strip()
        if keep in ("notify", "wake"):
            argv.extend(["--keep", keep])
            keep_for = str(args.get("keep_for") or "").strip()
            if keep_for:
                argv.extend(["--for", keep_for])
        return argv, None
    if action == "handoff_out":
        return ["handoff", "out"], None
    if action == "handoff_in":
        return ["handoff", "in"], None
    if action in ("done", "release"):
        return [action], None
    if action == "stop":
        target = str(args.get("target") or "").strip()
        if target.startswith("-"):
            return None, "target must not start with '-'"
        return (["stop", target] if target else ["stop"]), None
    if action == "ask":
        prompt = str(args.get("prompt") or "").strip()
        if not prompt:
            return None, "prompt is required for action=ask"
        return ["ask", prompt], None
    if action == "keep_off":
        target = str(args.get("target") or "all").strip()
        if target.startswith("-"):
            return None, "target must not start with '-'"
        return ["keep", "off", target], None
    if action == "sound":
        target = str(args.get("target") or "list").strip()
        tokens = target.split()[:3]
        if not tokens or any(tok.startswith("-") for tok in tokens):
            return None, "target must not start with '-'"
        return ["sound", *tokens], None
    return None, f"unsupported action: {action}"


def _attach_relayed_events(res: str | dict, relayed: List[dict]) -> Tuple[str | dict, bool]:
    """Attach ``relayed_events`` to string JSON or ``_multimodal`` dict (including transport errors)."""
    if isinstance(res, str):
        try:
            parsed = json.loads(res)
            if isinstance(parsed, dict):
                parsed["relayed_events"] = relayed
                return json.dumps(parsed, ensure_ascii=False, separators=(",", ":")), True
        except ValueError:
            return res, False
        return res, False
    if isinstance(res, dict) and res.get("_multimodal"):
        updated = dict(res)
        updated["relayed_events"] = relayed
        text_summary = updated.get("text_summary")
        if isinstance(text_summary, str):
            try:
                parsed = json.loads(text_summary)
                if isinstance(parsed, dict):
                    parsed["relayed_events"] = relayed
                    new_text = json.dumps(parsed, ensure_ascii=False, separators=(",", ":"))
                    updated["text_summary"] = new_text
                    content = updated.get("content")
                    if isinstance(content, list):
                        new_content = []
                        replaced = False
                        for item in content:
                            if not replaced and isinstance(item, dict) and item.get("type") == "text":
                                new_content.append({"type": "text", "text": new_text})
                                replaced = True
                            else:
                                new_content.append(item)
                        updated["content"] = new_content
                    return updated, True
            except ValueError:
                pass
        return updated, True
    return res, False
