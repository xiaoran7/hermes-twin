"""AgentHub Gateway API integration tools (Remote v3 parity, fail-closed, bounded, redacted).

Registers ``agenthub_list_sessions``, ``agenthub_read_session``, ``agenthub_send_prompt``, and
``agenthub_approve`` targeting ``AGENTHUB_API_URL`` (default ``http://127.0.0.1:3101``) with
``AGENTHUB_API_TOKEN`` Bearer auth and optional HTTPS-only Cloudflare Access service headers.
"""

from __future__ import annotations

import json
import logging
import os
import uuid
from dataclasses import dataclass
from typing import Any, Callable, Dict, List, Optional, Tuple
from urllib.parse import quote, urlparse

import httpx

from .agenthub_wire import (
    MAX_EVENTS,
    MAX_PROMPT_CHARS,
    MAX_RESPONSE_BYTES,
    MAX_RESPONSE_CHARS,
    MAX_SESSIONS,
    _ID_RE,
    _bounded_json,
    _error,
    _index_runners,
    _is_strict_int,
    _normalize_host_generation,
    _project_event,
    _project_session,
    _redact_with_secrets,
    validate_agenthub_url,
)
from .hermes_compat import clamp_text, on_messaging_platform, read_ctx_config, wrap_no_cache_check

log = logging.getLogger(__name__)

TOOLSET = "phone_agenthub"
DEFAULT_API_URL = "http://127.0.0.1:3101"
DEFAULT_TIMEOUT_SECONDS = 20.0


@dataclass(frozen=True)
class AgentHubConfig:
    api_url: str = DEFAULT_API_URL
    api_token: str = ""
    cf_client_id: str = ""
    cf_client_secret: str = ""
    timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS

    @classmethod
    def from_env_and_ctx(cls, ctx: Any = None) -> "AgentHubConfig":
        raw_url = (
            os.getenv("AGENTHUB_API_URL", "").strip()
            or str(read_ctx_config(ctx, "agenthub_api_url", DEFAULT_API_URL) or DEFAULT_API_URL).strip()
        )
        valid_url = validate_agenthub_url(raw_url)
        if not valid_url:
            log.warning("phone-twin: invalid or insecure agenthub_api_url; falling back to unconfigured state")
        token = (
            os.getenv("AGENTHUB_API_TOKEN", "").strip()
            or str(read_ctx_config(ctx, "agenthub_api_token", "") or "").strip()
        )
        cf_id = (
            os.getenv("AGENTHUB_CF_CLIENT_ID", "").strip()
            or os.getenv("CF_ACCESS_CLIENT_ID", "").strip()
            or str(read_ctx_config(ctx, "agenthub_cf_client_id", "") or "").strip()
        )
        cf_secret = (
            os.getenv("AGENTHUB_CF_CLIENT_SECRET", "").strip()
            or os.getenv("CF_ACCESS_CLIENT_SECRET", "").strip()
            or str(read_ctx_config(ctx, "agenthub_cf_client_secret", "") or "").strip()
        )
        return cls(api_url=valid_url, api_token=token, cf_client_id=cf_id, cf_client_secret=cf_secret)

    @property
    def normalized_url(self) -> str:
        return validate_agenthub_url(self.api_url)

    @property
    def configured(self) -> bool:
        return bool(self.normalized_url and self.api_token.strip())

    def secrets(self) -> Tuple[str, ...]:
        vals = [s.strip() for s in (self.api_token, self.cf_client_secret) if isinstance(s, str) and s.strip()]
        return tuple(vals)


