"""Phone tool routing, key-authenticated request/answer bridge, and Hermes tool registration.

Requests are persisted under ``<store>/phone/`` so separate Hermes processes (dashboard, gateway,
cron workers) coordinate cleanly. All core Hermes access uses published plugin APIs only.

Upstream attribution: Giton22/hermes-herald-push (MIT License).
"""

from __future__ import annotations

import hashlib
import hmac
import json
import logging
import os
import re
import threading
import time
import uuid
from pathlib import Path
from typing import Callable, Dict, List, Optional, Tuple

from .hermes_compat import (
    hermes_root,
    on_messaging_platform,
    redact_text,
    trusted_or_cron_surface,
    trusted_tool_surface,
    turn_connection,
    wrap_no_cache_check,
)
from .phone_schemas import (
    BRIDGE_TOOL_TIMEOUTS,
    CALL_TOOL,
    READ_TIMEOUT,
    SCREEN_HINT,
    SCREEN_HINT_ID,
    SHOW_UI_TOOL,
    TOOLS,
    TOOLSET,
    VSCREEN_BRIDGE_TOOL,
    call_args,
    call_result,
    known_phone_capabilities,
)
from .store import DEVICE_ID_RE, Store, write_private

log = logging.getLogger(__name__)

STALE_SECONDS = 14 * 24 * 3600
POLL_SECONDS = 0.25
LEFTOVER_SECONDS = 3600
MAX_RESULT = 60000
MAX_BRIDGE_RESULT = 2_150_000  # allows bridge-relayed screenshots for VScreen fallback
MAX_DEVICES = 32
MAX_NAME = 64
REQUEST_ID_RE = re.compile(r"^[0-9a-f]{32}$")
KEY_RE = re.compile(r"^[0-9a-f]{32,128}$")
HERE_SECONDS = 3 * 24 * 3600
MAX_HERE = 500
JUST_SENT_SECONDS = 120
SID_RE = re.compile(r"^[A-Za-z0-9_.:-]{1,128}$")


def _unlink(path: Path) -> None:
    try:
        path.unlink()
    except OSError:
        # Already cleaned up by a concurrent timeout/sweep.
        pass


def _error(text: str) -> str:
    return json.dumps({"error": text}, ensure_ascii=False)


_CONFIG_TOUCH_LOCK = threading.Lock()


def _active_config_path() -> Path:
    """Resolve the active profile's ``config.yaml`` via published Hermes APIs."""
    try:
        from hermes_cli.config import get_config_path
        return Path(get_config_path())
    except ImportError:
        pass
    try:
        from hermes_constants import get_config_path
        return Path(get_config_path())
    except ImportError:
        return hermes_root() / "config.yaml"


def _invalidate_tool_check_cache() -> None:
    """Best-effort in-process ``check_fn`` cache invalidation via published ``tools.registry``."""
    try:
        from tools.registry import invalidate_check_fn_cache
        invalidate_check_fn_cache()
    except ImportError:
        pass
    except Exception as exc:
        log.debug("phone-twin: invalidate_check_fn_cache failed: %s", type(exc).__name__)


def _touch_hermes_config() -> None:
    """Best-effort monotonic mtime bump on active profile's ``config.yaml`` + registry cache bust."""
    _invalidate_tool_check_cache()
    try:
        cfg_path = _active_config_path()
        if cfg_path.is_symlink():
            return
        with _CONFIG_TOUCH_LOCK:
            if cfg_path.is_symlink() or not cfg_path.is_file():
                return
            st = cfg_path.stat()
            new_ns = max(time.time_ns(), st.st_mtime_ns + 1_000_000_000)
            os.utime(cfg_path, ns=(st.st_atime_ns, new_ns))
    except OSError as exc:
        log.debug("phone-twin: could not touch config.yaml: %s", type(exc).__name__)


