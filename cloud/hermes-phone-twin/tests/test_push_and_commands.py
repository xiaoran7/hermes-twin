import base64
import json
import os
import sqlite3
import stat
import sys

import httpx
import pytest

from phone_twin import commands, cron, crypto, plugin, push, watcher
from phone_twin.store import Device, InvalidRegistration, Store


def make_phone(**overrides):
    enc, sig = crypto.generate_key(), crypto.generate_key()
    data = {
        "device_id": "0b6f2c1e-1111-4222-8333-944445555666",
        "name": "Pixel",
        "server": "https://ntfy.sh",
        "push_topic": crypto.new_topic(),
        "reply_topic": crypto.new_topic(),
        "enc_pub": crypto.encode_public(enc.public_key()),
        "sig_pub": crypto.encode_public(sig.public_key()),
    }
    data.update(overrides)
    return data, enc


@pytest.mark.parametrize("bad", [
    {"server": "http://ntfy.sh"},
    {"server": "https://evil.example/path"},
    {"server": "https://user@host"},
    {"push_topic": "mytopic"},
    {"push_topic": "hp-" + "0" * 31},
    {"device_id": "../../etc"},
    {"enc_pub": "AAAA"},
    {"sig_pub": 5},
])
def test_registration_fields_are_validated(bad):
    data, _ = make_phone(**bad)
    with pytest.raises(InvalidRegistration):
        Device.parse(data)


def test_self_hosted_ntfy_override_and_auth_scoping(tmp_path, monkeypatch):
    import ipaddress

    monkeypatch.setattr(push, "_resolve_host_ips", lambda _h, _p: [ipaddress.ip_address("1.1.1.1")])
    store = Store(tmp_path)
    data, enc = make_phone(server="https://ntfy.sh")
    device = Device.parse(data)
    _, _, sig = store.identity()

    seen_requests = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen_requests.append((str(request.url), dict(request.headers), request.content))
        return httpx.Response(200, text="ok")

    transport = httpx.MockTransport(handler)
    with httpx.Client(transport=transport) as client:
        # 1. Self-hosted loopback ntfy with Bearer token overrides device.server
        cfg = push.NtfyConfig(
            base_url="http://127.0.0.1:8095",
            override_device_server=True,
            bearer_token="ntfy-secret-tok",
        )
        assert push.publish(device, push.message("ping"), sig, client=client, ntfy=cfg) is True
        url, headers, body = seen_requests[-1]
        assert url == f"http://127.0.0.1:8095/{device.push_topic}"
        assert headers["authorization"] == "Bearer ntfy-secret-tok"
        assert "title" not in headers and "tags" not in headers and "priority" not in headers
        opened = json.loads(
            crypto.open_envelope(
                crypto.Envelope.from_json(body.decode("utf-8")),
                device.push_topic,
                crypto.G2P,
                enc,
                crypto.decode_public(store.public_identity()["sig_pub"]),
            )
        )
        assert opened["type"] == "ping"

        # 2. Basic auth only sent when target matches configured base_url (never leaked to third-party host!)
        basic_cfg = push.NtfyConfig(
            base_url="https://ntfy.example.com",
            override_device_server=False,
            basic_auth="hermes:s3cr3t",
        )
        # Device points to https://ntfy.sh -> must NOT leak ntfy.example.com basic auth
        assert push.publish(device, push.message("ping"), sig, client=client, ntfy=basic_cfg) is True
        url2, headers2, _ = seen_requests[-1]
        assert url2 == f"https://ntfy.sh/{device.push_topic}"
        assert "authorization" not in headers2

        # Device points to matching self-hosted origin -> Basic auth attached
        own_data, _ = make_phone(server="https://ntfy.example.com")
        own_device = Device.parse(own_data)
        assert push.publish(own_device, push.message("ping"), sig, client=client, ntfy=basic_cfg) is True
        url3, headers3, _ = seen_requests[-1]
        assert url3 == f"https://ntfy.example.com/{own_device.push_topic}"
        expected_b64 = base64.b64encode(b"hermes:s3cr3t").decode("ascii")
        assert headers3["authorization"] == f"Basic {expected_b64}"


def test_ntfy_config_reads_env(monkeypatch):
    monkeypatch.setenv("HERMES_TWIN_NTFY_URL", "http://127.0.0.1:8095/")
    monkeypatch.setenv("HERMES_TWIN_NTFY_TOKEN", "tok-123")
    cfg = push.NtfyConfig.from_env_and_ctx(None)
    assert cfg.base_url == "http://127.0.0.1:8095"
    assert cfg.override_device_server is True
    assert cfg.bearer_token == "tok-123"


