"""Wire-protocol validation, secret redaction, and Remote v3 projection helpers for AgentHub."""

from __future__ import annotations

import ipaddress
import json
import re
import time
from datetime import timezone
from email.utils import parsedate_to_datetime
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import urlparse

from .hermes_compat import redact_text

MAX_RESPONSE_CHARS = 12_000
MAX_RESPONSE_BYTES = 4 * 1024 * 1024
MAX_SESSIONS = 50
MAX_EVENTS = 80
MAX_PROMPT_CHARS = 4000

_ID_RE = re.compile(r"^(?!\.{1,2}$)[A-Za-z0-9_.:-]{1,128}$")
_HOST_LABEL_RE = re.compile(r"^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
ALLOWED_SESSION_COOKIES = frozenset({"agent_pulse_session", "__Host-agent_pulse_session"})
_ALLOWED_COOKIE_PREFIXES = ("__Host-agent_pulse_session=", "agent_pulse_session=")
_MIN_SECRET_VARIANT_LEN = 8
# RFC 6265 cookie-octet characters (no whitespace, semicolons, commas, quotes, backslashes, or CR/LF/CTLs).
_COOKIE_VALUE_RE = re.compile(r"^[!#$%&'()*+\-./0-9:<=>?@A-Z\[\]^_`a-z{|}~]{1,4096}$")
_BARE_TOKEN_SEG_RE = re.compile(r"^[A-Za-z0-9+/_-]+$")
_BARE_BASE64_PADDED_RE = re.compile(r"^[A-Za-z0-9+/_-]+={1,2}$")
_MAX_AGE_RE = re.compile(r"^-?\d+$")
_NETSCAPE_DATE_RE = re.compile(r"\b(\d{1,2})-([A-Za-z]{3})-(\d{2,4})\b")
_PLAIN_HTTP_SUFFIXES = (".ts.net", ".local", ".lan")
_PLAIN_HTTP_V4_NETS = (
    ipaddress.ip_network("127.0.0.0/8"),
    ipaddress.ip_network("10.0.0.0/8"),
    ipaddress.ip_network("172.16.0.0/12"),
    ipaddress.ip_network("192.168.0.0/16"),
    ipaddress.ip_network("100.64.0.0/10"),
)
_PLAIN_HTTP_V6_NETS = (
    ipaddress.ip_network("::1/128"),
    ipaddress.ip_network("fc00::/7"),
)


def _is_valid_hostname(host: str) -> bool:
    if not host or len(host) > 253 or ".." in host:
        return False
    return all(_HOST_LABEL_RE.match(label) for label in host.split("."))


def _is_allowed_plain_http_host(host: str) -> bool:
    if host == "localhost" or host.endswith(_PLAIN_HTTP_SUFFIXES):
        return True
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        return False
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    nets = _PLAIN_HTTP_V4_NETS if isinstance(ip, ipaddress.IPv4Address) else _PLAIN_HTTP_V6_NETS
    return any(ip in net for net in nets)


def validate_agenthub_url(raw_url: str) -> str:
    """Validate and normalize AgentHub origin URL; require HTTPS for public hosts."""
    cleaned = str(raw_url or "").strip().rstrip("/")
    if not cleaned:
        return ""
    try:
        parsed = urlparse(cleaned)
    except ValueError:
        return ""
    scheme = (parsed.scheme or "").lower()
    if scheme not in ("http", "https"):
        return ""
    if parsed.username is not None or parsed.password is not None:
        return ""
    if parsed.path not in ("", "/") or parsed.params or parsed.query or parsed.fragment:
        return ""
    if parsed.netloc.endswith(":"):
        return ""
    try:
        port = parsed.port
    except ValueError:
        return ""
    if port is not None and not (1 <= port <= 65535):
        return ""
    host = (parsed.hostname or "").strip().lower().rstrip(".")
    if not host or any(ch.isspace() or not ch.isprintable() for ch in host):
        return ""
    is_ip = False
    try:
        ipaddress.ip_address(host)
        is_ip = True
    except ValueError:
        if not _is_valid_hostname(host):
            return ""
    if scheme == "http" and not _is_allowed_plain_http_host(host):
        return ""
    formatted_host = f"[{host}]" if (is_ip and ":" in host) else host
    port_suffix = f":{port}" if port is not None else ""
    return f"{scheme}://{formatted_host}{port_suffix}"


def is_valid_cookie_pair(name: str, value: str, *, scheme: str) -> bool:
    """Validate an AgentHub session cookie name/value pair and enforce HTTPS-only for ``__Host-`` cookies."""
    if name not in ALLOWED_SESSION_COOKIES:
        return False
    if name.startswith("__Host-") and scheme != "https":
        return False
    return bool(value and _COOKIE_VALUE_RE.match(value))


def _is_bare_base64_token(cleaned: str) -> bool:
    """True only for bare Base64/URL-safe Base64 tokens with valid trailing ``=``/``==`` padding."""
    if len(cleaned) < _MIN_SECRET_VARIANT_LEN or not cleaned.endswith("="):
        return False
    segments = cleaned.split(".")
    if any(not seg or "=" in seg or not _BARE_TOKEN_SEG_RE.match(seg) for seg in segments[:-1]):
        return False
    last = segments[-1]
    return len(last) % 4 == 0 and bool(_BARE_BASE64_PADDED_RE.match(last))


def parse_session_cookie_config(raw: str, *, scheme: str) -> Optional[Tuple[str, str]]:
    """Parse configured session cookie (``name=value`` or bare token) with strict name/value/scheme checks."""
    cleaned = str(raw or "").strip()
    if not cleaned or scheme not in ("http", "https"):
        return None
    for allowed_name in ("__Host-agent_pulse_session", "agent_pulse_session"):
        prefix = allowed_name + "="
        if cleaned.startswith(prefix):
            val = cleaned[len(prefix) :]
            return (allowed_name, val) if is_valid_cookie_pair(allowed_name, val, scheme=scheme) else None
    if "=" in cleaned and not _is_bare_base64_token(cleaned):
        return None
    if not _COOKIE_VALUE_RE.match(cleaned):
        return None
    cookie_name = "__Host-agent_pulse_session" if scheme == "https" else "agent_pulse_session"
    return (cookie_name, cleaned) if is_valid_cookie_pair(cookie_name, cleaned, scheme=scheme) else None


def _parse_expires_ts(raw_val: str) -> Optional[float]:
    cleaned = _NETSCAPE_DATE_RE.sub(r"\1 \2 \3", raw_val.strip())
    if not cleaned:
        return None
    try:
        dt = parsedate_to_datetime(cleaned)
    except (TypeError, ValueError, IndexError):
        return None
    if dt is None:
        return None
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    if dt.year <= 1970:
        return 0.0
    return dt.timestamp()


def _set_cookie_is_expired(attrs: List[str], now_ts: float) -> bool:
    """RFC 6265 §5.3 expiration check (``Max-Age`` takes precedence over ``Expires``)."""
    max_age: Optional[int] = None
    expires_raw: Optional[str] = None
    for attr in attrs:
        part = attr.strip()
        if not part or "=" not in part:
            continue
        k, _, v = part.partition("=")
        key = k.strip().lower()
        val = v.strip()
        if key == "max-age" and _MAX_AGE_RE.match(val):
            max_age = int(val)
        elif key == "expires":
            expires_raw = val
    if max_age is not None:
        return max_age <= 0
    if expires_raw is not None:
        exp_ts = _parse_expires_ts(expires_raw)
        if exp_ts is not None and exp_ts <= now_ts:
            return True
    return False


def extract_session_cookie(
    set_cookie_headers: List[str],
    *,
    scheme: str,
    now: Optional[float] = None,
) -> Optional[Tuple[str, str]]:
    """Extract the effective AgentHub session cookie sequentially per RFC 6265 §5.3."""
    if scheme not in ("http", "https"):
        return None
    now_ts = time.time() if now is None else float(now)
    host_cookie: Optional[str] = None
    plain_cookie: Optional[str] = None
    for header in set_cookie_headers:
        if not isinstance(header, str) or "\r" in header or "\n" in header:
            continue
        parts = header.split(";")
        pair = parts[0].strip()
        if not pair or "=" not in pair:
            continue
        name, _, value = pair.partition("=")
        name = name.strip()
        if name not in ALLOWED_SESSION_COOKIES:
            continue
        if name == "__Host-agent_pulse_session" and scheme != "https":
            continue
        if not value.strip() or _set_cookie_is_expired(parts[1:], now_ts):
            if name == "__Host-agent_pulse_session":
                host_cookie = None
            else:
                plain_cookie = None
            continue
        if not is_valid_cookie_pair(name, value, scheme=scheme):
            continue
        if name == "__Host-agent_pulse_session":
            host_cookie = value
        else:
            plain_cookie = value
    if scheme == "https" and host_cookie is not None:
        return "__Host-agent_pulse_session", host_cookie
    if plain_cookie is not None:
        return "agent_pulse_session", plain_cookie
    return None


def cookie_secret_variants(raw_cookie: str, parsed: Optional[Tuple[str, str]] = None) -> List[str]:
    """Return secret substrings (>= 8 chars) for redaction without splitting bare Base64 padding."""
    out: List[str] = []

    def _add(candidate: str) -> None:
        if len(candidate) >= _MIN_SECRET_VARIANT_LEN and candidate not in out:
            out.append(candidate)

    cleaned = str(raw_cookie or "").strip()
    if cleaned:
        _add(cleaned)
        for prefix in _ALLOWED_COOKIE_PREFIXES:
            if cleaned.startswith(prefix):
                _add(cleaned[len(prefix) :].strip())
                break
    if parsed is not None:
        c_name, c_val = parsed
        if c_val:
            _add(c_val)
            _add(f"{c_name}={c_val}")
    return out


def _read_bounded_response(resp: Any, max_bytes: int = MAX_RESPONSE_BYTES) -> Tuple[Optional[bytes], Optional[str]]:
    """Stream an ``httpx.Response`` body enforcing ``max_bytes``."""
    raw_len = resp.headers.get("content-length")
    if raw_len is not None:
        try:
            if int(raw_len) > max_bytes:
                return None, "AgentHub response exceeded 4 MiB safety limit."
        except ValueError:
            pass
    buf = bytearray()
    for chunk in resp.iter_bytes():
        if len(buf) + len(chunk) > max_bytes:
            return None, "AgentHub response exceeded 4 MiB safety limit."
        buf.extend(chunk)
    return bytes(buf), None


def _is_strict_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _normalize_host_generation(value: Any) -> Optional[str]:
    if value is None or isinstance(value, bool):
        return None
    if isinstance(value, int):
        return str(value) if value >= 0 else None
    if isinstance(value, str):
        cleaned = value.strip()
        if cleaned and len(cleaned) <= 128 and "\x00" not in cleaned:
            return cleaned
    return None


def _redact_with_secrets(text: str, secrets: Tuple[str, ...] = ()) -> str:
    cleaned = redact_text(text)
    for secret in sorted({s for s in secrets if s}, key=len, reverse=True):
        if secret in cleaned:
            cleaned = cleaned.replace(secret, "[REDACTED]")
    return cleaned


def _clamp_with_secrets(value: Any, max_chars: int, secrets: Tuple[str, ...] = ()) -> str:
    """Strip control chars, redact ALL secrets FIRST, and only then clamp to ``max_chars``."""
    text = "" if value is None else str(value)
    text = "".join(ch for ch in text if ch.isprintable() or ch in ("\n", "\t")).strip()
    text = _redact_with_secrets(text, secrets)
    if len(text) <= max_chars:
        return text
    return text[: max(0, max_chars - 1)].rstrip() + "…"


def _error(msg: str, *, secrets: Tuple[str, ...] = (), **extra: Any) -> str:
    payload: Dict[str, Any] = {"ok": False, "error": _clamp_with_secrets(msg, 500, secrets)}
    payload.update(extra)
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":"))


