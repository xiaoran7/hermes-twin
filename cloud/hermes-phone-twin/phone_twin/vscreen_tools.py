"""3 slim Shizuku VirtualDisplay tools backed by Agent-VScreen ``/v2/run`` or Phone-Shell Bridge.

Registers only ``phone_screen_launch``, ``phone_screen_act``, and ``phone_screen_observe``:
1. Recoverable UI states return a normal JSON or Hermes ``_multimodal`` result with
   ``ok: false, recoverable: true`` plus the attached screenshot without tripping error breakers.
2. Fatal/non-recoverable failures emit ``_transport_error(...)`` so Hermes loop guardrails fire.
3. Duplicate ``structuredContent`` + prose ``text`` bloat is stripped to one compact redacted summary.
"""

from __future__ import annotations

import base64
from collections import OrderedDict
import hashlib
import json
import logging
import os
import threading
import uuid
from dataclasses import dataclass
from typing import Any, Callable, Dict, List, Optional, Tuple
from urllib.parse import urljoin, urlparse

import httpx

from .hermes_compat import (
    on_messaging_platform,
    read_ctx_config,
    trusted_tool_surface,
    turn_connection,
    wrap_no_cache_check,
)
from .phone_bridge import Phones
from .phone_schemas import VSCREEN_BRIDGE_TOOL
from .store import parse_origin_parts
from .vscreen_format import (
    BENIGN_DISARMED_ACTIONS,
    FATAL_VSCREEN_CODES,
    MAX_PASSTHROUGH_CHARS,
    MAX_SCREENSHOT_BYTES,
    MAX_SHOT_SESSIONS,
    RECOVERABLE_UI_CODES,
    _SESSION_RE,
    _already_disarmed_response,
    _attach_relayed_events,
    _bounded_passthrough,
    _clamp_redacted,
    _clean_session,
    _compact_notes,
    _compact_screen,
    _compact_steps,
    _detect_mime,
    _extract_image_url,
    _extract_inline_image,
    _is_not_armed_error,
    _not_armed_response,
    _redact_secret,
    _transport_error,
    build_act_argv,
)
from .vscreen_wake import VScreenWakeStore

log = logging.getLogger(__name__)

TOOLSET = "phone_vscreen"
DEFAULT_TIMEOUT_SECONDS = 65.0


@dataclass(frozen=True)
class VScreenConfig:
    url: str = ""
    token: str = ""
    default_session: str = "default"
    lang: str = ""
    timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS

    @classmethod
    def from_env_and_ctx(cls, ctx: Any = None) -> "VScreenConfig":
        raw_url = (
            os.getenv("HERMES_TWIN_VSCREEN_URL", "").strip()
            or str(read_ctx_config(ctx, "vscreen_url", "") or "").strip()
        ).rstrip("/")
        clean_url = ""
        if raw_url:
            parts = parse_origin_parts(raw_url, allow_http=True)
            if parts is not None:
                clean_url = parts[3]
            else:
                log.warning("phone-twin: ignoring malformed vscreen_url (expected http(s)://host[:port])")
        token = (
            os.getenv("HERMES_TWIN_VSCREEN_TOKEN", "").strip()
            or str(read_ctx_config(ctx, "vscreen_token", "") or "").strip()
        )
        session = (
            os.getenv("HERMES_TWIN_VSCREEN_SESSION", "").strip()
            or str(read_ctx_config(ctx, "vscreen_session", "default") or "default").strip()
        )
        if not _SESSION_RE.match(session):
            session = "default"
        lang = os.getenv("HERMES_TWIN_VSCREEN_LANG", "").strip().lower()
        if lang not in ("zh", "en"):
            lang = ""
        return cls(url=clean_url, token=token, default_session=session, lang=lang)

    @property
    def direct_configured(self) -> bool:
        return bool(self.url)


