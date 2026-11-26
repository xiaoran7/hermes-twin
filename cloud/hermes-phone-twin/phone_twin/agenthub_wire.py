"""Wire-protocol validation, secret redaction, and Remote v3 projection helpers for AgentHub."""

from __future__ import annotations

import ipaddress
import json
import re
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import urlparse

from .hermes_compat import clamp_text, redact_text

MAX_RESPONSE_CHARS = 12_000
MAX_RESPONSE_BYTES = 4 * 1024 * 1024
MAX_SESSIONS = 50
MAX_EVENTS = 80
MAX_PROMPT_CHARS = 4000

_ID_RE = re.compile(r"^(?!\.{1,2}$)[A-Za-z0-9_.:-]{1,128}$")
_HOST_LABEL_RE = re.compile(r"^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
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
    for secret in secrets:
        if secret and secret in cleaned:
            cleaned = cleaned.replace(secret, "[REDACTED]")
    return cleaned


def _clamp_with_secrets(value: Any, max_chars: int, secrets: Tuple[str, ...] = ()) -> str:
    text = clamp_text(value, max_chars, redact=False)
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


def _bounded_json(payload: dict, *, secrets: Tuple[str, ...] = ()) -> str:
    sanitized = _redact_recursive(payload, secrets=secrets)
    text = json.dumps(sanitized, ensure_ascii=False, separators=(",", ":"))
    if len(text) <= MAX_RESPONSE_CHARS:
        return text
    trimmed = dict(sanitized)
    for list_key in ("events", "sessions"):
        items = trimmed.get(list_key)
        if isinstance(items, list) and items:
            while items:
                items = items[: len(items) // 2]
                trimmed[list_key] = items
                trimmed["truncated"] = True
                if "count" in trimmed:
                    trimmed["count"] = len(items)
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