def _redact_recursive(
    value: Any,
    *,
    max_str: int = 1200,
    depth: int = 0,
    secrets: Tuple[str, ...] = (),
) -> Any:
    if depth > 8:
        return "[truncated]"
    if isinstance(value, str):
        return _clamp_with_secrets(value, max_str, secrets)
    if isinstance(value, list):
        return [_redact_recursive(v, max_str=max_str, depth=depth + 1, secrets=secrets) for v in value[:100]]
    if isinstance(value, dict):
        return {
            str(k): _redact_recursive(v, max_str=max_str, depth=depth + 1, secrets=secrets)
            for k, v in list(value.items())[:60]
        }
    return value


def _bounded_json(
    payload: dict,
    *,
    secrets: Tuple[str, ...] = (),
    fallback_cursor: Optional[int] = None,
) -> str:
    sanitized = _redact_recursive(payload, secrets=secrets)
    text = json.dumps(sanitized, ensure_ascii=False, separators=(",", ":"))
    if len(text) <= MAX_RESPONSE_CHARS:
        return text
    trimmed = dict(sanitized)
    for list_key in ("events", "sessions"):
        items = trimmed.get(list_key)
        if isinstance(items, list) and items:
            initial_cursors = (
                [ev["cursor"] for ev in items if isinstance(ev, dict) and _is_strict_int(ev.get("cursor"))]
                if list_key == "events"
                else []
            )
            while items:
                items = items[: len(items) // 2]
                trimmed[list_key] = items
                trimmed["truncated"] = True
                if "count" in trimmed:
                    trimmed["count"] = len(items)
                if list_key == "events" and "next_cursor" in trimmed:
                    cursors = [
                        ev["cursor"]
                        for ev in items
                        if isinstance(ev, dict) and _is_strict_int(ev.get("cursor"))
                    ]
                    if cursors:
                        trimmed["next_cursor"] = max(cursors)
                    elif fallback_cursor is not None and _is_strict_int(fallback_cursor):
                        trimmed["next_cursor"] = fallback_cursor
                    elif initial_cursors:
                        trimmed["next_cursor"] = max(0, min(initial_cursors) - 1)
                candidate = json.dumps(trimmed, ensure_ascii=False, separators=(",", ":"))
                if len(candidate) <= MAX_RESPONSE_CHARS:
                    return candidate
    ok_flag = bool(payload.get("ok", True))
    budget = MAX_RESPONSE_CHARS - 80
    while budget > 32:
        fallback = {
            "ok": ok_flag,
            "truncated": True,
            "summary": _clamp_with_secrets(text, budget, secrets),
        }
        encoded = json.dumps(fallback, ensure_ascii=False, separators=(",", ":"))
        if len(encoded) <= MAX_RESPONSE_CHARS:
            return encoded
        budget -= max(32, len(encoded) - MAX_RESPONSE_CHARS)
    return json.dumps({"ok": ok_flag, "truncated": True}, ensure_ascii=False, separators=(",", ":"))


def _project_pending_approval(raw: dict, secrets: Tuple[str, ...]) -> dict:
    out: Dict[str, Any] = {}
    aid = raw.get("approval_id") or raw.get("request_id") or raw.get("id")
    if isinstance(aid, str) and aid.strip():
        out["approval_id"] = _clamp_with_secrets(aid, 128, secrets)
    for key in ("tool_name", "tool", "risk_level", "path", "turn_id"):
        if isinstance(raw.get(key), str) and raw[key].strip():
            out[key] = _clamp_with_secrets(raw[key], 200, secrets)
    for key in ("command_preview", "command", "description", "summary", "title"):
        if isinstance(raw.get(key), str) and raw[key].strip():
            out[key] = _clamp_with_secrets(raw[key], 400, secrets)
    for bkey in ("can_approve", "can_decline"):
        if isinstance(raw.get(bkey), bool):
            out[bkey] = raw[bkey]
    return out


def _project_pending_question(raw: dict, secrets: Tuple[str, ...]) -> dict:
    out: Dict[str, Any] = {}
    qid = raw.get("question_id") or raw.get("request_id") or raw.get("id")
    if isinstance(qid, str) and qid.strip():
        out["question_id"] = _clamp_with_secrets(qid, 128, secrets)
    for key in ("header", "title", "turn_id"):
        if isinstance(raw.get(key), str) and raw[key].strip():
            out[key] = _clamp_with_secrets(raw[key], 200, secrets)
    for key in ("prompt", "question", "text"):
        if isinstance(raw.get(key), str) and raw[key].strip():
            out["prompt"] = _clamp_with_secrets(raw[key], 500, secrets)
            break
    if isinstance(raw.get("multi_select"), bool):
        out["multi_select"] = raw["multi_select"]
    opts = raw.get("options")
    if isinstance(opts, list) and opts:
        compact_opts: List[Any] = []
        for opt in opts[:12]:
            if isinstance(opt, str):
                compact_opts.append(_clamp_with_secrets(opt, 120, secrets))
            elif isinstance(opt, dict) and isinstance(opt.get("label"), str):
                entry = {"label": _clamp_with_secrets(opt["label"], 120, secrets)}
                if isinstance(opt.get("description"), str) and opt["description"].strip():
                    entry["description"] = _clamp_with_secrets(opt["description"], 200, secrets)
                compact_opts.append(entry)
        if compact_opts:
            out["options"] = compact_opts
    return out


def _index_runners(raw_runners: Any) -> Dict[str, dict]:
    index: Dict[str, dict] = {}
    if not isinstance(raw_runners, list):
        return index
    for item in raw_runners:
        if not isinstance(item, dict):
            continue
        rid = item.get("runner_id") or item.get("machine_id") or item.get("id")
        if not isinstance(rid, str) or not rid.strip():
            continue
        hello = item.get("hello") if isinstance(item.get("hello"), dict) else {}
        device_name = (
            hello.get("device_name")
            or item.get("device_name")
            or item.get("host_name")
            or item.get("machine_name")
            or item.get("name")
        )
        host_gen = _normalize_host_generation(
            hello.get("host_generation") if hello.get("host_generation") is not None else item.get("host_generation")
        )
        approvals = hello.get("pending_approvals")
        if not isinstance(approvals, list):
            approvals = item.get("pending_approvals") if isinstance(item.get("pending_approvals"), list) else []
        questions = hello.get("pending_questions")
        if not isinstance(questions, list):
            questions = item.get("pending_questions") if isinstance(item.get("pending_questions"), list) else []
        index[rid.strip()] = {
            "device_name": device_name if isinstance(device_name, str) and device_name.strip() else None,
            "host_generation": host_gen,
            "provider": hello.get("provider") or item.get("provider"),
            "pending_approvals": [a for a in approvals if isinstance(a, dict)],
            "pending_questions": [q for q in questions if isinstance(q, dict)],
        }
    return index


def _match_pending(
    sources: Tuple[List[dict], List[dict]],
    hub_session_id: str,
    projector,
    id_key: str,
    secrets: Tuple[str, ...],
) -> List[dict]:
    out: List[dict] = []
    seen = set()
    for src in sources:
        for item in src:
            if not isinstance(item, dict):
                continue
            item_hub = str(item.get("hub_session_id") or item.get("session_id") or "").strip()
            if item_hub and hub_session_id and item_hub != hub_session_id:
                continue
            proj = projector(item, secrets)
            ident = proj.get(id_key)
            if ident and ident in seen:
                continue
            if ident:
                seen.add(ident)
            if proj:
                out.append(proj)
    return out[:20]


def _project_session(raw: dict, runners_by_id: Dict[str, dict], secrets: Tuple[str, ...]) -> dict:
    """Project Remote v3 session (unwrapping ``session.binding`` + runner ``hello``) or flat shape."""
    binding = raw.get("binding") if isinstance(raw.get("binding"), dict) else {}
    runner_id = str(
        raw.get("runner_id") or binding.get("runner_id") or raw.get("machine_id") or binding.get("machine_id") or ""
    ).strip()
    runner_info = runners_by_id.get(runner_id, {})
    hub_session_id = str(
        binding.get("hub_session_id") or raw.get("hub_session_id") or raw.get("session_id") or raw.get("id") or ""
    ).strip()
    host_gen = (
        _normalize_host_generation(binding.get("host_generation"))
        or _normalize_host_generation(raw.get("host_generation"))
        or runner_info.get("host_generation")
    )
    provider = raw.get("provider") or binding.get("provider") or raw.get("agent") or binding.get("agent") or runner_info.get("provider")
    title = binding.get("title") or raw.get("title") or raw.get("name")
    workspace_path = binding.get("workspace_path") or raw.get("workspace_path") or binding.get("cwd") or raw.get("cwd") or raw.get("workspace_display")
    status = binding.get("execution_state") or raw.get("execution_state") or binding.get("status") or raw.get("status") or binding.get("state") or raw.get("state")
    device_name = runner_info.get("device_name") or raw.get("device_name") or raw.get("machine_name")

    out: Dict[str, Any] = {}
    for key, val, limit in (
        ("runner_id", runner_id, 128),
        ("hub_session_id", hub_session_id, 128),
        ("host_generation", host_gen, 128),
        ("provider", provider, 64),
        ("title", title, 300),
        ("workspace_path", workspace_path, 300),
        ("status", status, 64),
        ("device_name", device_name, 128),
    ):
        if isinstance(val, str) and val.strip():
            out[key] = _clamp_with_secrets(val, limit, secrets)
    for ts_key in ("updated_at", "created_at"):
        val = raw.get(ts_key) if raw.get(ts_key) is not None else binding.get(ts_key)
        if val is not None:
            out[ts_key] = _redact_recursive(val, max_str=128, secrets=secrets)

    inline_ap = raw.get("pending_approvals") if isinstance(raw.get("pending_approvals"), list) else []
    inline_q = raw.get("pending_questions") if isinstance(raw.get("pending_questions"), list) else []
    out["pending_approvals"] = _match_pending(
        (runner_info.get("pending_approvals", []), inline_ap), hub_session_id, _project_pending_approval, "approval_id", secrets
    )
    out["pending_questions"] = _match_pending(
        (runner_info.get("pending_questions", []), inline_q), hub_session_id, _project_pending_question, "question_id", secrets
    )
    return out


def _project_event(raw: dict, secrets: Tuple[str, ...]) -> dict:
    out: Dict[str, Any] = {}
    cursor = raw.get("cursor")
    if not _is_strict_int(cursor):
        cursor = raw.get("seq")
    if _is_strict_int(cursor):
        out["cursor"] = cursor

    payload = raw.get("payload") if isinstance(raw.get("payload"), dict) else {}
    ev = payload.get("event") if isinstance(payload.get("event"), dict) else {}
    ev_raw = ev.get("raw") if isinstance(ev.get("raw"), dict) else {}
    raw_params = ev_raw.get("params") if isinstance(ev_raw.get("params"), dict) else {}

    kind = ev.get("kind") or ev.get("type") or raw_params.get("kind") or raw.get("kind") or raw.get("type") or payload.get("type")
    if isinstance(kind, str) and kind.strip():
        out["kind"] = _clamp_with_secrets(kind, 128, secrets)
    if isinstance(ev_raw.get("method"), str) and ev_raw["method"].strip():
        out["method"] = _clamp_with_secrets(ev_raw["method"], 128, secrets)

    sources = (ev, raw_params, payload, raw)
    for key in ("id", "role", "ts", "created_at", "approval_id", "question_id", "request_id", "status", "tool", "tool_name"):
        for src in sources:
            val = src.get(key)
            if val is not None and not isinstance(val, (dict, list)):
                out[key] = _redact_recursive(val, max_str=200, secrets=secrets)
                break
    for text_key in ("text", "delta", "content", "message", "summary", "command", "diff", "prompt", "question", "output", "result"):
        for src in sources:
            val = src.get(text_key)
            if isinstance(val, str) and val.strip():
                out[text_key] = _clamp_with_secrets(val, 1000, secrets)
                break
    if raw_params:
        compact_params = {
            str(k): _redact_recursive(v, max_str=400, secrets=secrets)
            for k, v in list(raw_params.items())[:24]
            if k not in out
        }
        if compact_params:
            out["params"] = compact_params
    return out


def _schema(name: str, description: str, properties: dict, required: Optional[List[str]] = None) -> dict:
    params: dict = {"type": "object", "properties": properties, "additionalProperties": False}
    if required:
        params["required"] = required
    return {"name": name, "description": description, "parameters": params}


AGENTHUB_SCHEMAS = {
    "agenthub_list_sessions": _schema(
        "agenthub_list_sessions",
        "List remote AgentHub v3 sessions across connected runners (unwraps binding & runner hello pending approvals/questions).",
        {
            "status": {"type": "string", "maxLength": 40},
            "runner_id": {"type": "string", "maxLength": 128},
            "machine_id": {"type": "string", "maxLength": 128},
            "limit": {"type": "integer", "minimum": 1, "maximum": MAX_SESSIONS},
        },
    ),
    "agenthub_read_session": _schema(
        "agenthub_read_session",
        "Read recent redacted Remote v3 events from an AgentHub session using cursor pagination.",
        {
            "runner_id": {"type": "string", "minLength": 1, "maxLength": 128},
            "hub_session_id": {"type": "string", "minLength": 1, "maxLength": 128},
            "after": {"type": "integer", "minimum": 0},
            "limit": {"type": "integer", "minimum": 1, "maximum": MAX_EVENTS},
        },
        ["runner_id", "hub_session_id"],
    ),
    "agenthub_send_prompt": _schema(
        "agenthub_send_prompt",
        "Dispatch a Remote v3 send_prompt (and/or interrupt) command to a running AgentHub session.",
        {
            "runner_id": {"type": "string", "minLength": 1, "maxLength": 128},
            "hub_session_id": {"type": "string", "minLength": 1, "maxLength": 128},
            "prompt": {"type": "string", "maxLength": MAX_PROMPT_CHARS},
            "host_generation": {"type": "string", "maxLength": 128},
            "interrupt": {"type": "boolean"},
        },
        ["runner_id", "hub_session_id", "prompt"],
    ),
    "agenthub_approve": _schema(
        "agenthub_approve",
        "Resolve a pending AgentHub Remote v3 approval or answer a pending question (is_question=true).",
        {
            "runner_id": {"type": "string", "minLength": 1, "maxLength": 128},
            "hub_session_id": {"type": "string", "minLength": 1, "maxLength": 128},
            "approval_id": {"type": "string", "minLength": 1, "maxLength": 128},
            "decision": {"type": "string", "enum": ["approve", "deny"]},
            "host_generation": {"type": "string", "maxLength": 128},
            "answer": {"type": "string", "maxLength": MAX_PROMPT_CHARS},
            "is_question": {"type": "boolean"},
        },
        ["runner_id", "hub_session_id", "approval_id"],
    ),
}