CAPABILITIES_HINT_ID = "phone_twin_capabilities"
_URL_RE = re.compile(r"https?://\S+", re.IGNORECASE)
_REDACTED_TAG_RE = re.compile(r"\[REDACTED(?:_[A-Z_]+)?\]")
_SAFE_LABEL_DISALLOWED_RE = re.compile(r"[^A-Za-z0-9\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff\s\-_().]")
_SAFE_LABEL_HAS_ALNUM_RE = re.compile(r"[A-Za-z0-9\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]")
MAX_SAFE_PHONE_LABEL = 40


def _safe_phone_label(raw: str) -> str:
    """Strict allowlist sanitizer for phone names interpolated into system prompts."""
    cleaned = _URL_RE.sub(" ", str(raw or ""))
    cleaned = redact_text(cleaned)
    cleaned = _REDACTED_TAG_RE.sub(" ", cleaned)
    cleaned = _SAFE_LABEL_DISALLOWED_RE.sub("", cleaned)
    cleaned = re.sub(r"\s+", " ", cleaned).strip()
    if len(cleaned) > MAX_SAFE_PHONE_LABEL:
        cleaned = cleaned[:MAX_SAFE_PHONE_LABEL].strip()
    if not cleaned or not _SAFE_LABEL_HAS_ALNUM_RE.search(cleaned):
        return "Phone"
    return cleaned