def test_commands_info_status_register_unregister_and_surface_guard(tmp_path):
    store = Store(tmp_path)
    data, _ = make_phone()
    untrusted = commands.make_handler(store, "0.8.0", lambda: True, trusted=lambda: False)
    assert json.loads(untrusted("register " + json.dumps(data)))["ok"] is False
    assert json.loads(untrusted("status"))["ok"] is False
    assert store.devices() == []

    ntfy = push.NtfyConfig(base_url="http://127.0.0.1:8095", override_device_server=True)
    handle = commands.make_handler(store, "0.8.0", lambda: True, trusted=lambda: True, ntfy=ntfy)
    reg = json.loads(handle("register " + json.dumps(data)))
    assert reg["ok"] is True and reg["gateway"]["sig_pub"] == store.public_identity()["sig_pub"]
    status = json.loads(handle("status"))
    assert status["ok"] is True and status["devices"] == 1 and status["ntfy_url"] == "http://127.0.0.1:8095"
    assert status["ntfy_override"] is True
    assert json.loads(handle("unregister " + data["device_id"]))["ok"] is True
    assert store.devices() == []


def test_trusted_surface_fails_closed_outside_dashboard():
    assert commands.trusted_surface() is False


def test_plugin_registers_both_herald_push_and_phone_twin_aliases(tmp_path, monkeypatch):
    monkeypatch.setenv("HERMES_HOME", str(tmp_path))
    monkeypatch.setattr(plugin, "hermes_root", lambda: tmp_path)
    monkeypatch.setattr(plugin, "is_long_lived_process", lambda: False)

    class FakeCtx:
        def __init__(self):
            self.commands = {}
            self.tools = {}

        def register_command(self, name, handler, **_kw):
            self.commands[name] = handler

        def register_tool(self, name, **kw):
            self.tools[name] = kw

        def on_unload(self, cb):
            pass

    ctx = FakeCtx()
    plugin.register(ctx)
    assert "herald-push" in ctx.commands
    assert "phone-twin" in ctx.commands
    assert ctx.commands["herald-push"] is ctx.commands["phone-twin"]


def test_watcher_pushes_new_replies_and_honors_profile_switch(tmp_path, monkeypatch):
    now = 1_800_000_000.0
    root = tmp_path / "hermes"
    root.mkdir(parents=True)
    conn = sqlite3.connect(root / "state.db")
    conn.execute(
        "CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT, role TEXT, content TEXT,"
        " tool_calls TEXT, active INTEGER DEFAULT 1, display_kind TEXT, timestamp REAL)"
    )
    conn.commit()
    conn.close()

    side = root / "profiles" / "side"
    side.mkdir(parents=True)
    (side / "config.yaml").write_text(
        "plugins:\n  entries:\n    phone-twin:\n      settings:\n        enabled: false\n",
        encoding="utf-8",
    )
    assert watcher.profile_enabled(side) is False
    assert watcher.profile_enabled(root) is True

    monkeypatch.setattr(watcher, "bot_chat_tip", lambda home: "s1" if (home / "state.db").exists() else None)
    sent = []
    monkeypatch.setattr(push, "publish", lambda device, payload, sig, client=None, ntfy=None: sent.append(payload) or True)
    store = Store(tmp_path / "data")
    store.upsert(Device.parse(make_phone()[0]))
    w = watcher.Watcher(root, store, now=lambda: now)
    assert w.poll() == 0
    conn = sqlite3.connect(root / "state.db")
    conn.execute(
        "INSERT INTO messages (session_id, role, content, tool_calls, active, display_kind, timestamp)"
        " VALUES ('s1', 'assistant', 'Ready on phone', NULL, 1, NULL, ?)",
        (now,),
    )
    conn.commit()
    conn.close()
    assert w.poll() == 1
    assert sent[0]["type"] == "bot_message" and sent[0]["text"] == "Ready on phone"


def test_cron_parse_and_inbox(tmp_path):
    root = tmp_path / "root"
    folder = root / "cron" / "output" / "brief"
    folder.mkdir(parents=True)
    doc = (
        "# Cron Job: Morning Brief\n\n**Job ID:** brief\n**Run Time:** 2026-10-12 08:00:00\n\n"
        "## Prompt\n\nBrief.\n\n## Response\n\nAll systems green.\n"
    )
    (folder / "2026-10-12_08-00-00.md").write_text(doc, encoding="utf-8")
    runs = cron.inbox([("default", root)], cron.Follow({"brief": "notify"}))
    assert len(runs) == 1 and runs[0]["text"] == "All systems green." and runs[0]["status"] == "ok"