class VScreenRunner:
    """Executes Agent-VScreen commands over Direct HTTP ``/v2/run`` or Phone-Shell Bridge."""

    def __init__(
        self,
        config: VScreenConfig,
        phones: Optional[Phones] = None,
        wake_store: Optional[VScreenWakeStore] = None,
        http_client_factory: Optional[Callable[[], httpx.Client]] = None,
    ):
        self.config = config
        self.phones = phones
        self.wake_store = wake_store
        self._http_client_factory = http_client_factory
        self._shot_lock = threading.Lock()
        self._last_shot_hash: OrderedDict[str, str] = OrderedDict()

    def _route_bridge_phone(self, sid: Optional[str] = None) -> Tuple[Optional[str], Optional[str]]:
        if self.phones is None:
            return None, None
        effective_sid = turn_connection() if sid is None else sid
        return self.phones.route(VSCREEN_BRIDGE_TOOL, sid=effective_sid)

    def is_armed_for(self, sid: Optional[str] = None) -> bool:
        """True when direct HTTP is configured or the routed phone for ``sid`` offers Shizuku bridge."""
        if self.config.direct_configured:
            return True
        device_id, _refusal = self._route_bridge_phone(sid=sid)
        return device_id is not None

    @property
    def is_armed(self) -> bool:
        """True when either direct Agent-VScreen HTTP or the routed paired phone Shizuku bridge is ready."""
        return self.is_armed_for()

    def _new_client(self) -> httpx.Client:
        if self._http_client_factory is not None:
            return self._http_client_factory()
        timeout = httpx.Timeout(self.config.timeout_seconds, connect=10.0)
        return httpx.Client(timeout=timeout, follow_redirects=False, trust_env=False)

    def _headers(self, session: str, lang: str = "") -> Dict[str, str]:
        headers = {"Content-Type": "application/json", "X-VScreen-Session": session}
        if self.config.token:
            headers["Authorization"] = f"Bearer {self.config.token}"
        use_lang = lang if lang in ("zh", "en") else self.config.lang
        if use_lang:
            headers["X-VScreen-Lang"] = use_lang
        return headers

    def _fetch_same_origin_image(self, client: httpx.Client, image_ref: str, session: str) -> Optional[Tuple[str, str]]:
        """Download a single screenshot only from the configured VScreen origin (SSRF-safe, capped)."""
        base = self.config.url
        if not base:
            return None
        full_url = urljoin(base + "/", image_ref)
        parsed_base, parsed_img = urlparse(base), urlparse(full_url)
        if (parsed_base.scheme, parsed_base.netloc.lower()) != (parsed_img.scheme, parsed_img.netloc.lower()):
            log.warning("phone-twin: refused cross-origin vscreen image URL")
            return None
        headers = {"X-VScreen-Session": session}
        if self.config.token:
            headers["Authorization"] = f"Bearer {self.config.token}"
        try:
            with client.stream("GET", full_url, headers=headers) as resp:
                if resp.status_code != 200:
                    return None
                raw_len = resp.headers.get("content-length")
                if raw_len is not None:
                    try:
                        if int(raw_len) > MAX_SCREENSHOT_BYTES:
                            return None
                    except ValueError:
                        pass
                buf = bytearray()
                for chunk in resp.iter_bytes():
                    if len(buf) + len(chunk) > MAX_SCREENSHOT_BYTES:
                        return None
                    buf.extend(chunk)
                content = bytes(buf)
                ct = resp.headers.get("content-type", "")
        except httpx.HTTPError as exc:
            log.debug("phone-twin: vscreen screenshot fetch failed: %s", type(exc).__name__)
            return None
        if not content:
            return None
        mime = _detect_mime(content, ct)
        digest = hashlib.sha256(content).hexdigest()
        return f"data:{mime};base64,{base64.b64encode(content).decode('ascii')}", digest

    def run_command(
        self,
        argv: List[str],
        *,
        session: Optional[str] = None,
        request_id: Optional[str] = None,
        lang: str = "",
        force_image: bool = False,
        session_id: str = "",
    ) -> str | dict:
        """Execute one VScreen argv list via direct HTTP or phone bridge and format result."""
        sess = _clean_session(session, self.config.default_session)
        req_id = str(request_id or "").strip()[:64] or uuid.uuid4().hex
        verb = argv[0].strip().lower() if argv else ""
        if self.config.direct_configured:
            return self._run_direct(argv, session=sess, request_id=req_id, lang=lang, force_image=force_image)
        if self.phones is not None:
            sid = turn_connection()
            device_id, _refusal = self._route_bridge_phone(sid=sid)
            if device_id is None:
                if verb in BENIGN_DISARMED_ACTIONS:
                    return _already_disarmed_response(sess)
                return _not_armed_response(sess)
            return self._run_bridge(
                argv,
                session=sess,
                request_id=req_id,
                lang=lang,
                force_image=force_image,
                session_id=session_id,
                sid=sid,
            )
        return _transport_error(
            "VSCREEN_UNCONFIGURED",
            "Agent-VScreen is not configured: set vscreen_url (HERMES_TWIN_VSCREEN_URL) or enable "
            "phone_vscreen_run on the paired phone shell.",
            session=sess,
        )

    def _run_direct(
        self,
        argv: List[str],
        *,
        session: str,
        request_id: str,
        lang: str,
        force_image: bool,
    ) -> str | dict:
        payload = {"args": argv, "session": session, "request_id": request_id}
        url = f"{self.config.url}/v2/run"
        tok = self.config.token
        try:
            with self._new_client() as client:
                resp = client.post(url, json=payload, headers=self._headers(session, lang))
                if resp.status_code in (401, 403):
                    return _transport_error("AUTH_FAILED", f"Agent-VScreen rejected credentials (HTTP {resp.status_code}).", session=session, token=tok)
                if resp.status_code >= 400:
                    preview = _redact_secret(resp.text, tok)[:300]
                    return _transport_error(
                        f"HTTP_{resp.status_code}",
                        f"Agent-VScreen returned HTTP {resp.status_code}: {preview}",
                        session=session,
                        token=tok,
                    )
                try:
                    raw = resp.json()
                except ValueError:
                    return _transport_error("BAD_RESPONSE", "Agent-VScreen returned non-JSON response.", session=session, token=tok)
                if not isinstance(raw, dict):
                    return _transport_error("BAD_RESPONSE", "Agent-VScreen returned unexpected payload shape.", session=session, token=tok)

                shot = _extract_inline_image(raw)
                if shot is None:
                    image_ref = _extract_image_url(raw)
                    if image_ref:
                        shot = self._fetch_same_origin_image(client, image_ref, session)
                return self._format_result(raw, session=session, shot=shot, force_image=force_image, transport="direct_http")
        except httpx.TimeoutException:
            return _transport_error("TIMEOUT", "Agent-VScreen did not answer before timeout.", session=session, token=tok)
        except httpx.HTTPError as exc:
            return _transport_error("TRANSPORT_ERROR", f"Could not reach Agent-VScreen: {type(exc).__name__}.", session=session, token=tok)

    def _run_bridge(
        self,
        argv: List[str],
        *,
        session: str,
        request_id: str,
        lang: str,
        force_image: bool,
        session_id: str,
        sid: Optional[str] = None,
    ) -> str | dict:
        assert self.phones is not None
        verb = argv[0].strip().lower() if argv else ""
        effective_sid = turn_connection() if sid is None else sid
        ok, raw, err = self.phones.call_raw(
            VSCREEN_BRIDGE_TOOL,
            {"args": argv, "session": session, "request_id": request_id, "lang": lang or self.config.lang},
            session_id=session_id,
            sid=effective_sid,
        )
        if not ok:
            if _is_not_armed_error(err):
                if verb in BENIGN_DISARMED_ACTIONS:
                    return _already_disarmed_response(session)
                return _not_armed_response(session)
            return _transport_error("BRIDGE_ERROR", err or "Phone shell VScreen bridge failed.", session=session, token=self.config.token)
        if not isinstance(raw, dict):
            return _transport_error("BAD_RESPONSE", "Phone shell returned invalid VScreen payload.", session=session, token=self.config.token)
        if not raw.get("ok") and str(raw.get("code") or "").strip().upper() in ("PHONE_SCREEN_NOT_ARMED", "DISARMED"):
            if verb in BENIGN_DISARMED_ACTIONS:
                return _already_disarmed_response(session)
            return _not_armed_response(session)
        shot = _extract_inline_image(raw)
        return self._format_result(raw, session=session, shot=shot, force_image=force_image, transport="phone_bridge")

    def _format_result(
        self,
        raw: dict,
        *,
        session: str,
        shot: Optional[Tuple[str, str]],
        force_image: bool,
        transport: str,
    ) -> str | dict:
        tok = self.config.token
        ok = bool(raw.get("ok"))
        code = str(raw.get("code") or ("OK" if ok else "STEP_MISSED")).strip().upper()
        if not ok and code in FATAL_VSCREEN_CODES:
            detail = raw.get("message") or raw.get("error") or raw.get("text") or code
            return _transport_error(code, str(detail), session=session, token=tok)

        if ok:
            recoverable = False
        elif "recoverable" in raw and isinstance(raw["recoverable"], bool):
            recoverable = bool(raw["recoverable"])
        else:
            recoverable = (
                code in RECOVERABLE_UI_CODES
                or isinstance(raw.get("screen"), dict)
                or shot is not None
            )

        if not ok and not recoverable:
            detail = raw.get("message") or raw.get("error") or raw.get("text") or code
            return _transport_error(code, str(detail), session=session, token=tok)

        summary: Dict[str, Any] = {
            "ok": ok,
            "recoverable": recoverable,
            "code": code,
            "session": str(raw.get("session") or session),
            "transport": transport,
        }
        if isinstance(raw.get("next"), str) and raw["next"].strip():
            summary["next"] = raw["next"].strip()
        elif recoverable:
            summary["next"] = "look"
        if isinstance(raw.get("outcome"), str) and raw["outcome"].strip():
            summary["outcome"] = raw["outcome"].strip()

        steps = _compact_steps(raw.get("steps"))
        if steps:
            summary["steps"] = steps
        screen = _compact_screen(raw.get("screen"))
        if screen:
            summary["screen"] = screen
        notes = _compact_notes(raw.get("notes"))
        if notes:
            summary["notes"] = notes
        for list_key in ("done", "meanwhile"):
            vals = raw.get(list_key)
            if isinstance(vals, list) and vals:
                summary[list_key] = [_clamp_redacted(v, 200, tok) for v in vals[:10]]
        for passthrough in ("ready", "remote", "host", "apps", "events", "keeps", "handoff"):
            if passthrough in raw and raw[passthrough] is not None:
                summary[passthrough] = _bounded_passthrough(raw[passthrough], token=tok)
        if not steps and not screen and not notes and isinstance(raw.get("text"), str) and raw["text"].strip():
            summary["summary"] = _clamp_redacted(raw["text"], 1600, tok)

        attach_url: Optional[str] = None
        if shot is not None:
            data_url, digest = shot
            with self._shot_lock:
                previous = self._last_shot_hash.get(session)
                if force_image or recoverable or digest != previous:
                    attach_url = data_url
                    self._last_shot_hash[session] = digest
                    self._last_shot_hash.move_to_end(session)
                    while len(self._last_shot_hash) > MAX_SHOT_SESSIONS:
                        self._last_shot_hash.popitem(last=False)
                    summary["screenshot_attached"] = True
                else:
                    self._last_shot_hash.move_to_end(session)
                    summary["screenshot_deduplicated"] = True

        compact_json = json.dumps(summary, ensure_ascii=False, separators=(",", ":"))
        if attach_url is None:
            return compact_json
        return {
            "_multimodal": True,
            "text_summary": compact_json,
            "meta": {
                "code": code,
                "ok": ok,
                "recoverable": recoverable,
                "session": summary["session"],
                "native_vision": True,
            },
            "content": [
                {"type": "text", "text": compact_json},
                {"type": "image_url", "image_url": {"url": attach_url}},
            ],
        }


