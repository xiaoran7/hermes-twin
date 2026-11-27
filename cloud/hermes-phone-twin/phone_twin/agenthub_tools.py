"""AgentHub Gateway API integration tools (Remote v3 parity, fail-closed, bounded, redacted).

Registers ``agenthub_list_sessions``, ``agenthub_read_session``, ``agenthub_send_prompt``, and
``agenthub_approve`` targeting ``AGENTHUB_API_URL`` (default ``http://127.0.0.1:3101``) with
Bearer token auth (``AGENTHUB_API_TOKEN``), pre-authenticated Cookie session auth
(``AGENTHUB_SESSION_COOKIE``), or Email+Password ``POST /v1/auth/login`` Cookie session auth
(``AGENTHUB_EMAIL`` / ``AGENTHUB_PASSWORD``), plus optional HTTPS-only Cloudflare Access headers.
"""

from __future__ import annotations

import json
import logging
import os
import threading
import uuid
from dataclasses import dataclass
from typing import Any, Callable, Dict, List, Optional, Tuple
from urllib.parse import quote, urlparse

import httpx

from .agenthub_wire import (
    AGENTHUB_SCHEMAS,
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
    _read_bounded_response,
    _redact_with_secrets,
    cookie_secret_variants,
    extract_session_cookie,
    is_valid_cookie_pair,
    parse_session_cookie_config,
    validate_agenthub_url,
)
from .hermes_compat import clamp_text, on_messaging_platform, read_ctx_config, trusted_tool_surface, wrap_no_cache_check

log = logging.getLogger(__name__)

TOOLSET = "phone_agenthub"
DEFAULT_API_URL = "http://127.0.0.1:3101"
DEFAULT_TIMEOUT_SECONDS = 20.0