@pytest.mark.skipif(sys.platform == "win32", reason="POSIX modes")
def test_private_files_are_0600(tmp_path):
    store = Store(tmp_path / "data")
    store.identity()
    store.upsert(Device.parse(make_phone()[0]))
    for name in ("identity.json", "devices.json"):
        assert stat.S_IMODE(os.stat(tmp_path / "data" / name).st_mode) == 0o600


@pytest.mark.parametrize("ssrf_server", [
    "https://127.0.0.1",
    "https://127.0.0.1:8443",
    "https://[::1]:8443",
    "https://localhost",
    "https://169.254.169.254",
    "https://[fe80::1]",
    "https://10.0.0.1",
    "https://172.16.0.1",
    "https://192.168.1.5",
    "https://100.64.0.12",
    "https://224.0.0.1",
    "https://0.0.0.0",
    "https://[::]",
    "https://ntfy.sh:70000",
    "https://ntfy.sh:0",
])
def test_ssrf_literal_servers_and_bad_ports_rejected(ssrf_server):
    data, _ = make_phone(server=ssrf_server)
    with pytest.raises(InvalidRegistration):
        Device.parse(data)


def test_ssrf_dns_rebinding_blocked_and_scheme_auth_matching(tmp_path, monkeypatch):
    import ipaddress

    store = Store(tmp_path)
    _, _, sig = store.identity()
    data, _ = make_phone(server="https://rebind.example.com")
    device = Device.parse(data)

    # DNS resolves to CGNAT / loopback -> publish refuses without touching HTTP transport
    called = []
    client = httpx.Client(transport=httpx.MockTransport(lambda req: called.append(req) or httpx.Response(200)))
    for bad_ip in ("127.0.0.1", "169.254.169.254", "10.0.0.5", "100.64.0.1", "224.0.0.1", "::1"):
        monkeypatch.setattr(push, "_resolve_host_ips", lambda _h, _p, _ip=bad_ip: [ipaddress.ip_address(_ip)])
        assert push.publish(device, push.message("ping"), sig, client=client) is False
    assert called == []

    # Auth header MUST match (scheme, host, port) — never leak HTTPS token to plain HTTP
    cfg = push.NtfyConfig(base_url="https://ntfy.example.com", bearer_token="secret-ntfy")
    assert cfg.auth_header_for("https://ntfy.example.com") == "Bearer secret-ntfy"
    assert cfg.auth_header_for("http://ntfy.example.com") is None

    # IPv6 operator ntfy_url supported
    monkeypatch.setenv("HERMES_TWIN_NTFY_URL", "http://[::1]:8095")
    ipv6_cfg = push.NtfyConfig.from_env_and_ctx(None)
    assert ipv6_cfg.base_url == "http://[::1]:8095" and ipv6_cfg.override_device_server is True


def test_exclusive_lock_reentry_and_corrupt_identity_guard(tmp_path):
    store = Store(tmp_path)
    # Re-entrant acquisition in the same thread must not deadlock
    with store._lock():
        with store._lock():
            gw_id, _, _ = store.identity()
            assert gw_id
    # Corrupt identity.json raises clean ValueError without silently overwriting
    (tmp_path / "identity.json").write_text("{corrupt", encoding="utf-8")
    with pytest.raises(ValueError, match="corrupt gateway identity"):
        store.identity()