class Phones:
    """Tracks which paired phones offer which tools and queues pending request/answer files."""

    def __init__(
        self,
        store: Store,
        wake: Optional[Callable[[str, dict], None]] = None,
        clock: Callable[[], float] = time.time,
        interrupted_fn: Optional[Callable[[], bool]] = None,
    ):
        self.store = store
        self.root = store.root / "phone"
        self.wake = wake
        self.clock = clock
        self._interrupted_fn = interrupted_fn

    def _phones(self) -> Dict[str, dict]:
        try:
            raw = json.loads((self.root / "phones.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return {}
        return {k: v for k, v in raw.items() if isinstance(v, dict)} if isinstance(raw, dict) else {}

    @staticmethod
    def _hash(key: str) -> str:
        return hashlib.sha256(key.encode("ascii")).hexdigest()

    def verify(self, device_id: str, key: str) -> bool:
        """Verify that ``key`` matches the SHA-256 secret bound to ``device_id``."""
        if not DEVICE_ID_RE.match(device_id or "") or not KEY_RE.match(key or ""):
            return False
        known = self._phones().get(device_id, {}).get("key")
        return isinstance(known, str) and hmac.compare_digest(known, self._hash(key))

    def push_id_for(self, device_id: str) -> Optional[str]:
        """Return the registered push registration id for ``device_id``, if any."""
        push_id = self._phones().get(device_id, {}).get("push")
        return push_id if isinstance(push_id, str) and push_id else None

    @staticmethod
    def _offered_tools_from(phones: Dict[str, dict], now: float) -> frozenset[str]:
        return frozenset(
            t
            for v in phones.values()
            if now - int(v.get("seen", 0)) < STALE_SECONDS
            for t in (v.get("tools") or [])
            if isinstance(t, str)
        )

    def report(
        self,
        device_id: str,
        key: str,
        name: str,
        tools: List[str],
        push_id: Optional[str] = None,
    ) -> List[str]:
        """Record which known capabilities ``device_id`` has enabled; binds ``device_id`` to ``key``."""
        if not DEVICE_ID_RE.match(device_id or ""):
            raise ValueError("bad device_id")
        if not KEY_RE.match(key or ""):
            raise ValueError("bad key")
        if push_id is not None and not DEVICE_ID_RE.match(push_id):
            raise ValueError("bad push_id")
        known_caps = known_phone_capabilities()
        kept = sorted({t for t in tools if isinstance(t, str) and t in known_caps})
        clean = "".join(ch for ch in str(name or "") if ch.isprintable())[:MAX_NAME].strip() or "Phone"
        now = self.clock()
        tools_changed = False
        with self.store._lock():
            phones = self._phones()
            before_tools = self._offered_tools_from(phones, now)
            if device_id not in phones and len(phones) >= MAX_DEVICES:
                raise ValueError("too many phones registered")
            known_key = phones.get(device_id, {}).get("key")
            if isinstance(known_key, str) and not hmac.compare_digest(known_key, self._hash(key)):
                raise ValueError("this phone id is held by another key")
            entry: dict = {
                "name": clean,
                "tools": kept,
                "seen": int(now),
                "key": self._hash(key),
                "push": push_id,
            }
            rank = phones.get(device_id, {}).get("rank")
            if isinstance(rank, int) and not isinstance(rank, bool):
                entry["rank"] = rank
            phones[device_id] = entry
            write_private(self.root / "phones.json", phones)
            after_tools = self._offered_tools_from(phones, now)
            tools_changed = after_tools != before_tools
        if tools_changed:
            _touch_hermes_config()
        for request in self.pending(device_id):
            if request["tool"] not in kept:
                self.answer(device_id, request["id"], None, "The user turned this tool off on the phone.")
        return kept

    # ── phone routing & ordering ────────────────────────────────────────────

    def _here(self) -> dict:
        raw = self._read(self.root / "here.json") or {}
        sids = raw.get("sids") if isinstance(raw.get("sids"), dict) else {}
        used = raw.get("used") if isinstance(raw.get("used"), dict) else {}
        return {"sids": sids, "used": used}

    def here(self, device_id: str, sid: str) -> bool:
        """Associate chat connection ``sid`` with ``device_id``."""
        if not SID_RE.match(sid or ""):
            return False
        now = int(self.clock())
        with self.store._lock():
            here = self._here()
            sids = {
                k: v
                for k, v in here["sids"].items()
                if isinstance(v, dict) and now - int(v.get("at", 0)) < HERE_SECONDS
            }
            sids[sid] = {"device": device_id, "at": now}
            if len(sids) > MAX_HERE:
                sids = dict(sorted(sids.items(), key=lambda kv: int(kv[1].get("at", 0)))[-MAX_HERE:])
            used = {k: v for k, v in here["used"].items() if k in self._phones()}
            used[device_id] = now
            write_private(self.root / "here.json", {"sids": sids, "used": used})
        return True

    def _ordered(self, phones: Dict[str, dict], used: dict) -> List[str]:
        return sorted(
            phones,
            key=lambda k: (
                phones[k].get("rank")
                if isinstance(phones[k].get("rank"), int) and not isinstance(phones[k].get("rank"), bool)
                else MAX_HERE,
                -int(used.get(k, 0)),
                -int(phones[k].get("seen", 0)),
                k,
            ),
        )

    def listing(self, me: str) -> List[dict]:
        """List known phones without exposing secret hashes or push registration ids."""
        phones = self._phones()
        used = self._here()["used"]
        return [
            {
                "id": k,
                "name": phones[k].get("name") or "Phone",
                "tools": phones[k].get("tools") or [],
                "seen": int(phones[k].get("seen", 0)),
                "used": int(used.get(k, 0)),
                "me": k == me,
            }
            for k in self._ordered(phones, used)
        ]

    def order(self, ids: List[str]) -> bool:
        if not all(isinstance(i, str) for i in ids):
            return False
        with self.store._lock():
            phones = self._phones()
            for v in phones.values():
                v.pop("rank", None)
            for rank, device_id in enumerate(i for i in dict.fromkeys(ids) if i in phones):
                phones[device_id]["rank"] = rank
            write_private(self.root / "phones.json", phones)
        return True

    def remove(self, device_id: str) -> bool:
        now = self.clock()
        tools_changed = False
        with self.store._lock():
            phones = self._phones()
            if device_id not in phones:
                return False
            before_tools = self._offered_tools_from(phones, now)
            del phones[device_id]
            write_private(self.root / "phones.json", phones)
            after_tools = self._offered_tools_from(phones, now)
            tools_changed = after_tools != before_tools
            here = self._here()
            sids = {k: v for k, v in here["sids"].items() if isinstance(v, dict) and v.get("device") != device_id}
            used = {k: v for k, v in here["used"].items() if k != device_id}
            write_private(self.root / "here.json", {"sids": sids, "used": used})
        if tools_changed:
            _touch_hermes_config()
        for request in self.pending(device_id):
            self.answer(device_id, request["id"], None, "The user removed that phone.")
        return True

    def active_summary(self) -> Tuple[List[str], List[str]]:
        """Return ``(phone_names, offered_tools)`` for active phones without leaking device IDs or keys."""
        now = self.clock()
        phones = {k: v for k, v in self._phones().items() if now - int(v.get("seen", 0)) < STALE_SECONDS}
        used = self._here()["used"]
        names: List[str] = []
        offered_set: set[str] = set()
        for dev_id in self._ordered(phones, used):
            label = _safe_phone_label(str(phones[dev_id].get("name") or "Phone"))
            if label not in names:
                names.append(label)
            for tool in phones[dev_id].get("tools") or []:
                if isinstance(tool, str):
                    offered_set.add(tool)
        return names[:3], sorted(offered_set)

    def route(self, tool: str, sid: str = "") -> Tuple[Optional[str], Optional[str]]:
        """Return ``(device_id, refusal)`` for calling ``tool`` from chat connection ``sid``."""
        now = self.clock()
        phones = {k: v for k, v in self._phones().items() if now - int(v.get("seen", 0)) < STALE_SECONDS}

        def offers(device_id: Optional[str]) -> bool:
            return device_id in phones and tool in (phones[device_id].get("tools") or [])

        here = self._here()
        sender = (here["sids"].get(sid) or {}).get("device") if sid else None
        if sender in phones:
            if offers(sender):
                return sender, None
            return None, f"The phone this message came from ({phones[sender].get('name') or 'Phone'}) has this tool off."
        offering = [(int(here["used"].get(k, 0)), int(v.get("seen", 0)), k) for k, v in phones.items() if offers(k)]
        latest = max(offering) if offering else None
        if latest is not None and now - latest[0] < JUST_SENT_SECONDS:
            return latest[2], None
        first = next((k for k in self._ordered(phones, here["used"]) if offers(k)), None)
        return (first, None) if first else (None, "No phone offers this tool any more.")

    def phone_for(self, tool: str, sid: str = "") -> Optional[str]:
        return self.route(tool, sid)[0]

    def offered(self, tool: str) -> bool:
        now = self.clock()
        return any(
            tool in (v.get("tools") or []) and now - int(v.get("seen", 0)) < STALE_SECONDS
            for v in self._phones().values()
        )

    # ── request / answer queue ──────────────────────────────────────────────

    def _path(self, request_id: str, kind: str) -> Path:
        return self.root / f"{request_id}.{kind}.json"

    def _timeout_for(self, tool: str, args: dict) -> float:
        if tool in TOOLS:
            timeout = float(TOOLS[tool][1])
            if tool == SHOW_UI_TOOL and isinstance(args, dict) and args.get("wait") is False:
                return float(READ_TIMEOUT)
            return timeout
        return float(BRIDGE_TOOL_TIMEOUTS.get(tool, READ_TIMEOUT))

    def call_raw(
        self,
        tool: str,
        args: dict,
        session_id: str = "",
        sid: str = "",
        timeout_override: Optional[float] = None,
    ) -> Tuple[bool, object, Optional[str]]:
        """Dispatch ``tool`` to a phone and return ``(ok, result, error)``."""
        device_id, refusal = self.route(tool, sid)
        if device_id is None:
            return False, None, refusal or "No phone offers this tool any more."
        timeout = float(timeout_override) if timeout_override is not None else self._timeout_for(tool, args)
        request_id = uuid.uuid4().hex
        now = self.clock()
        request = {
            "id": request_id,
            "device_id": device_id,
            "tool": tool,
            "args": args if isinstance(args, dict) else {},
            "session": str(session_id or ""),
            "created": int(now),
            "expires": int(now + timeout),
        }
        write_private(self._path(request_id, "req"), request)
        phone = self._phones().get(device_id)
        if phone is None and self._read(self._path(request_id, "res")) is None:
            _unlink(self._path(request_id, "req"))
            return False, None, "The user removed that phone."
        push_id = (phone or {}).get("push")
        if self.wake is not None and isinstance(push_id, str):
            threading.Thread(target=self._wake, args=(push_id, request), daemon=True).start()
        try:
            deadline = now + timeout
            while self.clock() < deadline:
                answer = self._read(self._path(request_id, "res"))
                if answer is not None:
                    if answer.get("ok"):
                        return True, answer.get("result"), None
                    return False, None, str(answer.get("error") or "The phone couldn't do it.")
                if self.interrupted():
                    return False, None, "Stopped before the phone answered."
                time.sleep(POLL_SECONDS)
            return (
                False,
                None,
                "The phone didn't answer in time. The phone shell may be closed, offline or not connected to "
                "this gateway, or the user didn't respond.",
            )
        finally:
            for kind in ("req", "res"):
                _unlink(self._path(request_id, kind))

    def call(self, tool: str, args: dict, session_id: str = "", sid: str = "") -> str:
        """Execute ``tool`` on a phone and return a JSON string for Hermes."""
        ok, result, error = self.call_raw(tool, args, session_id=session_id, sid=sid)
        if ok:
            return json.dumps(result, ensure_ascii=False)
        return _error(error or "The phone couldn't do it.")

    def _wake(self, push_id: str, request: dict) -> None:
        try:
            if self.wake is not None:
                self.wake(push_id, request)
        except Exception:
            log.warning("phone-twin: couldn't wake the phone for a tool", exc_info=True)

    @staticmethod
    def _read(path: Path) -> Optional[dict]:
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return None
        return data if isinstance(data, dict) else None

    def _sweep(self) -> None:
        cutoff = time.time() - LEFTOVER_SECONDS
        for pattern in ("*.req.json", "*.res.json", ".tmp-*"):
            for path in self.root.glob(pattern):
                try:
                    if path.stat().st_mtime < cutoff:
                        path.unlink()
                except OSError:
                    continue

    def pending(self, device_id: str) -> List[dict]:
        if not self.root.is_dir():
            return []
        self._sweep()
        now = self.clock()
        out = []
        for path in sorted(self.root.glob("*.req.json")):
            request = self._read(path)
            if request is None:
                continue
            if request.get("device_id") != device_id or now > int(request.get("expires", 0)):
                continue
            if self._path(str(request.get("id")), "res").exists():
                continue
            out.append({k: request.get(k) for k in ("id", "tool", "args", "session", "expires")})
        return sorted(out, key=lambda r: r["expires"])

    def answer(self, device_id: str, request_id: str, result: object, error: Optional[str]) -> bool:
        if not REQUEST_ID_RE.match(request_id or ""):
            return False
        request = self._read(self._path(request_id, "req"))
        if request is None or request.get("device_id") != device_id:
            return False
        if self.clock() > int(request.get("expires", 0)):
            return False
        body = {"ok": error is None, "result": result} if error is None else {"ok": False, "error": str(error)[:500]}
        limit = MAX_BRIDGE_RESULT if request.get("tool") in BRIDGE_TOOL_TIMEOUTS else MAX_RESULT
        if len(json.dumps(body, ensure_ascii=False, separators=(",", ":"))) > limit:
            body = {"ok": False, "error": "The phone's answer was too long."}
        path = self._path(request_id, "res")
        write_private(path, body)
        if not self._path(request_id, "req").exists():
            _unlink(path)
            return False
        return True

    def interrupted(self) -> bool:
        if self._interrupted_fn is None:
            return False
        try:
            return bool(self._interrupted_fn())
        except Exception as exc:
            log.debug("phone-twin: interrupt check failed: %s", type(exc).__name__)
            return False


def screen_hint(phones: Phones, info=None) -> str:
    if not phones.offered(SHOW_UI_TOOL):
        return ""
    if not trusted_tool_surface((info or {}).get("platform", "")) or on_messaging_platform():
        return ""
    return SCREEN_HINT


def register_screen_hint(ctx, phones: Phones) -> None:
    register = getattr(ctx, "register_system_prompt_section", None)
    if register is None:
        return
    try:
        register(SCREEN_HINT_ID, lambda info: screen_hint(phones, info))
    except (TypeError, ValueError) as exc:
        log.warning("phone-twin: no screen hint in chat instructions: %s", exc)


def capabilities_hint(
    phones: Phones,
    info=None,
    *,
    vscreen_ready: Optional[Callable[[], bool]] = None,
    agenthub_ready: Optional[Callable[[], bool]] = None,
) -> str:
    """Compact (<120 words) live capabilities summary for explicit trusted surfaces only."""
    if not trusted_tool_surface((info or {}).get("platform", "")) or on_messaging_platform():
        return ""
    names, offered_tools = phones.active_summary()
    parts: List[str] = []
    if names:
        label = "Paired phone" if len(names) == 1 else "Paired phones"
        parts.append(f"{label}: {', '.join(names)}.")
    else:
        parts.append("No paired Android phone is currently active.")

    screen_armed = bool(vscreen_ready()) if vscreen_ready is not None else (VSCREEN_BRIDGE_TOOL in offered_tools)
    if screen_armed:
        parts.append(
            "Shizuku screen control (phone_screen_launch, phone_screen_act, phone_screen_observe) is armed and ready."
        )
    else:
        parts.append(
            "Phone screen control (phone_screen_launch, phone_screen_act, phone_screen_observe) needs arming: "
            "open Phone Control in Hermes Twin, grant Shizuku, and tap Arm."
        )
    parts.append(
        "System prompts snapshot session start; if the user says they armed screen control mid-session, "
        "call phone_screen_* directly to check live status instead of refusing."
    )

    base_tools = [t for t in offered_tools if t in TOOLS]
    if not base_tools:
        parts.append("No base phone_* tools enabled (enable in Settings -> Phone tools).")
    elif len(base_tools) == len(TOOLS):
        parts.append(f"Enabled phone tools: {', '.join(base_tools)}.")
    else:
        parts.append(f"Enabled phone tools: {', '.join(base_tools)} (more in Settings -> Phone tools).")

    if agenthub_ready is not None and bool(agenthub_ready()):
        parts.append("Schedule triage and AgentHub remote session tools are available.")
    else:
        parts.append("Schedule triage tools are available.")
    return " ".join(parts)


def register_capabilities_hint(
    ctx,
    phones: Phones,
    *,
    vscreen_ready: Optional[Callable[[], bool]] = None,
    agenthub_ready: Optional[Callable[[], bool]] = None,
) -> None:
    register = getattr(ctx, "register_system_prompt_section", None)
    if register is None:
        return
    try:
        register(
            CAPABILITIES_HINT_ID,
            lambda info=None: capabilities_hint(
                phones, info, vscreen_ready=vscreen_ready, agenthub_ready=agenthub_ready
            ),
        )
    except (TypeError, ValueError) as exc:
        log.warning("phone-twin: no capabilities hint in chat instructions: %s", exc)


def register_phone_tools(
    ctx,
    phones: Phones,
    *,
    vscreen_ready: Optional[Callable[[], bool]] = None,
    agenthub_ready: Optional[Callable[[], bool]] = None,
) -> None:
    """Register all 14 Kyllene phone tools using uncached dynamic availability checks."""
    for name, (schema, _timeout, emoji) in TOOLS.items():
        def handler(args, session_id: str = "", _name=name, **_kwargs):
            if not trusted_or_cron_surface() or on_messaging_platform():
                return _error(
                    "Phone tools only work in chats from the paired phone shell, Desktop, CLI, cron, "
                    "or the dashboard, not on an untrusted or messaging platform."
                )
            if _name == CALL_TOOL:
                trimmed = call_args(args)
                if trimmed is None:
                    return _error("reason is required.")
                return call_result(phones.call(_name, trimmed, session_id, turn_connection()))
            return phones.call(_name, args, session_id, turn_connection())

        def check(_name=name) -> bool:
            return trusted_or_cron_surface() and not on_messaging_platform() and phones.offered(_name)

        ctx.register_tool(
            name=name,
            toolset=TOOLSET,
            schema=schema,
            handler=handler,
            check_fn=wrap_no_cache_check(check),
            emoji=emoji,
        )

    register_screen_hint(ctx, phones)
    register_capabilities_hint(ctx, phones, vscreen_ready=vscreen_ready, agenthub_ready=agenthub_ready)
