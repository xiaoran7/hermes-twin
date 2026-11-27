"""Batch 1 full-stack review regression tests for hermes-phone-twin."""

from __future__ import annotations

import ipaddress
import json
import sqlite3
import sys
import types
from pathlib import Path

import httpx
import pytest

from phone_twin import (
    agenthub_tools,
    agenthub_wire,
    cron,
    crypto,
    hermes_compat,
    phone_bridge,
    phone_schemas,
    plugin,
    push,
    schedule_tools,
    vscreen_format,
    vscreen_tools,
    watcher,
)
from phone_twin.agenthub_tools import AgentHubClient, AgentHubConfig, register_agenthub_tools
from phone_twin.phone_bridge import Phones
from phone_twin.schedule_tools import MAX_PROPOSALS, ScheduleService, register_schedule_tools
from phone_twin.store import Device, InvalidRegistration, Store, is_forbidden_ip
from phone_twin.vscreen_tools import VScreenConfig, VScreenRunner, register_vscreen_tools
from phone_twin.vscreen_wake import VScreenWakeStore

PHONE_A = "0b6f2c1e-1111-4222-8333-944445555666"
PHONE_B = "99999999-aaaa-bbbb-cccc-dddddddddddd"
KEY_A = "a" * 64


def _make_device_dict(device_id: str = PHONE_A, server: str = "https://ntfy.sh") -> dict:
    enc, sig = crypto.generate_key(), crypto.generate_key()
    return {
        "device_id": device_id,
        "name": "Pixel",
        "server": server,
        "push_topic": crypto.new_topic(),
        "reply_topic": crypto.new_topic(),
        "enc_pub": crypto.encode_public(enc.public_key()),
        "sig_pub": crypto.encode_public(sig.public_key()),
    }


class _ToolRecorder:
    def __init__(self):
        self.tools = {}

    def register_tool(self, name, toolset, schema, handler, check_fn=None, emoji=""):
        self.tools[name] = (handler, check_fn)

    def register_system_prompt_section(self, *_args):
        pass