def _schema(name: str, description: str, properties: dict, required: Optional[List[str]] = None) -> dict:
    params: dict = {"type": "object", "properties": properties, "additionalProperties": False}
    if required:
        params["required"] = required
    return {"name": name, "description": description, "parameters": params}


VSCREEN_SCHEMAS = {
    "phone_screen_launch": _schema(
        "phone_screen_launch",
        "Launch an app on the user's paired Android phone via built-in Shizuku screen control "
        "(virtual background display or main screen) or Agent-VScreen, returning the current UI "
        "elements and screenshot directly without requiring scrcpy/ADB.",
        {
            "app": {"type": "string", "minLength": 1, "maxLength": 160, "description": "App name or Android package name."},
            "title": {"type": "string", "maxLength": 40, "description": "Optional short status title for the floating window."},
            "session": {"type": "string", "maxLength": 64},
            "asked": {"type": "boolean", "description": "Set true only after asking the user following APP_WITH_USER."},
            "request_id": {"type": "string", "maxLength": 64},
            "lang": {"type": "string", "enum": ["zh", "en"]},
        },
        ["app"],
    ),
    "phone_screen_act": _schema(
        "phone_screen_act",
        "Operate the user's paired Android phone directly via built-in Shizuku screen control "
        "(virtual background display or main screen) or Agent-VScreen. For action='act', pass "
        "newline- or ';'-separated steps using: tap x y, tap \"label\", tap #id, "
        "swipe x1 y1 x2 y2, scroll down|up|left|right, type \"text\", key back|home|enter, wait 500. "
        "Recoverable UI outcomes (NOT_FOUND, AMBIGUOUS, STALE_ELEMENT, STEP_MISSED, NO_CHANGE, "
        "BUSY, APP_WITH_USER, PHONE_SCREEN_NOT_ARMED, etc.) return ok=false, recoverable=true with "
        "the latest screenshot or next-step guidance so you can adapt.",
        {
            "action": {
                "type": "string",
                "enum": ["act", "handoff_out", "handoff_in", "done", "release", "stop", "ask", "keep_off", "sound"],
                "description": "Defaults to 'act'. Use handoff_out/handoff_in/done/release/stop/ask for lifecycle.",
            },
            "steps": {
                "type": "string",
                "maxLength": 2000,
                "description": (
                    "UI action steps for action='act'. Supported verbs: "
                    'tap x y, tap "label", tap #id, swipe x1 y1 x2 y2, '
                    'scroll down|up|left|right, type "text", key back|home|enter, wait 500.'
                ),
            },
            "stop_condition": {"type": "string", "maxLength": 300, "description": "Optional --stop condition."},
            "keep": {"type": "string", "enum": ["none", "notify", "wake"], "description": "Background watch mode."},
            "keep_for": {"type": "string", "maxLength": 32, "description": "Duration for --keep, e.g. '2h'."},
            "fast": {"type": "boolean", "description": "Skip intermediate stability waits (--fast)."},
            "bare": {"type": "boolean", "description": "Skip saved note before/after steps (--bare)."},
            "prompt": {"type": "string", "maxLength": 500, "description": "Question for action=ask."},
            "target": {"type": "string", "maxLength": 160, "description": "Optional target app/watch/sound argument."},
            "session": {"type": "string", "maxLength": 64},
            "request_id": {"type": "string", "maxLength": 64},
            "lang": {"type": "string", "enum": ["zh", "en"]},
        },
    ),
    "phone_screen_observe": _schema(
        "phone_screen_observe",
        "Inspect the user's paired Android phone via built-in Shizuku screen control (virtual "
        "background display or main screen) or Agent-VScreen: capture a fresh screenshot and UI "
        "hierarchy (look), zoom a region, check status/installed apps/active keeps, or read pending "
        "--keep wake events.",
        {
            "action": {
                "type": "string",
                "enum": ["look", "status", "apps", "events", "keep"],
                "description": "Defaults to 'look'.",
            },
            "region": {"type": "string", "maxLength": 64, "description": "Optional 'x1,y1,x2,y2' crop for look."},
            "last": {"type": "string", "maxLength": 32, "description": "Optional '--last 30s' window for look."},
            "detail": {"type": "string", "enum": ["low", "normal", "high"]},
            "session": {"type": "string", "maxLength": 64},
            "wait_seconds": {"type": "integer", "minimum": 0, "maximum": 60},
            "again": {"type": "boolean"},
            "consume_relay": {"type": "boolean", "description": "Consume relayed wake events when action=events."},
            "lang": {"type": "string", "enum": ["zh", "en"]},
        },
    ),
}