@dataclass(frozen=True)
class AgentHubConfig:
    api_url: str = DEFAULT_API_URL
    api_token: str = ""
    email: str = ""
    password: str = ""
    session_cookie: str = ""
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
        email = (
            os.getenv("AGENTHUB_EMAIL", "").strip()
            or str(read_ctx_config(ctx, "agenthub_email", "") or "").strip()
        )
        env_password = os.getenv("AGENTHUB_PASSWORD")
        if env_password:
            password = env_password
        else:
            raw_ctx_pw = read_ctx_config(ctx, "agenthub_password", "")
            password = str(raw_ctx_pw) if raw_ctx_pw not in (None, "") else ""
        session_cookie = (
            os.getenv("AGENTHUB_SESSION_COOKIE", "").strip()
            or str(read_ctx_config(ctx, "agenthub_session_cookie", "") or "").strip()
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
        return cls(
            api_url=valid_url,
            api_token=token,
            email=email,
            password=password,
            session_cookie=session_cookie,
            cf_client_id=cf_id,
            cf_client_secret=cf_secret,
        )

    @property
    def normalized_url(self) -> str:
        return validate_agenthub_url(self.api_url)

    @property
    def parsed_session_cookie(self) -> Optional[Tuple[str, str]]:
        base_url = self.normalized_url
        if not base_url or not self.session_cookie.strip():
            return None
        return parse_session_cookie_config(self.session_cookie, scheme=urlparse(base_url).scheme)

    @property
    def has_login_credentials(self) -> bool:
        return bool(self.email.strip() and self.password)

    @property
    def configured(self) -> bool:
        return bool(
            self.normalized_url
            and (self.api_token.strip() or self.parsed_session_cookie is not None or self.has_login_credentials)
        )

    def secrets(self) -> Tuple[str, ...]:
        vals: List[str] = []
        for s in (self.api_token, self.cf_client_secret):
            if isinstance(s, str) and s.strip():
                vals.append(s.strip())
        if isinstance(self.password, str) and self.password and not self.password.isspace():
            vals.append(self.password)
            stripped_pw = self.password.strip()
            if stripped_pw != self.password and len(stripped_pw) >= 8:
                vals.append(stripped_pw)
        vals.extend(cookie_secret_variants(self.session_cookie, self.parsed_session_cookie))
        return tuple(dict.fromkeys(vals))


class AgentHubClient:
    """Authenticated HTTP client for AgentHub Gateway Remote v3 ``/v3/remote/*`` APIs."""

    def __init__(
        self,
        config: AgentHubConfig,
        http_client_factory: Optional[Callable[[], httpx.Client]] = None,
    ):
        self.config = config
        self._http_client_factory = http_client_factory
        self._state_lock = threading.Lock()
        self._login_lock = threading.Lock()
        self._runtime_cookie: Optional[Tuple[str, str]] = None
        self._static_cookie_invalidated = False
        self._prefer_cookie_over_bearer = False

    def _new_client(self) -> httpx.Client:
        if self._http_client_factory is not None:
            return self._http_client_factory()
        return httpx.Client(
            timeout=httpx.Timeout(self.config.timeout_seconds, connect=8.0),
            follow_redirects=False,
            trust_env=False,
        )

    def _secrets(self) -> Tuple[str, ...]:
        base = list(self.config.secrets())
        with self._state_lock:
            runtime = self._runtime_cookie
        if runtime is not None:
            base.extend(cookie_secret_variants("", runtime))
        return tuple(dict.fromkeys(base))

    def _base_headers(self, url: str) -> Dict[str, str]:
        headers = {
            "Accept": "application/json",
            "Content-Type": "application/json",
        }
        if urlparse(url).scheme == "https" and self.config.cf_client_id and self.config.cf_client_secret:
            headers["CF-Access-Client-Id"] = self.config.cf_client_id
            headers["CF-Access-Client-Secret"] = self.config.cf_client_secret
        return headers

    def _headers(
        self,
        url: str,
        cookie: Optional[Tuple[str, str]] = None,
        *,
        include_bearer: bool = True,
    ) -> Dict[str, str]:
        headers = self._base_headers(url)
        token = self.config.api_token.strip()
        if include_bearer and token:
            headers["Authorization"] = f"Bearer {token}"
        if cookie is not None:
            scheme = urlparse(url).scheme
            c_name, c_val = cookie
            if is_valid_cookie_pair(c_name, c_val, scheme=scheme):
                headers["Cookie"] = f"{c_name}={c_val}"
        return headers

    def _current_cookie(self, scheme: str) -> Optional[Tuple[str, str]]:
        with self._state_lock:
            runtime = self._runtime_cookie
            static_invalidated = self._static_cookie_invalidated
        if runtime is not None and is_valid_cookie_pair(*runtime, scheme=scheme):
            return runtime
        if not static_invalidated:
            static = parse_session_cookie_config(self.config.session_cookie, scheme=scheme)
            if static is not None:
                return static
        return None

    def _login_locked(
        self,
        client: httpx.Client,
        base_url: str,
        *,
        drop_bearer: bool = False,
    ) -> Tuple[Optional[Tuple[str, str]], Optional[str]]:
        """Authenticate via ``POST /v1/auth/login`` while holding ``_login_lock`` (not ``_state_lock``)."""
        login_url = f"{base_url}/v1/auth/login"
        scheme = urlparse(base_url).scheme
        payload = {"email": self.config.email.strip(), "password": self.config.password}
        secrets = self.config.secrets()
        try:
            client.cookies.clear()
            with client.stream(
                "POST",
                login_url,
                json=payload,
                headers=self._base_headers(login_url),
                follow_redirects=False,
            ) as resp:
                status = resp.status_code
                set_cookies = resp.headers.get_list("set-cookie")
                loc = str(resp.headers.get("location") or "")
                body_bytes: bytes = b""
                if not (300 <= status < 400 or status in (401, 403)):
                    read_bytes, limit_err = _read_bounded_response(resp)
                    if limit_err is not None:
                        return None, limit_err
                    body_bytes = read_bytes or b""
        except httpx.TimeoutException:
            return None, "AgentHub login timed out."
        except httpx.HTTPError as exc:
            return None, f"Could not reach AgentHub login: {type(exc).__name__}."
        finally:
            client.cookies.clear()

        if 300 <= status < 400:
            if "cloudflareaccess.com" in loc.lower() or "/cdn-cgi/access/login" in loc.lower():
                return None, f"AgentHub login blocked by Cloudflare Access redirect (HTTP {status})."
            return None, f"AgentHub login returned unexpected redirect (HTTP {status})."
        if status in (401, 403):
            return None, f"AgentHub login authentication failed (HTTP {status})."
        if status >= 400:
            full_text = body_bytes.decode("utf-8", errors="replace")
            redacted = _redact_with_secrets(full_text, secrets)[:300]
            return None, f"AgentHub login failed (HTTP {status}): {redacted}"

        cookie = extract_session_cookie(set_cookies, scheme=scheme)
        with self._state_lock:
            if cookie is None:
                self._runtime_cookie = None
                return None, "AgentHub login did not return a valid session cookie."
            self._runtime_cookie = cookie
            self._static_cookie_invalidated = True
            if drop_bearer:
                self._prefer_cookie_over_bearer = True
        return cookie, None

    def _ensure_login(
        self,
        client: httpx.Client,
        base_url: str,
    ) -> Tuple[Optional[Tuple[str, str]], Optional[str], bool]:
        """Return ``(cookie, error, performed_fresh_login)``."""
        scheme = urlparse(base_url).scheme
        existing = self._current_cookie(scheme)
        if existing is not None:
            return existing, None, False
        with self._login_lock:
            with self._state_lock:
                runtime = self._runtime_cookie
                static_invalidated = self._static_cookie_invalidated
            if runtime is not None and is_valid_cookie_pair(*runtime, scheme=scheme):
                return runtime, None, True
            if not static_invalidated:
                static = parse_session_cookie_config(self.config.session_cookie, scheme=scheme)
                if static is not None:
                    return static, None, False
            cookie, err = self._login_locked(client, base_url)
            return cookie, err, cookie is not None

    def _relogin_after_401(
        self,
        client: httpx.Client,
        base_url: str,
        failed_cookie: Optional[Tuple[str, str]],
        *,
        drop_bearer: bool = False,
    ) -> Tuple[Optional[Tuple[str, str]], Optional[str]]:
        scheme = urlparse(base_url).scheme
        with self._login_lock:
            with self._state_lock:
                runtime = self._runtime_cookie
                if (
                    runtime is not None
                    and runtime != failed_cookie
                    and is_valid_cookie_pair(*runtime, scheme=scheme)
                ):
                    if drop_bearer:
                        self._prefer_cookie_over_bearer = True
                    return runtime, None
                self._runtime_cookie = None
                self._static_cookie_invalidated = True
            return self._login_locked(client, base_url, drop_bearer=drop_bearer)

    def _request(
        self,
        method: str,
        path: str,
        *,
        params: Optional[dict] = None,
        json_body: Optional[dict] = None,
    ) -> Tuple[bool, Any, Optional[str]]:
        base_url = self.config.normalized_url
        if not self.config.configured:
            return (
                False,
                None,
                "AgentHub integration is not configured (missing valid AGENTHUB_API_URL or auth credentials).",
            )
        url = f"{base_url}{path}"
        scheme = urlparse(url).scheme
        try:
            with self._new_client() as client:
                with self._state_lock:
                    prefer_cookie = self._prefer_cookie_over_bearer
                use_bearer = bool(self.config.api_token.strip()) and not prefer_cookie
                cookie = self._current_cookie(scheme)
                logged_in_this_request = False
                if cookie is None and self.config.has_login_credentials and not use_bearer:
                    cookie, login_err, logged_in_this_request = self._ensure_login(client, base_url)
                    if login_err is not None:
                        return False, None, login_err

                for attempt in range(2):
                    client.cookies.clear()
                    need_relogin = False
                    with client.stream(
                        method,
                        url,
                        params=params,
                        json=json_body,
                        headers=self._headers(url, cookie, include_bearer=use_bearer),
                        follow_redirects=False,
                    ) as resp:
                        status = resp.status_code
                        if 300 <= status < 400:
                            loc = str(resp.headers.get("location") or "")
                            if "cloudflareaccess.com" in loc.lower() or "/cdn-cgi/access/login" in loc.lower():
                                return False, None, f"AgentHub blocked by Cloudflare Access redirect (HTTP {status})."
                            return False, None, f"AgentHub returned unexpected redirect (HTTP {status})."
                        if (
                            status == 401
                            and attempt == 0
                            and self.config.has_login_credentials
                            and not logged_in_this_request
                        ):
                            need_relogin = True
                        elif status in (401, 403):
                            return False, None, f"AgentHub authentication failed (HTTP {status})."
                        else:
                            read_bytes, limit_err = _read_bounded_response(resp)
                            if limit_err is not None:
                                return False, None, limit_err
                            body_bytes = read_bytes or b""
                    if need_relogin:
                        cookie, relogin_err = self._relogin_after_401(
                            client, base_url, cookie, drop_bearer=use_bearer
                        )
                        if relogin_err is not None:
                            return False, None, relogin_err
                        use_bearer = False
                        logged_in_this_request = True
                        continue
                    break
        except httpx.TimeoutException:
            return False, None, "AgentHub request timed out."
        except httpx.HTTPError as exc:
            return False, None, f"Could not reach AgentHub: {type(exc).__name__}."

        secrets = self._secrets()
        if status >= 400:
            full_text = body_bytes.decode("utf-8", errors="replace")
            redacted = _redact_with_secrets(full_text, secrets)[:400]
            return False, None, f"AgentHub returned HTTP {status}: {redacted}"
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
        if not _is_strict_int(limit):
            return _error("limit must be an integer.", secrets=self._secrets())
        cap = max(1, min(limit, MAX_SESSIONS))
        target_runner = (runner_id or machine_id or "").strip()
        params: Dict[str, Any] = {"limit": cap}
        if status:
            params["status"] = status
        if target_runner:
            params["runner"] = target_runner
        ok, data, err = self._request("GET", "/v3/remote/sessions", params=params)
        secrets = self._secrets()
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
        if not _ID_RE.match(runner_id or "") or not _ID_RE.match(hub_session_id or ""):
            return _error("Invalid runner_id or hub_session_id.", secrets=self._secrets())
        if not _is_strict_int(after) or after < 0:
            return _error("after must be a non-negative integer.", secrets=self._secrets())
        if after_seq is not None:
            if not _is_strict_int(after_seq) or after_seq < 0:
                return _error("after_seq must be a non-negative integer.", secrets=self._secrets())
            if after == 0:
                after = after_seq
        if not _is_strict_int(limit):
            return _error("limit must be an integer.", secrets=self._secrets())
        cap = max(1, min(limit, MAX_EVENTS))
        params = {"runner": runner_id, "hub": hub_session_id, "after": after, "limit": cap}
        ok, data, err = self._request("GET", "/v3/remote/events", params=params)
        secrets = self._secrets()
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
        return _bounded_json(payload, secrets=secrets, fallback_cursor=after)

    def send_prompt(
        self,
        runner_id: str,
        hub_session_id: str,
        prompt: str,
        *,
        host_generation: Optional[Any] = None,
        interrupt: bool = False,
    ) -> str:
        if not _ID_RE.match(runner_id or "") or not _ID_RE.match(hub_session_id or ""):
            return _error("Invalid runner_id or hub_session_id.", secrets=self._secrets())
        if not isinstance(interrupt, bool):
            return _error("interrupt must be a boolean.", secrets=self._secrets())
        clean_prompt = clamp_text(prompt, MAX_PROMPT_CHARS, redact=False)
        if not clean_prompt and not interrupt:
            return _error("prompt must be non-empty unless interrupt=True.", secrets=self._secrets())
        if host_generation is not None:
            resolved_gen = _normalize_host_generation(host_generation)
            if resolved_gen is None:
                return _error("Invalid host_generation.", secrets=self._secrets())
        else:
            resolved_gen, gen_err = self._resolve_host_generation(runner_id, hub_session_id)
            if resolved_gen is None:
                return _error(gen_err or "Could not resolve host_generation.", secrets=self._secrets())

        interrupt_resp: Any = None
        interrupt_cmd_id: Optional[str] = None
        if interrupt:
            ok_i, data_i, err_i, interrupt_cmd_id = self._post_runner_command(
                runner_id, hub_session_id, resolved_gen, {"action": "interrupt"}
            )
            if not ok_i:
                return _error(err_i or "Failed to interrupt AgentHub session.", secrets=self._secrets())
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
                    secrets=self._secrets(),
                )

        ok, data, err, cmd_id = self._post_runner_command(
            runner_id, hub_session_id, resolved_gen, {"action": "send_prompt", "text": clean_prompt}
        )
        secrets = self._secrets()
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
        if (
            not _ID_RE.match(runner_id or "")
            or not _ID_RE.match(hub_session_id or "")
            or not _ID_RE.match(approval_id or "")
        ):
            return _error("Invalid runner_id, hub_session_id, or approval_id.", secrets=self._secrets())
        if not isinstance(is_question, bool):
            return _error("is_question must be a boolean.", secrets=self._secrets())

        command: dict
        action: str
        clean_decision = ""
        if is_question:
            clean_answer = clamp_text(answer, MAX_PROMPT_CHARS, redact=False)
            if not clean_answer:
                return _error("answer must be non-empty when is_question=True.", secrets=self._secrets())
            action = "answer_question"
            command = {"action": action, "question_id": approval_id, "answer": clean_answer}
        else:
            clean_decision = str(decision or "").strip().lower()
            if clean_decision not in ("approve", "deny"):
                return _error("decision must be 'approve' or 'deny'.", secrets=self._secrets())
            action = "resolve_approval"
            command = {"action": action, "approval_id": approval_id, "approved": clean_decision == "approve"}

        if host_generation is not None:
            resolved_gen = _normalize_host_generation(host_generation)
            if resolved_gen is None:
                return _error("Invalid host_generation.", secrets=self._secrets())
        else:
            resolved_gen, gen_err = self._resolve_host_generation(runner_id, hub_session_id)
            if resolved_gen is None:
                return _error(gen_err or "Could not resolve host_generation.", secrets=self._secrets())

        ok, data, err, cmd_id = self._post_runner_command(runner_id, hub_session_id, resolved_gen, command)
        secrets = self._secrets()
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


def register_agenthub_tools(ctx, client: AgentHubClient) -> None:
    """Register the 4 AgentHub Remote v3 control tools with dynamic uncached checks."""

    def _guard() -> Optional[str]:
        if not trusted_tool_surface() or on_messaging_platform():
            return _error("AgentHub remote control tools are unavailable on untrusted or messaging platforms.")
        return None

    def _available() -> bool:
        return client.config.configured and trusted_tool_surface() and not on_messaging_platform()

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