def test_p0_1_surface_allowlists_cli_trusted_surface_and_tool_gates(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    assert hermes_compat.TRUSTED_CONTROL_SURFACES == frozenset({"", "tui", "desktop", "gui", "cli", "local", "acp"})
    assert {"gui", "acp", "cron", "oneshot"}.issubset(hermes_compat.NON_MESSAGING_SESSION_SURFACES)

    monkeypatch.delenv("HERMES_PLATFORM", raising=False)
    monkeypatch.setattr(hermes_compat, "session_env", lambda _k, d="": d)

    # Standalone CLI host module enables trusted_surface when surface is trusted, still blocks untrusted.
    for mod in ("tui_gateway", "tui_gateway.server", "cli", "hermes_cli.main", "hermes_cli.commands"):
        monkeypatch.delitem(sys.modules, mod, raising=False)
    assert hermes_compat.trusted_surface(platform="cli") is False

    monkeypatch.setitem(sys.modules, "hermes_cli.main", types.ModuleType("hermes_cli.main"))
    for ok_surf in ("", "tui", "desktop", "gui", "cli", "local", "acp"):
        assert hermes_compat.trusted_surface(platform=ok_surf) is True
        assert hermes_compat.trusted_tool_surface(platform=ok_surf) is True
        assert hermes_compat.trusted_or_cron_surface(platform=ok_surf) is True

    assert hermes_compat.trusted_or_cron_surface(platform="cron") is True
    assert hermes_compat.trusted_tool_surface(platform="cron") is False
    assert hermes_compat.trusted_surface(platform="cron") is False

    untrusted = ("webhook", "msgraph_webhook", "api_server", "tool", "kanban", "a2a", "bot_room", "oneshot", "telegram")
    for bad in untrusted:
        assert hermes_compat.trusted_surface(platform=bad) is False
        assert hermes_compat.trusted_tool_surface(platform=bad) is False
        assert hermes_compat.trusted_or_cron_surface(platform=bad) is False

    # Verify agenthub_tools, phone_bridge, and schedule_tools check_fn + handler surface enforcement.
    store = Store(tmp_path)
    phones = Phones(store)
    phones.report(PHONE_A, KEY_A, "Pixel", ["phone_battery"])
    sched_ctx = _ToolRecorder()
    register_schedule_tools(sched_ctx, ScheduleService(store))
    phone_ctx = _ToolRecorder()
    phone_bridge.register_phone_tools(phone_ctx, phones)
    hub_ctx = _ToolRecorder()
    register_agenthub_tools(hub_ctx, AgentHubClient(AgentHubConfig(api_url="http://127.0.0.1:3101", api_token="tok")))

    # Cron allows phone_bridge & schedule_tools, denies agenthub_tools.
    monkeypatch.setenv("HERMES_PLATFORM", "cron")
    assert phone_ctx.tools["phone_battery"][1]() is True
    assert all(chk is not None and chk() is True for _h, chk in sched_ctx.tools.values())
    assert json.loads(sched_ctx.tools["phone_schedule_list"][0]({}))["ok"] is True
    assert hub_ctx.tools["agenthub_list_sessions"][1]() is False
    assert json.loads(hub_ctx.tools["agenthub_list_sessions"][0]({}))["ok"] is False

    # Untrusted non-messaging surfaces (webhook, api_server, kanban, a2a, bot_room) block ALL three toolsets!
    for bad in ("webhook", "msgraph_webhook", "api_server", "tool", "kanban", "a2a", "bot_room"):
        monkeypatch.setenv("HERMES_PLATFORM", bad)
        assert phone_ctx.tools["phone_battery"][1]() is False
        assert "error" in json.loads(phone_ctx.tools["phone_battery"][0]({}))
        assert all(chk() is False for _h, chk in sched_ctx.tools.values())
        assert "error" in json.loads(sched_ctx.tools["phone_schedule_list"][0]({}))
        assert hub_ctx.tools["agenthub_list_sessions"][1]() is False
        assert json.loads(hub_ctx.tools["agenthub_list_sessions"][0]({}))["ok"] is False


def test_p1_11_bot_chat_tip_and_cron_tip_sqlite_and_modern_sessiondb_fallbacks(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    home = tmp_path / "hermes"
    home.mkdir(parents=True)
    db_path = home / "state.db"
    conn = sqlite3.connect(db_path)
    conn.execute(
        "CREATE TABLE sessions (id TEXT PRIMARY KEY, title TEXT, source TEXT, model_config TEXT,"
        " parent_session_id TEXT, started_at REAL, ended_at REAL, end_reason TEXT, archived INTEGER)"
    )
    conn.execute("INSERT INTO sessions VALUES ('bot_root', 'Bot Chat', 'local', '{}', NULL, 100.0, 200.0, 'compression', 0)")
    conn.execute("INSERT INTO sessions VALUES ('bot_tip_2', NULL, 'local', '{}', 'bot_root', 201.0, NULL, NULL, 0)")
    conn.execute("INSERT INTO sessions VALUES ('cron_j1_20261012_080000', NULL, 'cron', '{}', NULL, 300.0, 305.0, 'compression', 0)")
    conn.execute("INSERT INTO sessions VALUES ('cron_j1_cont', NULL, 'cron', '{}', 'cron_j1_20261012_080000', 306.0, 310.0, 'complete', 0)")
    conn.commit()
    conn.close()

    # Simulate Hermes >=0.21.5 SessionDB without get_session_by_title or get_compression_tip,
    # and force standalone SQLite fallback when persistence_assembly is unavailable.
    monkeypatch.setitem(sys.modules, "persistence_assembly", None)

    class ModernSessionDB:
        def __init__(self, db_path=None, read_only=False):
            self.db_path = db_path

        def resolve_session_by_title(self, title: str):
            return "bot_root" if title == "Bot Chat" else None

        def close(self):
            pass

    fake_state = types.ModuleType("hermes_state")
    fake_state.SessionDB = ModernSessionDB
    monkeypatch.setitem(sys.modules, "hermes_state", fake_state)

    assert watcher.bot_chat_tip(home) == "bot_tip_2"

    # Also verify pure standalone mode when hermes_state is completely absent.
    monkeypatch.setitem(sys.modules, "hermes_state", None)
    assert watcher.bot_chat_tip(home) == "bot_tip_2"
    sessions = cron.run_sessions(home, "j1", ["2026-10-12_08-00-05"], zone=ipaddress.ip_address("127.0.0.1") and cron.datetime.now().astimezone().tzinfo)
    with sqlite3.connect(db_path) as ro_conn:
        assert cron._compression_tip(home, ro_conn, "cron_j1_20261012_080000") == "cron_j1_cont"
    assert isinstance(sessions, dict)


def test_p1_12_bounded_json_recomputes_next_cursor_without_skipping_truncated_events() -> None:
    events = [{"cursor": 101 + i, "kind": "assistant_message", "text": "X" * 800} for i in range(30)]
    payload = {
        "ok": True,
        "runner_id": "r1",
        "hub_session_id": "h1",
        "count": len(events),
        "next_cursor": 130,
        "events": events,
    }
    encoded = agenthub_wire._bounded_json(payload, fallback_cursor=100)
    parsed = json.loads(encoded)
    assert parsed["truncated"] is True
    assert 0 < len(parsed["events"]) < 30
    assert parsed["next_cursor"] == parsed["events"][-1]["cursor"]
    assert parsed["next_cursor"] < 130

    # Single huge event trimmed to empty list -> falls back to caller's after cursor (100), never 101!
    single_huge = {
        "ok": True,
        "count": 1,
        "next_cursor": 101,
        "events": [{"cursor": 101, "params": {f"k{i}": "Y" * 390 for i in range(24)}, "text": "Z" * 1000}],
    }
    # Force empty events via small MAX_RESPONSE_CHARS check
    orig_max = agenthub_wire.MAX_RESPONSE_CHARS
    agenthub_wire.MAX_RESPONSE_CHARS = 300
    try:
        empty_trimmed = json.loads(agenthub_wire._bounded_json(single_huge, fallback_cursor=100))
        assert empty_trimmed["events"] == []
        assert empty_trimmed["next_cursor"] == 100
    finally:
        agenthub_wire.MAX_RESPONSE_CHARS = orig_max


def test_p1_15_trust_env_false_forbidden_ipv6_tunnels_and_push_dns_rebinding(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("HTTP_PROXY", "http://127.0.0.1:9999")
    monkeypatch.setenv("HTTPS_PROXY", "http://127.0.0.1:9999")

    for client in (
        VScreenRunner(VScreenConfig(url="http://100.64.0.12:18765"))._new_client(),
        AgentHubClient(AgentHubConfig(api_url="http://100.64.0.12:3101", api_token="t"))._new_client(),
        push.new_ntfy_client(),
    ):
        try:
            assert client._trust_env is False
            assert client._mounts == {}
        finally:
            client.close()

    # Forbidden special-use / transition IPv6 and non-global IPv4
    for bad_ip in (
        "198.18.0.1",
        "192.0.2.1",
        "2001:db8::1",
        "2002:7f00:0001::1",  # 6to4 loopback
        "2002:0808:0808::1",  # 6to4 global wrapper still forbidden
        "2001:0000:4136:e378:8000:63bf:3fff:fdd2",  # Teredo
        "64:ff9b::7f00:1",  # NAT64 /96
        "64:ff9b:1::a00:1",  # NAT64 /48
        "::ffff:0:127.0.0.1",  # RFC 2765 IPv4-translated
    ):
        assert is_forbidden_ip(ipaddress.ip_address(bad_ip)) is True

    assert is_forbidden_ip(ipaddress.ip_address("8.8.8.8")) is False
    assert is_forbidden_ip(ipaddress.ip_address("2606:4700:4700::1111")) is False
    assert is_forbidden_ip(ipaddress.ip_address("100.64.0.10"), allow_private=True) is False
    assert is_forbidden_ip(ipaddress.ip_address("169.254.169.254"), allow_private=True) is True

    # TOCTOU DNS rebinding: lookup #1 (pre-flight) returns 93.184.216.34, lookup #2 (connect-time) returns 127.0.0.1!
    store = Store(tmp_path)
    _, _, sig = store.identity()
    dev = Device.parse(_make_device_dict(server="https://rebind-toctou.example.com"))
    answers = iter([[ipaddress.ip_address("93.184.216.34")], [ipaddress.ip_address("127.0.0.1")]])
    dialed = []
    monkeypatch.setattr(push, "_resolve_host_ips", lambda _h, _p: next(answers))

    ntfy_client = push.new_ntfy_client()
    try:
        orig_backend = ntfy_client._transport._pool._network_backend._backend
        monkeypatch.setattr(orig_backend, "connect_tcp", lambda host, port, **kw: dialed.append((host, port)) or (_ for _ in ()).throw(OSError("should not dial")))
        assert push.publish(dev, push.message("ping"), sig, client=ntfy_client) is False
        assert dialed == []
    finally:
        ntfy_client.close()


def test_p2_5_store_preserves_other_profile_devices_and_watcher_ntfy_override(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    store_self_hosted = Store(tmp_path, allowed_origin="http://100.125.30.53:8095")
    dev_a = Device.parse(
        _make_device_dict(device_id=PHONE_A, server="http://100.125.30.53:8095"),
        allowed_origin="http://100.125.30.53:8095",
    )
    store_self_hosted.upsert(dev_a)

    # Second profile with allowed_origin=None upserts & removes PHONE_B without wiping PHONE_A!
    store_default = Store(tmp_path, allowed_origin=None)
    dev_b = Device.parse(_make_device_dict(device_id=PHONE_B, server="https://ntfy.sh"))
    store_default.upsert(dev_b)
    assert len(store_self_hosted.devices()) == 2

    # Topic collision with PHONE_A's raw entry is still rejected even from store_default!
    colliding = Device.parse(
        {**_make_device_dict(device_id="22222222-3333-4444-8555-666666666666"), "push_topic": dev_a.push_topic}
    )
    with pytest.raises(InvalidRegistration, match="topic already registered"):
        store_default.upsert(colliding)

    assert store_default.remove(PHONE_B) is True
    assert [d.device_id for d in store_self_hosted.devices()] == [PHONE_A]

    # plugin.register updates singleton _watcher ntfy config when a profile sets override_device_server.
    class DummyWatcher:
        def __init__(self, root, store, ntfy=None):
            self.root = root
            self.store = store
            self.ntfy = ntfy

        def start(self):
            pass

        def stop(self):
            pass

    monkeypatch.setattr(plugin, "hermes_root", lambda: tmp_path / "hroot")
    monkeypatch.setattr(plugin, "is_long_lived_process", lambda: True)
    monkeypatch.setattr(plugin, "Watcher", DummyWatcher)
    plugin._watcher = None
    plugin._watcher_refs = 0

    unloads = []

    class Ctx:
        def __init__(self, cfg=None):
            self._cfg = cfg or {}

        def get_config(self, k, d=None):
            return self._cfg.get(k, d)

        def register_tool(self, **_kw):
            pass

        def register_command(self, *_a, **_kw):
            pass

        def register_system_prompt_section(self, *_a):
            pass

        def on_unload(self, cb):
            unloads.append(cb)

    try:
        plugin.register(Ctx({}))
        assert plugin._watcher.ntfy.override_device_server is False
        plugin.register(Ctx({"ntfy_url": "http://127.0.0.1:8095"}))
        assert plugin._watcher.ntfy.override_device_server is True
        assert plugin._watcher.ntfy.base_url == "http://127.0.0.1:8095"
        assert plugin._watcher.store._allowed_origin == "http://127.0.0.1:8095"
    finally:
        for fn in unloads:
            fn()


def test_p2_5_schedule_conflict_tz_alignment_explicit_duration_and_terminal_pruning(tmp_path: Path) -> None:
    svc = ScheduleService(Store(tmp_path))
    svc.update_snapshot(
        PHONE_A,
        [
            # Short 15-minute event with +08:00 timezone
            {"event_id": "short-1", "title": "Quick Standup", "start_iso": "2026-11-26T14:00:00+08:00", "end_iso": "2026-11-26T14:15:00+08:00"},
        ],
    )
    # 1. Explicit non-overlapping proposal at 14:20..14:35 MUST NOT false-conflict with 14:00..14:15
    p_non_overlap, _ = svc.create_proposal({
        "device_id": PHONE_A,
        "kind": "create",
        "title": "Follow-up",
        "start_iso": "2026-11-26T14:20:00+08:00",
        "end_iso": "2026-11-26T14:35:00+08:00",
        "confidence": 0.9,
        "reason": "after standup",
    })
    assert svc.list_schedule(device_id=PHONE_A)["conflicts"] == []
    svc.decide_proposal(p_non_overlap["proposal_id"], "dismissed", device_id=PHONE_A)

    # 2. Naive local proposal at 14:05 aligns with +08:00 event and detects conflict!
    p_naive, _ = svc.create_proposal({
        "device_id": PHONE_A,
        "kind": "create",
        "title": "Naive Local Overlap",
        "start_iso": "2026-11-26T14:05:00",
        "confidence": 0.9,
        "reason": "same local afternoon",
    })
    conflicts = svc.list_schedule(device_id=PHONE_A)["conflicts"]
    assert len(conflicts) == 1 and conflicts[0]["proposal_id"] == p_naive["proposal_id"]

    # 3. Terminal proposals are pruned before pending_confirmation proposals at MAX_PROPOSALS!
    for i in range(MAX_PROPOSALS + 10):
        created, _ = svc.create_proposal({
            "device_id": PHONE_A,
            "kind": "todo",
            "title": f"Transient-{i}",
            "start_iso": "2026-11-27T09:00:00Z",
            "confidence": 0.8,
            "reason": "fill ring",
        })
        svc.decide_proposal(created["proposal_id"], "dismissed", device_id=PHONE_A)

    pending_ids = {p["proposal_id"] for p in svc.list_schedule(status="pending_confirmation", include_snapshot=False)["proposals"]}
    assert p_naive["proposal_id"] in pending_ids
    assert len(svc.store.load_proposals()) == MAX_PROPOSALS


def test_p2_6_vscreen_wake_event_id_exact_consume_and_cli_flag_rejection(tmp_path: Path) -> None:
    store = Store(tmp_path)
    clock_val = [1700000000.0]
    wake = VScreenWakeStore(store, clock=lambda: clock_val[0], max_events=10)

    # Two identical seq=0 events in the exact same millisecond get distinct event_ids!
    ev1, _ = wake.ingest(PHONE_A, {"session": "s1", "seq": 0, "text": "Same text"})
    ev2, _ = wake.ingest(PHONE_A, {"session": "s1", "seq": 0, "text": "Same text"})
    assert ev1["event_id"] != ev2["event_id"]

    peek1 = wake.list_events(session="s1", limit=1, consume=False)
    assert [e["event_id"] for e in peek1] == [ev1["event_id"]]
    assert wake.consume_events(peek1) == 1
    assert wake.count() == 1
    remaining = wake.list_events(session="s1", limit=5, consume=True)
    assert [e["event_id"] for e in remaining] == [ev2["event_id"]]
    assert wake.count() == 0

    # Leading '-' rejected on positional app, region, target (including multi-token sound), and steps.
    ctx = _ToolRecorder()
    register_vscreen_tools(ctx, VScreenRunner(VScreenConfig(url="http://100.64.0.12:18765")))
    assert json.loads(ctx.tools["phone_screen_launch"][0]({"app": "--help"}))["code"] == "INVALID_ARGS"
    assert json.loads(ctx.tools["phone_screen_observe"][0]({"action": "look", "region": "--all"}))["code"] == "INVALID_ARGS"
    for bad_act in (
        {"action": "stop", "target": "--force"},
        {"action": "keep_off", "target": "-x"},
        {"action": "sound", "target": "play --evil"},
        {"action": "act", "steps": "--help"},
    ):
        argv, err = vscreen_format.build_act_argv(bad_act)
        assert argv is None and err is not None
        assert json.loads(ctx.tools["phone_screen_act"][0](bad_act))["code"] == "INVALID_ARGS"