class AgentHubClient:
    """Authenticated HTTP client for AgentHub Gateway Remote v3 ``/v3/remote/*`` APIs."""

    def __init__(
        self,
        config: AgentHubConfig,
        http_client_factory: Optional[Callable[[], httpx.Client]] = None,
    ):
        self.config = config
        self._http_client_factory = http_client_factory

    def _new_client(self) -> httpx.Client:
        if self._http_client_factory is not None:
            return self._http_client_factory()
        return httpx.Client(timeout=httpx.Timeout(self.config.timeout_seconds, connect=8.0), follow_redirects=False)

    def _headers(self, url: str) -> Dict[str, str]:
        headers = {
            "Authorization": f"Bearer {self.config.api_token.strip()}",
            "Accept": "application/json",
            "Content-Type": "application/json",
        }
        if urlparse(url).scheme == "https" and self.config.cf_client_id and self.config.cf_client_secret:
            headers["CF-Access-Client-Id"] = self.config.cf_client_id
            headers["CF-Access-Client-Secret"] = self.config.cf_client_secret
        return headers

    def _request(
        self,
        method: str,
        path: str,
        *,
        params: Optional[dict] = None,
        json_body: Optional[dict] = None,
    ) -> Tuple[bool, Any, Optional[str]]:
        base_url = self.config.normalized_url
        if not base_url or not self.config.api_token.strip():
            return False, None, "AgentHub integration is not configured (missing AGENTHUB_API_TOKEN or valid AGENTHUB_API_URL)."
        url = f"{base_url}{path}"
        secrets = self.config.secrets()
        try:
            with self._new_client() as client:
                with client.stream(method, url, params=params, json=json_body, headers=self._headers(url)) as resp:
                    status = resp.status_code
                    if 300 <= status < 400:
                        loc = str(resp.headers.get("location") or "")
                        if "cloudflareaccess.com" in loc.lower() or "/cdn-cgi/access/login" in loc.lower():
                            return False, None, f"AgentHub blocked by Cloudflare Access redirect (HTTP {status})."
                        return False, None, f"AgentHub returned unexpected redirect (HTTP {status})."
                    if status in (401, 403):
                        return False, None, f"AgentHub authentication failed (HTTP {status})."
                    raw_len = resp.headers.get("content-length")
                    if raw_len is not None:
                        try:
                            if int(raw_len) > MAX_RESPONSE_BYTES:
                                return False, None, "AgentHub response exceeded 4 MiB safety limit."
                        except ValueError:
                            pass
                    buf = bytearray()
                    for chunk in resp.iter_bytes():
                        if len(buf) + len(chunk) > MAX_RESPONSE_BYTES:
                            return False, None, "AgentHub response exceeded 4 MiB safety limit."
                        buf.extend(chunk)
                    body_bytes = bytes(buf)
        except httpx.TimeoutException:
            return False, None, "AgentHub request timed out."
        except httpx.HTTPError as exc:
            return False, None, f"Could not reach AgentHub: {type(exc).__name__}."

        if status >= 400:
            preview = body_bytes[:400].decode("utf-8", errors="replace")
            return False, None, f"AgentHub returned HTTP {status}: {_redact_with_secrets(preview, secrets)}"
        if not body_bytes.strip():
            return True, {}, None
        try:
            return True, json.loads(body_bytes.decode("utf-8")), None
        except (ValueError, UnicodeDecodeError):
            return False, None, "AgentHub returned non-JSON response."

    def _resolve_host_generation(self, runner_id: str, hub_session_id: str) -> Tuple[Optional[str], Optional[str]]:
        path = f"/v3/remote/sessions/{quote(runner_id, safe='')}/{quote(hub_session_id, safe='')}"
        ok, data, err = self._request("GET", path)
        if not ok:
            return None, err or "Failed to fetch AgentHub session metadata for host_generation."
        if isinstance(data, dict):
            candidates: List[Any] = []
            binding = data.get("binding")
            if isinstance(binding, dict):
                candidates.append(binding.get("host_generation"))
            sess = data.get("session")
            if isinstance(sess, dict):
                sb = sess.get("binding")
                if isinstance(sb, dict):
                    candidates.append(sb.get("host_generation"))
                candidates.append(sess.get("host_generation"))
            candidates.append(data.get("host_generation"))
            runner = data.get("runner")
            if isinstance(runner, dict):
                hello = runner.get("hello")
                if isinstance(hello, dict):
                    candidates.append(hello.get("host_generation"))
            for cand in candidates:
                gen = _normalize_host_generation(cand)
                if gen is not None:
                    return gen, None
        return None, "AgentHub session detail did not contain a valid host_generation."

    def _post_runner_command(
        self,
        runner_id: str,
        hub_session_id: str,
        host_generation: str,
        command: dict,
    ) -> Tuple[bool, Any, Optional[str], str]:
        client_cmd_id = str(uuid.uuid4())
        body = {
            "client_cmd_id": client_cmd_id,
            "hub_session_id": hub_session_id,
            "host_generation": host_generation,
            "command": command,
        }
        path = f"/v3/remote/runners/{quote(runner_id, safe='')}/commands"
        ok, data, err = self._request("POST", path, json_body=body)
        return ok, data, err, client_cmd_id

    def list_sessions(
        self,
        *,
        status: str = "",
        machine_id: str = "",
        runner_id: str = "",
        limit: int = 20,
    ) -> str:
        secrets = self.config.secrets()
        if not _is_strict_int(limit):
            return _error("limit must be an integer.", secrets=secrets)
        cap = max(1, min(limit, MAX_SESSIONS))
        target_runner = (runner_id or machine_id or "").strip()
        params: Dict[str, Any] = {"limit": cap}
        if status:
            params["status"] = status
        if target_runner:
            params["runner"] = target_runner
        ok, data, err = self._request("GET", "/v3/remote/sessions", params=params)
        if not ok:
            return _error(err or "Failed to list AgentHub sessions.", secrets=secrets)
        runners_by_id = _index_runners(data.get("runners") if isinstance(data, dict) else [])
        raw_items = data.get("sessions", []) if isinstance(data, dict) else (data if isinstance(data, list) else [])
        projected_all = [_project_session(item, runners_by_id, secrets) for item in raw_items if isinstance(item, dict)]
        if status:
            want_status = status.strip().lower()
            projected_all = [s for s in projected_all if str(s.get("status") or "").lower() == want_status]
        if target_runner:
            projected_all = [s for s in projected_all if s.get("runner_id") == target_runner]
        sliced = len(projected_all) > cap
        projected = projected_all[:cap]
        payload: Dict[str, Any] = {"ok": True, "count": len(projected), "sessions": projected}
        if sliced:
            payload["truncated"] = True
        return _bounded_json(payload, secrets=secrets)

    def read_session(
        self,
        runner_id: str,
        hub_session_id: str = "",
        *,
        after: int = 0,
        limit: int = 40,
        after_seq: Optional[int] = None,
    ) -> str:
        secrets = self.config.secrets()
        if not _ID_RE.match(runner_id or "") or not _ID_RE.match(hub_session_id or ""):
            return _error("Invalid runner_id or hub_session_id.", secrets=secrets)
        if not _is_strict_int(after) or after < 0:
            return _error("after must be a non-negative integer.", secrets=secrets)
        if after_seq is not None:
            if not _is_strict_int(after_seq) or after_seq < 0:
                return _error("after_seq must be a non-negative integer.", secrets=secrets)
            if after == 0:
                after = after_seq
        if not _is_strict_int(limit):
            return _error("limit must be an integer.", secrets=secrets)
        cap = max(1, min(limit, MAX_EVENTS))
        params = {"runner": runner_id, "hub": hub_session_id, "after": after, "limit": cap}
        ok, data, err = self._request("GET", "/v3/remote/events", params=params)
        if not ok:
            return _error(err or "Failed to read AgentHub session events.", secrets=secrets)
        raw_events = data.get("events", []) if isinstance(data, dict) else (data if isinstance(data, list) else [])
        sliced = len(raw_events) > cap
        projected = [_project_event(ev, secrets) for ev in raw_events[-cap:] if isinstance(ev, dict)]
        next_cursor: Optional[int] = None
        if isinstance(data, dict):
            for key in ("next_cursor", "next_after", "next_seq"):
                val = data.get(key)
                if _is_strict_int(val):
                    next_cursor = val
                    break
        if next_cursor is None:
            cursors = [ev["cursor"] for ev in projected if _is_strict_int(ev.get("cursor"))]
            next_cursor = max(cursors) if cursors else after
        remote_truncated = bool(isinstance(data, dict) and (data.get("truncated") or data.get("has_more")))
        payload: Dict[str, Any] = {
            "ok": True,
            "runner_id": runner_id,
            "hub_session_id": hub_session_id,
            "count": len(projected),
            "next_cursor": next_cursor,
            "events": projected,
        }
        if sliced or remote_truncated:
            payload["truncated"] = True
        return _bounded_json(payload, secrets=secrets)

    def send_prompt(
        self,
        runner_id: str,
        hub_session_id: str,
        prompt: str,
        *,
        host_generation: Optional[Any] = None,
        interrupt: bool = False,
    ) -> str:
        secrets = self.config.secrets()
        if not _ID_RE.match(runner_id or "") or not _ID_RE.match(hub_session_id or ""):
            return _error("Invalid runner_id or hub_session_id.", secrets=secrets)
        if not isinstance(interrupt, bool):
            return _error("interrupt must be a boolean.", secrets=secrets)
        clean_prompt = clamp_text(prompt, MAX_PROMPT_CHARS, redact=False)
        if not clean_prompt and not interrupt:
            return _error("prompt must be non-empty unless interrupt=True.", secrets=secrets)
        if host_generation is not None:
            resolved_gen = _normalize_host_generation(host_generation)
            if resolved_gen is None:
                return _error("Invalid host_generation.", secrets=secrets)
        else:
            resolved_gen, gen_err = self._resolve_host_generation(runner_id, hub_session_id)
            if resolved_gen is None:
                return _error(gen_err or "Could not resolve host_generation.", secrets=secrets)

        interrupt_resp: Any = None
        interrupt_cmd_id: Optional[str] = None
        if interrupt:
            ok_i, data_i, err_i, interrupt_cmd_id = self._post_runner_command(
                runner_id, hub_session_id, resolved_gen, {"action": "interrupt"}
            )
            if not ok_i:
                return _error(err_i or "Failed to interrupt AgentHub session.", secrets=secrets)
            interrupt_resp = data_i
            if not clean_prompt:
                return _bounded_json(
                    {
                        "ok": True,
                        "runner_id": runner_id,
                        "hub_session_id": hub_session_id,
                        "host_generation": resolved_gen,
                        "action": "interrupt",
                        "client_cmd_id": interrupt_cmd_id,
                        "response": interrupt_resp,
                    },
                    secrets=secrets,
                )

        ok, data, err, cmd_id = self._post_runner_command(
            runner_id, hub_session_id, resolved_gen, {"action": "send_prompt", "text": clean_prompt}
        )
        if not ok:
            return _error(err or "Failed to dispatch prompt to AgentHub.", secrets=secrets)
        result: Dict[str, Any] = {
            "ok": True,
            "runner_id": runner_id,
            "hub_session_id": hub_session_id,
            "host_generation": resolved_gen,
            "action": "send_prompt",
            "client_cmd_id": cmd_id,
            "response": data,
        }
        if interrupt_cmd_id is not None:
            result["interrupt_client_cmd_id"] = interrupt_cmd_id
            result["interrupt_response"] = interrupt_resp
        return _bounded_json(result, secrets=secrets)

    def approve(
        self,
        runner_id: str,
        hub_session_id: str,
        approval_id: str,
        decision: str = "",
        *,
        host_generation: Optional[Any] = None,
        answer: str = "",
        is_question: bool = False,
    ) -> str:
        secrets = self.config.secrets()
        if (
            not _ID_RE.match(runner_id or "")
            or not _ID_RE.match(hub_session_id or "")
            or not _ID_RE.match(approval_id or "")
        ):
            return _error("Invalid runner_id, hub_session_id, or approval_id.", secrets=secrets)
        if not isinstance(is_question, bool):
            return _error("is_question must be a boolean.", secrets=secrets)

        command: dict
        action: str
        clean_decision = ""
        if is_question:
            clean_answer = clamp_text(answer, MAX_PROMPT_CHARS, redact=False)
            if not clean_answer:
                return _error("answer must be non-empty when is_question=True.", secrets=secrets)
            action = "answer_question"
            command = {"action": action, "question_id": approval_id, "answer": clean_answer}
        else:
            clean_decision = str(decision or "").strip().lower()
            if clean_decision not in ("approve", "deny"):
                return _error("decision must be 'approve' or 'deny'.", secrets=secrets)
            action = "resolve_approval"
            command = {"action": action, "approval_id": approval_id, "approved": clean_decision == "approve"}

        if host_generation is not None:
            resolved_gen = _normalize_host_generation(host_generation)
            if resolved_gen is None:
                return _error("Invalid host_generation.", secrets=secrets)
        else:
            resolved_gen, gen_err = self._resolve_host_generation(runner_id, hub_session_id)
            if resolved_gen is None:
                return _error(gen_err or "Could not resolve host_generation.", secrets=secrets)

        ok, data, err, cmd_id = self._post_runner_command(runner_id, hub_session_id, resolved_gen, command)
        if not ok:
            return _error(err or "Failed to submit AgentHub response.", secrets=secrets)
        out: Dict[str, Any] = {
            "ok": True,
            "runner_id": runner_id,
            "hub_session_id": hub_session_id,
            "host_generation": resolved_gen,
            "action": action,
            "approval_id": approval_id,
            "client_cmd_id": cmd_id,
            "response": data,
        }
        if clean_decision:
            out["decision"] = clean_decision
        return _bounded_json(out, secrets=secrets)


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