def test_cron_traversal_rejection_auth_and_whitespace_normalization(tmp_path):
    from phone_twin.phone_bridge import Phones

    root = tmp_path / "hermes"
    (root / "cron" / "output" / "brief").mkdir(parents=True)
    # Put a markdown file outside cron/output to verify .. traversal cannot read it
    (root / "cron" / "2026-10-12_08-00-00.md").write_text("# Cron Job: Leak\n\n## Response\n\nSECRET\n", encoding="utf-8")
    assert cron.read([("default", root)], "default", "..", "2026-10-12_08-00-00") is None
    assert cron.read([("default", root)], "default", ".", "2026-10-12_08-00-00") is None
    assert cron.read([("..", root)], "..", "brief", "2026-10-12_08-00-00") is None

    store = Store(tmp_path / "data")
    phones = Phones(store)
    dev_id = "0b6f2c1e-1111-4222-8333-944445555666"
    key = "a" * 64
    store.upsert(Device.parse(make_phone(device_id=dev_id)[0]))
    phones.report(dev_id, key, "Pixel", ["phone_battery"])
    handle = commands.make_handler(store, "0.8.0", lambda: True, trusted=lambda: True, phones=phones, root=root)

    # Bad device_id rejected
    assert json.loads(handle("cron following " + json.dumps({"device_id": "../bad"})))["ok"] is False
    # Wrong key rejected when key is supplied
    assert json.loads(handle("cron follow " + json.dumps({"device_id": dev_id, "key": "f" * 64, "default": "notify"})))["ok"] is False
    # Valid key succeeds
    assert json.loads(handle("cron  follow  " + json.dumps({"device_id": dev_id, "key": key, "default": "notify"})))["ok"] is True
    # Bool-as-int rejected on inbox
    assert json.loads(handle("cron inbox " + json.dumps({"device_id": dev_id, "limit": True})))["ok"] is False
    # Whitespace normalization preserves elevated arg limit for phone answer
    assert commands._arg_limit("phone  answer\t{}") == commands.MAX_VSCREEN_ANSWER_ARG
    assert commands._arg_limit("schedule\nintake  {}") == commands.MAX_LARGE_ARG


def test_trusted_surface_rejects_webhooks_and_untrusted_platforms(tmp_path, monkeypatch):
    from phone_twin import hermes_compat

    monkeypatch.setitem(sys.modules, "tui_gateway.server", object())
    monkeypatch.delenv("HERMES_PLATFORM", raising=False)
    monkeypatch.setattr(hermes_compat, "session_env", lambda _k, d="": d)

    for allowed in ("", "tui", "desktop", "cli", "local"):
        assert hermes_compat.trusted_surface(platform=allowed) is True
    for forbidden in ("webhook", "msgraph_webhook", "api_server", "gateway", "tool", "kanban", "telegram", "discord"):
        assert hermes_compat.trusted_surface(platform=forbidden) is False

    handle = commands.make_handler(Store(tmp_path), "0.8.0", lambda: True)
    assert json.loads(handle("status", platform="tui"))["ok"] is True
    assert json.loads(handle("status", platform="webhook"))["ok"] is False
    assert json.loads(handle("status", platform="api_server"))["ok"] is False


def test_watcher_preserves_marks_on_transient_sqlite_error_and_plugin_refcounts(tmp_path, monkeypatch):
    root = tmp_path / "hermes"
    root.mkdir(parents=True)
    store = Store(tmp_path / "data")
    w = watcher.Watcher(root, store)
    w._marks = {"default:s1": 10, "work:s2": 20}
    w._tips = {"default": "s1"}

    def fake_homes(_root):
        return [("default", root), ("work", root / "profiles" / "work")]

    def fake_tip(home):
        if home.name == "work":
            raise sqlite3.OperationalError("database is locked")
        return "s1"

    monkeypatch.setattr(watcher, "profile_homes", fake_homes)
    monkeypatch.setattr(watcher, "bot_chat_tip", fake_tip)
    monkeypatch.setattr(watcher, "new_replies", lambda _h, _s, after: (after + 1, []))
    w.poll()
    # Mark for "work:s2" MUST NOT be pruned after transient SQLite error
    assert w._marks["work:s2"] == 20
    assert w._marks["default:s1"] == 11

    # Plugin watcher refcounting across multiple profiles + unload event cancellation
    started = []
    stopped = []

    class FakeWatcher:
        def __init__(self, *_a, **_kw):
            pass

        def start(self):
            started.append(1)

        def stop(self):
            stopped.append(1)

    monkeypatch.setattr(plugin, "hermes_root", lambda: tmp_path)
    monkeypatch.setattr(plugin, "is_long_lived_process", lambda: True)
    monkeypatch.setattr(plugin, "Watcher", FakeWatcher)
    plugin._watcher = None
    plugin._watcher_refs = 0

    unloads = []

    class FakeCtx:
        def register_tool(self, **_kw):
            pass

        def register_command(self, *_a, **_kw):
            pass

        def register_system_prompt_section(self, *_a):
            pass

        def on_unload(self, cb):
            unloads.append(cb)

    plugin.register(FakeCtx())
    plugin.register(FakeCtx())
    assert len(started) == 1 and plugin._watcher_refs == 2
    unloads[0]()
    assert stopped == [] and plugin._watcher_refs == 1 and plugin._watcher is not None
    unloads[1]()
    assert len(stopped) == 1 and plugin._watcher_refs == 0 and plugin._watcher is None