def register_vscreen_tools(ctx, runner: VScreenRunner) -> None:
    """Register the 3 slim Shizuku screen control tools (discoverable on explicit trusted surfaces only)."""

    def _is_trusted() -> bool:
        return trusted_tool_surface() and not on_messaging_platform()

    def _guard_surface(session: str) -> Optional[str]:
        if not _is_trusted():
            return _transport_error(
                "SURFACE_REFUSED",
                "Virtual display tools are unavailable on untrusted surfaces.",
                session=session,
            )
        return None

    def _can_run() -> bool:
        return _is_trusted()

    def _can_observe() -> bool:
        return _is_trusted()

    run_check = wrap_no_cache_check(_can_run)
    observe_check = wrap_no_cache_check(_can_observe)

    def handle_launch(args: dict, session_id: str = "", **_kwargs):
        sess = _clean_session(args.get("session"), runner.config.default_session)
        if blocked := _guard_surface(sess):
            return blocked
        app = str(args.get("app") or "").strip()
        if not app:
            return _transport_error("INVALID_ARGS", "app is required.", session=sess)
        if app.startswith("-"):
            return _transport_error("INVALID_ARGS", "app must not start with '-'.", session=sess)
        if not runner.is_armed:
            return _not_armed_response(sess)
        argv = ["launch", app]
        if args.get("asked") is True:
            argv.append("--asked")
        title = str(args.get("title") or "").strip()
        if title:
            argv.extend(["--title", title[:40]])
        return runner.run_command(
            argv,
            session=sess,
            request_id=args.get("request_id"),
            lang=str(args.get("lang") or ""),
            force_image=True,
            session_id=session_id,
        )

    def handle_act(args: dict, session_id: str = "", **_kwargs):
        sess = _clean_session(args.get("session"), runner.config.default_session)
        if blocked := _guard_surface(sess):
            return blocked
        argv, err = build_act_argv(args if isinstance(args, dict) else {})
        if err or argv is None:
            return _transport_error("INVALID_ARGS", err or "invalid arguments", session=sess)
        if not runner.is_armed:
            if argv[0] in BENIGN_DISARMED_ACTIONS:
                return _already_disarmed_response(sess)
            return _not_armed_response(sess)
        return runner.run_command(
            argv,
            session=sess,
            request_id=args.get("request_id"),
            lang=str(args.get("lang") or ""),
            force_image=False,
            session_id=session_id,
        )

    def handle_observe(args: dict, session_id: str = "", **_kwargs):
        sess = _clean_session(args.get("session"), runner.config.default_session)
        if blocked := _guard_surface(sess):
            return blocked
        action = str(args.get("action") or "look").strip()
        if action == "events":
            want_consume = bool(args.get("consume_relay", False))
            relayed = (
                runner.wake_store.list_events(session=sess, consume=False)
                if runner.wake_store is not None
                else []
            )
            if not runner.is_armed:
                out = json.dumps(
                    {"ok": True, "recoverable": False, "code": "OK", "session": sess, "relayed_events": relayed, "events": []},
                    ensure_ascii=False,
                    separators=(",", ":"),
                )
                if want_consume and relayed and runner.wake_store is not None:
                    runner.wake_store.consume_events(relayed)
                return out
            argv = ["events"]
            wait_s = args.get("wait_seconds")
            if isinstance(wait_s, int) and not isinstance(wait_s, bool) and wait_s > 0:
                argv.extend(["--wait", f"{min(wait_s, 60)}s"])
            if args.get("again") is True:
                argv.append("--again")
            res = runner.run_command(argv, session=sess, lang=str(args.get("lang") or ""), session_id=session_id)
            assembled, attached = _attach_relayed_events(res, relayed)
            if attached and want_consume and relayed and runner.wake_store is not None:
                runner.wake_store.consume_events(relayed)
            return assembled

        if action == "look":
            region = str(args.get("region") or "").strip()
            if region.startswith("-"):
                return _transport_error("INVALID_ARGS", "region must not start with '-'.", session=sess)
            if not runner.is_armed:
                return _not_armed_response(sess)
            argv = ["look"]
            if region:
                argv.append(region)
            last = str(args.get("last") or "").strip()
            if last:
                argv.extend(["--last", last])
            detail = str(args.get("detail") or "").strip()
            if detail in ("low", "normal", "high"):
                argv.extend(["--detail", detail])
            return runner.run_command(argv, session=sess, lang=str(args.get("lang") or ""), force_image=True, session_id=session_id)

        if action in ("status", "apps", "keep"):
            if not runner.is_armed:
                return _not_armed_response(sess)
            return runner.run_command([action], session=sess, lang=str(args.get("lang") or ""), session_id=session_id)

        return _transport_error("INVALID_ARGS", f"unsupported observe action: {action}", session=sess)

    ctx.register_tool(name="phone_screen_launch", toolset=TOOLSET, schema=VSCREEN_SCHEMAS["phone_screen_launch"], handler=handle_launch, check_fn=run_check, emoji="📲")
    ctx.register_tool(name="phone_screen_act", toolset=TOOLSET, schema=VSCREEN_SCHEMAS["phone_screen_act"], handler=handle_act, check_fn=run_check, emoji="🤖")
    ctx.register_tool(name="phone_screen_observe", toolset=TOOLSET, schema=VSCREEN_SCHEMAS["phone_screen_observe"], handler=handle_observe, check_fn=observe_check, emoji="👁️")
