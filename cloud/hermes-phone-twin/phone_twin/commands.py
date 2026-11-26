"""``/herald-push`` (and ``/phone-twin`` alias): authenticated dashboard-only management commands.

Refuses untrusted messaging surfaces (Telegram, Discord, webhooks, API server, etc.) so third parties
cannot register devices, answer phone tools, forge VScreen wake events, or inject notification items.

Upstream attribution: Giton22/hermes-herald-push (MIT License).
"""

from __future__ import annotations

import json
import logging
from pathlib import Path
from typing import Callable, Optional, Tuple

from . import cron, push
from .hermes_compat import is_trusted_surface_name, trusted_surface
from .phone_bridge import Phones
from .phone_schemas import TOOLS
from .schedule_tools import ScheduleService, handle_schedule_command
from .store import DEVICE_ID_RE, Device, InvalidRegistration, Store
from .vscreen_wake import VScreenWakeStore, handle_vscreen_event
from .watcher import profile_homes

log = logging.getLogger(__name__)

MAX_ARG = 8192
MAX_LARGE_ARG = 64000
MAX_VSCREEN_ANSWER_ARG = 2_200_000
USAGE = (
    "usage: /herald-push info | status | register <json> | unregister <device_id> | test <device_id> | "
    "phone tools|pending|answer|here|list|order|remove <json> | "
    "cron follow|following|inbox|read <json> | "
    "vscreen-event <json> | schedule intake|snapshot|proposals|decide <json>"
)


def _split_cmd(raw: str) -> Tuple[str, str]:
    stripped = (raw or "").strip()
    if not stripped:
        return "", ""
    parts = stripped.split(None, 1)
    return (parts[0], parts[1].strip()) if len(parts) == 2 else (parts[0], "")


def phone_command(phones: Phones, raw: str, reply: Callable[..., str]) -> str:
    op, rest = _split_cmd(raw)
    try:
        data = json.loads(rest)
    except ValueError:
        return reply(ok=False, error="not JSON")
    if not isinstance(data, dict):
        return reply(ok=False, error="not an object")
    device_id, key = data.get("device_id"), data.get("key")
    if not isinstance(device_id, str) or not isinstance(key, str):
        return reply(ok=False, error="bad device_id or key")
    if op == "tools":
        tools = data.get("tools")
        if not isinstance(tools, list):
            return reply(ok=False, error="tools must be a list")
        push_id = data.get("push_id")
        if push_id is not None and not isinstance(push_id, str):
            return reply(ok=False, error="bad push_id")
        try:
            kept = phones.report(device_id, key, str(data.get("name") or ""), tools, push_id)
        except ValueError as exc:
            return reply(ok=False, error=str(exc))
        return reply(ok=True, tools=kept)
    if not phones.verify(device_id, key):
        return reply(ok=False, error="unknown phone")
    if op == "here":
        sid = data.get("sid")
        if not isinstance(sid, str):
            return reply(ok=False, error="bad sid")
        return reply(ok=phones.here(device_id, sid))
    if op == "list":
        return reply(ok=True, phones=phones.listing(device_id))
    if op == "order":
        ids = data.get("ids")
        if not isinstance(ids, list) or not phones.order(ids):
            return reply(ok=False, error="ids must be a list of phone ids")
        return reply(ok=True, phones=phones.listing(device_id))
    if op == "remove":
        target = data.get("id")
        if not isinstance(target, str) or target == device_id:
            return reply(ok=False, error="Remove another phone; turn phone tools off to take this one away.")
        return reply(ok=phones.remove(target), phones=phones.listing(device_id))
    if op == "pending":
        return reply(ok=True, requests=phones.pending(device_id), now=int(phones.clock()))
    if op == "answer":
        error = data.get("error")
        if error is not None and not isinstance(error, str):
            return reply(ok=False, error="bad error")
        return reply(ok=phones.answer(device_id, str(data.get("id") or ""), data.get("result"), error))
    return reply(ok=False, error=USAGE)


def cron_command(
    store: Store,
    raw: str,
    reply: Callable[..., str],
    root: Optional[Path] = None,
    phones: Optional[Phones] = None,
) -> str:
    op, rest = _split_cmd(raw)
    try:
        data = json.loads(rest)
    except ValueError:
        return reply(ok=False, error="not JSON")
    if not isinstance(data, dict) or not isinstance(data.get("device_id"), str):
        return reply(ok=False, error="bad device_id")
    device_id = data["device_id"]
    if not DEVICE_ID_RE.match(device_id):
        return reply(ok=False, error="bad device_id")
    if "key" in data:
        key = data.get("key")
        if not isinstance(key, str) or phones is None or not phones.verify(device_id, key):
            return reply(ok=False, error="unknown phone")
    follows = cron.Follows(store)
    homes = list(profile_homes(root if root is not None else store.root.parent.parent))
    if op == "inbox":
        limit, before = data.get("limit", 50), data.get("before", 0)
        if (
            isinstance(limit, bool)
            or not isinstance(limit, int)
            or isinstance(before, bool)
            or not isinstance(before, (int, float))
        ):
            return reply(ok=False, error="bad limit or before")
        return reply(ok=True, runs=cron.inbox(homes, follows.get(device_id), limit, before))
    if op == "read":
        bot, job, run = data.get("bot"), data.get("job"), data.get("run")
        if not all(isinstance(v, str) for v in (bot, job, run)):
            return reply(ok=False, error="bad bot, job or run")
        found = cron.read(homes, bot, job, run)
        return reply(ok=True, run=found) if found else reply(ok=False, error="no such run")
    if op == "follow":
        try:
            follows.set(device_id, cron.Follow.parse(data))
        except ValueError as exc:
            return reply(ok=False, error=str(exc))
    elif op != "following":
        return reply(ok=False, error=USAGE)
    current = follows.get(device_id)
    return reply(ok=True, jobs=current.jobs, failures=current.failures, default=current.default)


