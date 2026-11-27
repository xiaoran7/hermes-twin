"""Hermes Phone Twin plugin entrypoint.

Registers:
- ``/herald-push`` and ``/phone-twin`` dashboard-only management commands
- 14 Kyllene-compatible phone tools (``phone_battery`` .. ``phone_show_ui``)
- 3 slim Shizuku VirtualDisplay tools (``phone_screen_launch``, ``phone_screen_act``, ``phone_screen_observe``)
- 3 Solum-style notification triage & schedule planning tools
- 4 AgentHub remote control tools
- Refcounted singleton Bot Chat + cron run E2E ntfy watcher in long-lived gateway/dashboard processes.

Upstream attribution: Giton22/hermes-herald-push (MIT License).
"""

from __future__ import annotations

import logging
import threading
from typing import Optional

from . import VERSION, push
from .agenthub_tools import AgentHubClient, AgentHubConfig, register_agenthub_tools
from .commands import make_handler
from .hermes_compat import hermes_root
from .phone_bridge import Phones, register_phone_tools
from .phone_schemas import CALL_TOOL
from .schedule_tools import ScheduleService, register_schedule_tools
from .store import Store
from .vscreen_tools import VScreenConfig, VScreenRunner, register_vscreen_tools
from .vscreen_wake import VScreenWakeStore
from .watcher import Watcher, is_long_lived_process

log = logging.getLogger(__name__)

# A ring's push must fit ntfy's 4096-byte message cap once base64-sealed.
MAX_REASON_BYTES = 600
MAX_DETAILS_BYTES = 1200

_watcher_lock = threading.Lock()
_watcher: Optional[Watcher] = None
_watcher_refs: int = 0


def wake_message(request: dict) -> dict:
    """Build the E2E push payload notifying a phone of a pending tool request or incoming voice ring."""
    if request.get("tool") != CALL_TOOL:
        return push.message("phone_request", request_id=request["id"])
    args = request.get("args") or {}
    details = args.get("details")
    return push.message(
        "phone_call",
        request_id=request["id"],
        session=request.get("session") or None,
        expires=request.get("expires"),
        reason=push.clip_bytes(str(args.get("reason") or ""), MAX_REASON_BYTES),
        details=push.clip_bytes(details, MAX_DETAILS_BYTES) if isinstance(details, str) else None,
    )


def register(ctx) -> None:
    """Plugin lifecycle entry point called by Hermes."""
    global _watcher, _watcher_refs
    root = hermes_root()
    ntfy_cfg = push.NtfyConfig.from_env_and_ctx(ctx)
    allowed_origin = ntfy_cfg.base_url if ntfy_cfg.override_device_server else None
    # Keep upstream plugin-data directory name so existing Kyllene keys/devices migrate transparently.
    store = Store(root / "plugin-data" / "herald-push", allowed_origin=allowed_origin)
    unloaded = threading.Event()

    def watching() -> bool:
        with _watcher_lock:
            return _watcher is not None

    def wake(device_id: str, request: dict) -> None:
        device = store.get(device_id)
        if device is None:
            return
        _, _, sig = store.identity()
        push.publish(device, wake_message(request), sig, ntfy=ntfy_cfg)

    phones = Phones(store, wake, interrupted_fn=unloaded.is_set)
    wake_store = VScreenWakeStore(store)
    vscreen_runner = VScreenRunner(VScreenConfig.from_env_and_ctx(ctx), phones=phones, wake_store=wake_store)
    schedule_service = ScheduleService(store, ntfy=ntfy_cfg)
    agenthub_client = AgentHubClient(AgentHubConfig.from_env_and_ctx(ctx))

    register_phone_tools(
        ctx,
        phones,
        vscreen_ready=lambda: vscreen_runner.is_armed,
        agenthub_ready=lambda: agenthub_client.config.configured,
    )
    register_vscreen_tools(ctx, vscreen_runner)
    register_schedule_tools(ctx, schedule_service)
    register_agenthub_tools(ctx, agenthub_client)

    handler = make_handler(
        store,
        VERSION,
        watching,
        phones=phones,
        root=root,
        ntfy=ntfy_cfg,
        wake_store=wake_store,
        schedule_service=schedule_service,
    )
    args_hint = (
        "info | status | register <json> | unregister <id> | test <id> | "
        "phone … | cron … | vscreen-event <json> | schedule …"
    )
    ctx.register_command(
        "herald-push",
        handler,
        description="Hermes Phone Twin (Kyllene herald-push compatible) phone bridge and push management",
        args_hint=args_hint,
    )
    ctx.register_command(
        "phone-twin",
        handler,
        description="Alias for /herald-push (Hermes Phone Twin phone bridge and push management)",
        args_hint=args_hint,
    )

    acquired_watcher_ref = False
    if is_long_lived_process():
        with _watcher_lock:
            _watcher_refs += 1
            acquired_watcher_ref = True
            if _watcher is None:
                _watcher = Watcher(root, store, ntfy=ntfy_cfg)
                _watcher.start()
                log.info("phone-twin: watching Bot Chats and cron runs (ntfy=%s)", ntfy_cfg.base_url)
            elif ntfy_cfg.override_device_server:
                current_ntfy = getattr(_watcher, "ntfy", None)
                if current_ntfy is None or not current_ntfy.override_device_server:
                    _watcher.ntfy = ntfy_cfg
                    watcher_store = getattr(_watcher, "store", None)
                    if watcher_store is not None:
                        watcher_store._allowed_origin = ntfy_cfg.base_url
                    log.info("phone-twin: updated watcher ntfy override (%s)", ntfy_cfg.base_url)

    def cleanup() -> None:
        global _watcher, _watcher_refs
        if unloaded.is_set():
            return
        unloaded.set()
        if not acquired_watcher_ref:
            return
        to_stop: Optional[Watcher] = None
        with _watcher_lock:
            _watcher_refs = max(0, _watcher_refs - 1)
            if _watcher_refs == 0 and _watcher is not None:
                to_stop = _watcher
                _watcher = None
        if to_stop is not None:
            to_stop.stop()

    on_unload = getattr(ctx, "on_unload", None)
    if callable(on_unload):
        on_unload(cleanup)