def register_agenthub_tools(ctx, client: AgentHubClient) -> None:
    """Register the 4 AgentHub Remote v3 control tools with dynamic uncached checks."""

    def _guard() -> Optional[str]:
        if on_messaging_platform():
            return _error("AgentHub remote control tools are unavailable on untrusted messaging platforms.")
        return None

    def _available() -> bool:
        return client.config.configured and not on_messaging_platform()

    check = wrap_no_cache_check(_available)

    def handle_list(args: dict, **_kwargs) -> str:
        if blocked := _guard():
            return blocked
        raw_limit = args.get("limit", 20)
        if not _is_strict_int(raw_limit):
            return _error("limit must be an integer.")
        return client.list_sessions(
            status=str(args.get("status") or "").strip(),
            runner_id=str(args.get("runner_id") or "").strip(),
            machine_id=str(args.get("machine_id") or "").strip(),
            limit=raw_limit,
        )

    def handle_read(args: dict, **_kwargs) -> str:
        if blocked := _guard():
            return blocked
        runner_id = str(args.get("runner_id") or "").strip()
        hub_id = str(args.get("hub_session_id") or args.get("session_id") or "").strip()
        raw_after = args.get("after") if "after" in args else args.get("after_seq", 0)
        raw_limit = args.get("limit", 40)
        if not _is_strict_int(raw_after):
            return _error("after must be an integer.")
        if not _is_strict_int(raw_limit):
            return _error("limit must be an integer.")
        return client.read_session(runner_id, hub_id, after=raw_after, limit=raw_limit)

    def handle_send(args: dict, **_kwargs) -> str:
        if blocked := _guard():
            return blocked
        runner_id = str(args.get("runner_id") or "").strip()
        hub_id = str(args.get("hub_session_id") or args.get("session_id") or "").strip()
        interrupt = args.get("interrupt", False)
        if not isinstance(interrupt, bool):
            return _error("interrupt must be a boolean.")
        return client.send_prompt(
            runner_id,
            hub_id,
            str(args.get("prompt") or ""),
            host_generation=args.get("host_generation"),
            interrupt=interrupt,
        )

    def handle_approve(args: dict, **_kwargs) -> str:
        if blocked := _guard():
            return blocked
        runner_id = str(args.get("runner_id") or "").strip()
        hub_id = str(args.get("hub_session_id") or args.get("session_id") or "").strip()
        is_question = args.get("is_question", False)
        if not isinstance(is_question, bool):
            return _error("is_question must be a boolean.")
        return client.approve(
            runner_id,
            hub_id,
            str(args.get("approval_id") or "").strip(),
            str(args.get("decision") or ""),
            host_generation=args.get("host_generation"),
            answer=str(args.get("answer") or ""),
            is_question=is_question,
        )

    ctx.register_tool(name="agenthub_list_sessions", toolset=TOOLSET, schema=AGENTHUB_SCHEMAS["agenthub_list_sessions"], handler=handle_list, check_fn=check, emoji="🖥️")
    ctx.register_tool(name="agenthub_read_session", toolset=TOOLSET, schema=AGENTHUB_SCHEMAS["agenthub_read_session"], handler=handle_read, check_fn=check, emoji="📜")
    ctx.register_tool(name="agenthub_send_prompt", toolset=TOOLSET, schema=AGENTHUB_SCHEMAS["agenthub_send_prompt"], handler=handle_send, check_fn=check, emoji="✉️")
    ctx.register_tool(name="agenthub_approve", toolset=TOOLSET, schema=AGENTHUB_SCHEMAS["agenthub_approve"], handler=handle_approve, check_fn=check, emoji="✅")