def _arg_limit(raw: str) -> int:
    op, rest = _split_cmd(raw)
    sub, _ = _split_cmd(rest)
    if op == "phone" and sub == "answer":
        return MAX_VSCREEN_ANSWER_ARG
    if (op == "schedule" and sub in ("intake", "snapshot")) or op == "vscreen-event":
        return MAX_LARGE_ARG
    return MAX_ARG


def _check_trusted(trusted_fn: Callable[..., bool], platform: str) -> bool:
    if platform and not is_trusted_surface_name(platform):
        return False
    try:
        return bool(trusted_fn(platform=platform))
    except TypeError:
        return bool(trusted_fn())


def make_handler(
    store: Store,
    version: str,
    watching: Callable[[], bool],
    trusted: Callable[..., bool] = trusted_surface,
    phones: Optional[Phones] = None,
    root: Optional[Path] = None,
    ntfy: Optional[push.NtfyConfig] = None,
    wake_store: Optional[VScreenWakeStore] = None,
    schedule_service: Optional[ScheduleService] = None,
) -> Callable[..., str]:
    def reply(**data) -> str:
        return json.dumps(data, separators=(",", ":"), ensure_ascii=False)

    def handle(raw: str, platform: str = "") -> str:
        try:
            if not _check_trusted(trusted, platform):
                return reply(
                    ok=False,
                    error="Hermes Phone Twin can only be managed from the paired phone app or the dashboard.",
                )
            raw = (raw or "").strip()
            if len(raw) > _arg_limit(raw):
                return reply(ok=False, error="too long")
            op, rest = _split_cmd(raw)
            if op in ("", "info", "status"):
                info = {
                    "ok": True,
                    "version": version,
                    "gateway": store.public_identity(),
                    "watching": watching(),
                    "devices": len(store.devices()),
                    "phone_tools": sorted(TOOLS),
                }
                if op == "status":
                    info["ntfy_url"] = (ntfy.base_url if ntfy else push.DEFAULT_NTFY_URL)
                    info["ntfy_override"] = bool(ntfy.override_device_server) if ntfy else False
                    info["wake_events_pending"] = wake_store.count() if wake_store is not None else 0
                    if schedule_service is not None:
                        sched = schedule_service.list_schedule(status="pending_confirmation", include_snapshot=False)
                        info["schedule_proposals_pending"] = len(sched["proposals"])
                return reply(**info)
            if op == "phone" and phones is not None:
                return phone_command(phones, rest, reply)
            if op == "cron":
                return cron_command(store, rest, reply, root, phones=phones)
            if op == "vscreen-event" and phones is not None and wake_store is not None:
                return handle_vscreen_event(store, phones, wake_store, rest, reply, ntfy=ntfy)
            if op == "schedule" and phones is not None and schedule_service is not None:
                return handle_schedule_command(phones, schedule_service, rest, reply)
            if op == "register":
                allowed = ntfy.base_url if (ntfy and ntfy.base_url != push.DEFAULT_NTFY_URL) else None
                try:
                    device = Device.parse(json.loads(rest), allowed_origin=allowed)
                    target = ntfy.resolve_origin(device) if ntfy else device.server
                    if not push.is_safe_target_origin(target, ntfy):
                        raise InvalidRegistration("server is not a safe reachable origin")
                    store.upsert(device)
                except ValueError as exc:
                    return reply(ok=False, error=str(exc) if isinstance(exc, InvalidRegistration) else "not JSON")
                log.info("phone-twin: registered %s", device.name)
                return reply(ok=True, version=version, gateway=store.public_identity(), watching=watching())
            if op == "unregister":
                return reply(ok=store.remove(rest))
            if op == "test":
                device = store.get(rest)
                if device is None:
                    return reply(ok=False, error="not registered")
                _, _, sig = store.identity()
                return reply(ok=push.publish(device, push.message("ping"), sig, ntfy=ntfy))
            return reply(ok=False, error=USAGE)
        except Exception as exc:
            log.exception("phone-twin: command failed")
            return reply(ok=False, error=type(exc).__name__)

    return handle
