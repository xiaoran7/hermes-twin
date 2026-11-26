import base64
import json
import sys
import threading
import time
from pathlib import Path

import httpx
import pytest

from phone_twin import vscreen_tools
from phone_twin.phone_bridge import Phones
from phone_twin.phone_schemas import VSCREEN_BRIDGE_TOOL
from phone_twin.store import Store
from phone_twin.vscreen_tools import RECOVERABLE_UI_CODES, VScreenConfig, VScreenRunner, register_vscreen_tools
from phone_twin.vscreen_wake import VScreenWakeStore

# Tiny valid JPEG header bytes for deterministic screenshot testing.
FAKE_JPEG = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00\xff\xd9"
FAKE_JPEG_2 = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x02\x00\x02\x00\x00\xff\xd9"


class FakeCtx:
    def __init__(self):
        self.tools = {}
        self.checks = {}

    def register_tool(self, name, toolset, schema, handler, check_fn=None, emoji=""):
        self.tools[name] = (schema, handler)
        self.checks[name] = check_fn


def test_registers_only_three_slim_vscreen_tools():
    ctx = FakeCtx()
    runner = VScreenRunner(VScreenConfig())
    register_vscreen_tools(ctx, runner)
    assert set(ctx.tools) == {"phone_screen_launch", "phone_screen_act", "phone_screen_observe"}


@pytest.mark.parametrize("code", [
    "NOT_FOUND",
    "AMBIGUOUS",
    "STALE_ELEMENT",
    "STEP_MISSED",
    "NO_CHANGE",
    "USER_TAKEOVER",
    "APP_PARKED",
    "BUSY",
    "APP_WITH_USER",
])
def test_recoverable_ui_failures_preserve_screenshot_and_are_non_fatal(code):
    """CRITICAL AUDIT FIX: recoverable UI states must NOT drop screenshots or emit fatal tool error JSON."""
    seen_headers = {}

    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/v2/run":
            seen_headers.update(dict(request.headers))
            return httpx.Response(
                200,
                json={
                    "ok": False,
                    "exit": 1,
                    "code": code,
                    "next": "look",
                    "outcome": "missed",
                    "session": "agent-1",
                    "steps": [{"n": "1", "step": "tap MissingBtn", "status": "missed", "code": code}],
                    "screen": {
                        "app": "com.example.shop",
                        "width": 1080,
                        "height": 2400,
                        "image": "http://100.64.0.12:18765/v2/shot/shot_1.jpg",
                        "elements": [{"n": 1, "text": "Search", "x": 540, "y": 180, "clickable": True}],
                    },
                    "notes": [{"code": code, "text": "Button not visible", "next": "look"}],
                    # Duplicate bloat that MUST be stripped:
                    "text": "HUGE DUPLICATE PROSE " * 200,
                    "structuredContent": {"duplicate": True},
                },
            )
        if request.url.path == "/v2/shot/shot_1.jpg":
            return httpx.Response(200, content=FAKE_JPEG, headers={"Content-Type": "image/jpeg"})
        return httpx.Response(404)

    transport = httpx.MockTransport(handler)
    cfg = VScreenConfig(url="http://100.64.0.12:18765", token="avs_1_secretkey", default_session="agent-1")
    runner = VScreenRunner(cfg, http_client_factory=lambda: httpx.Client(transport=transport))
    ctx = FakeCtx()
    register_vscreen_tools(ctx, runner)

    res = ctx.tools["phone_screen_act"][1]({"steps": "tap MissingBtn"})
    assert seen_headers["authorization"] == "Bearer avs_1_secretkey"
    assert seen_headers["x-vscreen-session"] == "agent-1"

    # Must be a Hermes _multimodal envelope with BOTH JSON summary AND screenshot image!
    assert isinstance(res, dict) and res["_multimodal"] is True
    assert len(res["content"]) == 2
    assert res["content"][0]["type"] == "text"
    assert res["content"][1]["type"] == "image_url"
    assert res["content"][1]["image_url"]["url"].startswith("data:image/jpeg;base64,")

    summary = json.loads(res["text_summary"])
    assert summary["ok"] is False
    assert summary["recoverable"] is True
    assert summary["code"] == code
    assert summary["next"] == "look"
    assert summary["screen"]["app"] == "com.example.shop"
    assert summary["screenshot_attached"] is True
    # MUST NOT look like a fatal tool error or duplicate prose bloat!
    assert "error" not in summary
    assert "transport_error" not in summary
    assert "structuredContent" not in summary
    assert "HUGE DUPLICATE PROSE" not in res["text_summary"]
    assert res["meta"]["recoverable"] is True

    # Bonus verification against Hermes's real _detect_tool_failure when hermes-agent deps are available
    hermes_repo = Path(__file__).resolve().parents[4] / "hermes-agent"
    if (hermes_repo / "agent" / "tool_result_classification.py").is_file():
        if str(hermes_repo) not in sys.path:
            sys.path.insert(0, str(hermes_repo))
        from agent.tool_result_classification import shape_failure_error

        assert shape_failure_error(summary) is None
        try:
            from agent.display import _detect_tool_failure
        except ImportError:
            pass
        else:
            is_err_mm, _ = _detect_tool_failure("phone_screen_act", res)
            is_err_txt, _ = _detect_tool_failure("phone_screen_act", res["text_summary"])
            assert is_err_mm is False
            assert is_err_txt is False


def test_screenshot_deduplication_and_ssrf_same_origin_guard():
    calls = {"shot": 0}

    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/v2/run":
            body = json.loads(request.content.decode("utf-8"))
            if body["args"] == ["act", "tap Evil"]:
                return httpx.Response(
                    200,
                    json={"ok": True, "screen": {"image": "http://169.254.169.254/latest/meta-data"}},
                )
            return httpx.Response(
                200,
                json={"ok": True, "screen": {"app": "com.settings", "image": "/v2/shot/s1.jpg"}},
            )
        if request.url.path == "/v2/shot/s1.jpg":
            calls["shot"] += 1
            return httpx.Response(200, content=FAKE_JPEG, headers={"Content-Type": "image/jpeg"})
        return httpx.Response(404)

    transport = httpx.MockTransport(handler)
    runner = VScreenRunner(
        VScreenConfig(url="http://100.64.0.12:18765", token="tok"),
        http_client_factory=lambda: httpx.Client(transport=transport),
    )

    first = runner.run_command(["act", "tap Settings"])
    assert isinstance(first, dict) and first["_multimodal"] is True
    # Identical frame on second normal success call is deduplicated (returns compact JSON string, no duplicate image).
    second = runner.run_command(["act", "tap Settings"])
    assert isinstance(second, str)
    assert json.loads(second)["screenshot_deduplicated"] is True
    # Explicit force_image (look) always attaches screenshot even if unchanged.
    looked = runner.run_command(["look"], force_image=True)
    assert isinstance(looked, dict) and looked["_multimodal"] is True
    # Cross-origin screenshot URL is refused (no SSRF).
    evil = runner.run_command(["act", "tap Evil"], force_image=True)
    assert isinstance(evil, str)
    assert "screenshot_attached" not in json.loads(evil)


def test_genuine_transport_and_auth_failures_report_transport_error():
    def auth_fail(_req: httpx.Request) -> httpx.Response:
        return httpx.Response(401, text="invalid token")

    runner = VScreenRunner(
        VScreenConfig(url="http://100.64.0.12:18765", token="bad"),
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(auth_fail)),
    )
    out = json.loads(runner.run_command(["status"]))
    assert out["ok"] is False and out["transport_error"] is True and out["code"] == "AUTH_FAILED"
    assert "error" in out

    # Unconfigured (no vscreen_url and no bridge phone) fails cleanly with transport_error.
    unconfigured = VScreenRunner(VScreenConfig())
    out2 = json.loads(unconfigured.run_command(["status"]))
    assert out2["ok"] is False and out2["transport_error"] is True and out2["code"] == "VSCREEN_UNCONFIGURED"


def test_phone_shell_bridge_fallback_when_direct_url_unset(tmp_path):
    store = Store(tmp_path)
    phones = Phones(store)
    phone_id = "0b6f2c1e-1111-4222-8333-944445555666"
    phones.report(phone_id, "a" * 64, "Pixel", [VSCREEN_BRIDGE_TOOL])

    def answer_bridge():
        deadline = time.time() + 5
        while time.time() < deadline:
            pending = phones.pending(phone_id)
            if pending:
                req = pending[0]
                assert req["tool"] == VSCREEN_BRIDGE_TOOL
                assert req["args"]["args"] == ["launch", "Settings"]
                phones.answer(
                    phone_id,
                    req["id"],
                    {
                        "ok": False,
                        "code": "APP_WITH_USER",
                        "next": "ask_user",
                        "screen": {"app": "com.android.settings"},
                        "screenshot_b64": base64.b64encode(FAKE_JPEG_2).decode("ascii"),
                        "screenshot_mime": "image/jpeg",
                    },
                    None,
                )
                return
            time.sleep(0.02)

    t = threading.Thread(target=answer_bridge, daemon=True)
    t.start()
    runner = VScreenRunner(VScreenConfig(), phones=phones, wake_store=VScreenWakeStore(store))
    ctx = FakeCtx()
    register_vscreen_tools(ctx, runner)
    res = ctx.tools["phone_screen_launch"][1]({"app": "Settings"})
    t.join(5)

    assert isinstance(res, dict) and res["_multimodal"] is True
    summary = json.loads(res["text_summary"])
    assert summary["ok"] is False and summary["recoverable"] is True and summary["code"] == "APP_WITH_USER"
    assert summary["transport"] == "phone_bridge"
    assert res["content"][1]["image_url"]["url"].startswith("data:image/jpeg;base64,")


def test_vscreen_tools_refused_on_messaging_platform(monkeypatch):
    monkeypatch.setattr(vscreen_tools, "on_messaging_platform", lambda: True)
    ctx = FakeCtx()
    register_vscreen_tools(ctx, VScreenRunner(VScreenConfig(url="http://100.64.0.12:18765")))
    out = json.loads(ctx.tools["phone_screen_observe"][1]({"action": "status"}))
    assert out["transport_error"] is True and out["code"] == "SURFACE_REFUSED"


@pytest.mark.parametrize("fatal_code", sorted(vscreen_tools.FATAL_VSCREEN_CODES))
def test_all_15_fatal_vscreen_codes_emit_transport_error(fatal_code):
    assert len(vscreen_tools.FATAL_VSCREEN_CODES) == 15
    runner = VScreenRunner(
        VScreenConfig(url="http://100.64.0.12:18765", token="avs_1_secretkey"),
        http_client_factory=lambda: httpx.Client(
            transport=httpx.MockTransport(
                lambda _req: httpx.Response(200, json={"ok": False, "recoverable": True, "code": fatal_code, "message": "denied avs_1_secretkey"})
            )
        ),
    )
    out = json.loads(runner.run_command(["status"]))
    assert out["ok"] is False and out["transport_error"] is True and out["code"] == fatal_code
    assert "avs_1_secretkey" not in out["error"]


def test_vscreen_recoverable_flag_non_dict_screen_passthrough_redaction_and_inline_image_cap():
    runner = VScreenRunner(VScreenConfig(url="http://100.64.0.12:18765", token="tok-secret-999"))

    # Non-dict screen ("bad") without recoverable code -> non-recoverable transport_error
    non_rec = json.loads(
        runner._format_result(
            {"ok": False, "code": "UNKNOWN_CRASH", "screen": "not-a-dict", "message": "crash"},
            session="s1",
            shot=None,
            force_image=False,
            transport="direct_http",
        )
    )
    assert non_rec["transport_error"] is True and non_rec["code"] == "UNKNOWN_CRASH"

    # Explicit recoverable=False overrides screen dict -> transport_error
    explicit_false = json.loads(
        runner._format_result(
            {"ok": False, "recoverable": False, "code": "NOT_FOUND", "screen": {"app": "x"}},
            session="s1",
            shot=None,
            force_image=False,
            transport="direct_http",
        )
    )
    assert explicit_false["transport_error"] is True

    # Explicit recoverable=True is honored for novel UI codes
    explicit_true = json.loads(
        runner._format_result(
            {"ok": False, "recoverable": True, "code": "CUSTOM_UI_RETRY"},
            session="s1",
            shot=None,
            force_image=False,
            transport="direct_http",
        )
    )
    assert explicit_true["ok"] is False and explicit_true["recoverable"] is True and "transport_error" not in explicit_true

    # Passthrough fields redacted & size-capped
    formatted = json.loads(
        runner._format_result(
            {
                "ok": True,
                "host": {"note": "Bearer leaked_secret_12345 tok-secret-999"},
                "apps": [{"name": f"app-{i}", "desc": "D" * 500} for i in range(60)],
            },
            session="s1",
            shot=None,
            force_image=False,
            transport="direct_http",
        )
    )
    assert "leaked_secret_12345" not in json.dumps(formatted)
    assert "tok-secret-999" not in json.dumps(formatted)
    assert len(json.dumps(formatted["apps"])) <= vscreen_tools.MAX_PASSTHROUGH_CHARS

    # Strict data:image/(jpeg|png|webp);base64 validation + size cap + decoded-byte hashing
    svg_b64 = base64.b64encode(b"<svg></svg>").decode("ascii")
    assert vscreen_tools._extract_inline_image({"screenshot_b64": f"data:image/svg+xml;base64,{svg_b64}"}) is None
    assert vscreen_tools._extract_inline_image({"screenshot_b64": "data:image/jpeg;base64,not!!valid"}) is None
    oversized = base64.b64encode(b"\xff" * (vscreen_tools.MAX_SCREENSHOT_BYTES + 16)).decode("ascii")
    assert vscreen_tools._extract_inline_image({"screenshot_b64": f"data:image/jpeg;base64,{oversized}"}) is None

    jpeg_b64 = base64.b64encode(FAKE_JPEG).decode("ascii")
    from_data_url = vscreen_tools._extract_inline_image({"screenshot_b64": f"data:image/jpeg;base64,{jpeg_b64}"})
    from_raw = vscreen_tools._extract_inline_image({"screenshot_b64": jpeg_b64})
    assert from_data_url is not None and from_raw is not None
    assert from_data_url[1] == from_raw[1]  # hashes decoded bytes identically

    # LRU cap on _last_shot_hash at 64 sessions
    for i in range(80):
        runner._format_result({"ok": True}, session=f"sess-{i}", shot=from_raw, force_image=True, transport="direct_http")
    assert len(runner._last_shot_hash) == vscreen_tools.MAX_SHOT_SESSIONS
    assert "sess-0" not in runner._last_shot_hash and "sess-79" in runner._last_shot_hash


def test_vscreen_tools_wire_no_cache_check_fn(monkeypatch):
    # All 3 screen tools are ALWAYS discoverable on trusted surfaces even before Shizuku is armed.
    ctx = FakeCtx()
    register_vscreen_tools(ctx, VScreenRunner(VScreenConfig()))
    assert all(ctx.checks[name] is not None and ctx.checks[name]() is True for name in ctx.tools)

    ctx2 = FakeCtx()
    register_vscreen_tools(ctx2, VScreenRunner(VScreenConfig(url="http://100.64.0.12:18765")))
    assert all(ctx2.checks[name]() is True for name in ctx2.tools)

    # Hidden on untrusted messaging platforms.
    monkeypatch.setattr(vscreen_tools, "on_messaging_platform", lambda: True)
    assert all(ctx.checks[name]() is False for name in ctx.tools)
    assert all(ctx2.checks[name]() is False for name in ctx2.tools)


def test_vscreen_unarmed_returns_recoverable_phone_screen_not_armed_and_schemas_document_verbs():
    ctx = FakeCtx()
    register_vscreen_tools(ctx, VScreenRunner(VScreenConfig()))

    # Verify schemas clearly document built-in Shizuku + supported act steps verbs.
    act_schema = ctx.tools["phone_screen_act"][0]
    for verb in (
        "tap x y",
        'tap "label"',
        "tap #id",
        "swipe x1 y1 x2 y2",
        "scroll down|up|left|right",
        'type "text"',
        "key back|home|enter",
        "wait 500",
    ):
        assert verb in act_schema["description"]
        assert verb in act_schema["parameters"]["properties"]["steps"]["description"]
    assert "Shizuku" in ctx.tools["phone_screen_launch"][0]["description"]
    assert "Shizuku" in ctx.tools["phone_screen_observe"][0]["description"]

    # Invoking launch, act, or observe(look/status/apps/keep) while unarmed returns clean recoverable guidance.
    calls = [
        ("phone_screen_launch", {"app": "Settings"}),
        ("phone_screen_act", {"steps": 'tap "Wi-Fi"'}),
        ("phone_screen_observe", {"action": "look"}),
        ("phone_screen_observe", {"action": "status"}),
        ("phone_screen_observe", {"action": "apps"}),
        ("phone_screen_observe", {"action": "keep"}),
    ]
    for tool_name, args in calls:
        raw = ctx.tools[tool_name][1](args)
        data = json.loads(raw)
        assert data["ok"] is False
        assert data["recoverable"] is True
        assert data["code"] == "PHONE_SCREEN_NOT_ARMED"
        assert "Phone Control in Hermes Twin" in data["message"]
        assert "Shizuku" in data["message"]
        assert "Arm" in data["message"]
        assert "error" not in data
        assert "transport_error" not in data

    # P2-2: Unarmed stop/release/done return benign {"ok": true, "status": "already_disarmed"} instead of asking to Arm.
    for action in ("stop", "release", "done"):
        out = json.loads(ctx.tools["phone_screen_act"][1]({"action": action}))
        assert out["ok"] is True
        assert out["status"] == "already_disarmed"
        assert "Arm" not in out["message"]


def test_multi_phone_routing_unarmed_fallback_and_benign_stop_in_run_command(tmp_path, monkeypatch):
    store = Store(tmp_path)
    phones = Phones(store)
    phone_a = "0b6f2c1e-1111-4222-8333-944445555666"
    phone_b = "99999999-aaaa-bbbb-cccc-dddddddddddd"
    phones.report(phone_a, "a" * 64, "Phone A", ["phone_battery"])  # unarmed
    phones.report(phone_b, "b" * 64, "Phone B", ["phone_battery", VSCREEN_BRIDGE_TOOL])  # armed
    assert phones.here(phone_a, "sid-a")
    assert phones.here(phone_b, "sid-b")

    runner = VScreenRunner(VScreenConfig(), phones=phones, wake_store=VScreenWakeStore(store))
    ctx = FakeCtx()
    register_vscreen_tools(ctx, runner)

    # Routed to unarmed Phone A (even though Phone B is armed globally!) -> NOT armed, never dispatches to Phone B.
    monkeypatch.setattr(vscreen_tools, "turn_connection", lambda: "sid-a")
    assert runner.is_armed is False
    launch_a = json.loads(ctx.tools["phone_screen_launch"][1]({"app": "Settings"}))
    assert launch_a["ok"] is False and launch_a["recoverable"] is True and launch_a["code"] == "PHONE_SCREEN_NOT_ARMED"
    assert "transport_error" not in launch_a
    # Direct run_command() pre-check also returns recoverable PHONE_SCREEN_NOT_ARMED (and benign stop).
    cmd_a = json.loads(runner.run_command(["launch", "Settings"]))
    assert cmd_a["ok"] is False and cmd_a["recoverable"] is True and cmd_a["code"] == "PHONE_SCREEN_NOT_ARMED"
    stop_a = json.loads(runner.run_command(["stop"]))
    assert stop_a["ok"] is True and stop_a["status"] == "already_disarmed"
    assert phones.pending(phone_b) == []

    # Routed to armed Phone B -> is_armed True; if phone refuses mid-flight as unarmed/disarmed, returns recoverable PHONE_SCREEN_NOT_ARMED.
    monkeypatch.setattr(vscreen_tools, "turn_connection", lambda: "sid-b")
    assert runner.is_armed is True

    for phone_err in (
        "PHONE_SCREEN_NOT_ARMED",
        "Phone screen control is not armed",
        "Virtual display control is disarmed on the phone. Ask the user to enable biometric arming in Phone Control first.",
    ):
        def answer_err(_err=phone_err):
            deadline = time.time() + 5
            while time.time() < deadline:
                waiting = phones.pending(phone_b)
                if waiting:
                    phones.answer(phone_b, waiting[0]["id"], None, _err)
                    return
                time.sleep(0.02)

        t = threading.Thread(target=answer_err, daemon=True)
        t.start()
        res = json.loads(runner.run_command(["launch", "Settings"]))
        t.join(5)
        assert res["ok"] is False and res["recoverable"] is True and res["code"] == "PHONE_SCREEN_NOT_ARMED"
        assert "transport_error" not in res


def test_vscreen_recoverable_codes_and_shizuku_screen_element_wire_parity():
    from phone_twin.vscreen_format import MAX_ELEMENTS, _compact_screen

    expected_codes = {
        "LAUNCH_FAILED",
        "INPUT_FAILED",
        "PHONE_SCREEN_NOT_ARMED",
        "SHIZUKU_UNAVAILABLE",
        "SHIZUKU_PERMISSION_DENIED",
        "VIRTUAL_DISPLAY_FAILED",
        "VIRTUAL_DISPLAY_INPUT_FAILED",
        "HANDOFF_UNSUPPORTED",
        "UNSUPPORTED_ACTION",
        "DISARMED",
        "ELEMENT_NOT_FOUND",
        "APP_NOT_FOUND",
        "SCREEN_LOCKED",
        "INVALID_PARAMS",
        "TIMEOUT",
    }
    assert expected_codes.issubset(RECOVERABLE_UI_CODES)
    assert MAX_ELEMENTS == 60

    runner = VScreenRunner(VScreenConfig(url="http://100.64.0.12:18765"))
    for code in ("LAUNCH_FAILED", "INPUT_FAILED", "VIRTUAL_DISPLAY_INPUT_FAILED", "HANDOFF_UNSUPPORTED", "SCREEN_LOCKED"):
        out = json.loads(
            runner._format_result({"ok": False, "code": code, "message": "try again"}, session="s1", shot=None, force_image=False, transport="phone_bridge")
        )
        assert out["ok"] is False and out["recoverable"] is True and out["code"] == code and "transport_error" not in out

    # Wire parity: preserve display_id, mode, ui_tree_note, fallback_reason, integer element id, and up to 60 elements.
    raw_screen = {
        "app": "com.android.settings",
        "display_id": 0,
        "mode": "main_screen",
        "ui_tree_note": "dumped via uiautomator",
        "fallback_reason": "oem_virtual_display_blocked",
        "width": 1080,
        "height": 2400,
        "elements": [{"id": i, "n": i, "text": f"Item {i}", "x": 100, "y": 200} for i in range(1, 70)],
    }
    compacted = _compact_screen(raw_screen)
    assert compacted is not None
    assert compacted["display_id"] == 0
    assert compacted["mode"] == "main_screen"
    assert compacted["ui_tree_note"] == "dumped via uiautomator"
    assert compacted["fallback_reason"] == "oem_virtual_display_blocked"
    assert len(compacted["elements"]) == 60
    assert compacted["elements"][0]["id"] == 1
    assert compacted["elements"][-1]["id"] == 60


def test_vscreen_trusted_surface_gates_webhooks_api_server_and_messaging(monkeypatch):
    import types
    from phone_twin import hermes_compat

    ctx = FakeCtx()
    register_vscreen_tools(ctx, VScreenRunner(VScreenConfig(url="http://100.64.0.12:18765")))
    monkeypatch.delenv("HERMES_PLATFORM", raising=False)
    monkeypatch.setattr(hermes_compat, "session_env", lambda _k, d="": d)

    # Trusted surfaces allowed without requiring tui_gateway in sys.modules.
    for allowed in ("", "tui", "desktop", "cli", "local"):
        monkeypatch.setenv("HERMES_PLATFORM", allowed)
        assert all(ctx.checks[name]() is True for name in ctx.tools)

    # Untrusted surfaces denied in both check_fn AND execution across env vars and session_source().
    for denied in ("webhook", "msgraph_webhook", "api_server", "kanban", "tool", "gateway", "qqbot", "telegram"):
        monkeypatch.setenv("HERMES_PLATFORM", denied)
        assert all(ctx.checks[name]() is False for name in ctx.tools)
        refused = json.loads(ctx.tools["phone_screen_observe"][1]({"action": "status"}))
        assert refused["transport_error"] is True and refused["code"] == "SURFACE_REFUSED"

        monkeypatch.delenv("HERMES_PLATFORM", raising=False)
        monkeypatch.setattr(hermes_compat, "session_env", lambda k, d="", _d=denied: _d if k == "HERMES_SESSION_PLATFORM" else d)
        assert all(ctx.checks[name]() is False for name in ctx.tools)

        monkeypatch.setattr(hermes_compat, "session_env", lambda k, d="", _d=denied: _d if k == "HERMES_SESSION_SOURCE" else d)
        assert all(ctx.checks[name]() is False for name in ctx.tools)
        monkeypatch.setattr(hermes_compat, "session_env", lambda _k, d="": d)

    fake_cli = types.ModuleType("hermes_cli")
    fake_ps = types.ModuleType("hermes_cli.plugin_session")
    fake_ps.session_source = lambda: "api_server"
    monkeypatch.setitem(sys.modules, "hermes_cli", fake_cli)
    monkeypatch.setitem(sys.modules, "hermes_cli.plugin_session", fake_ps)
    assert all(ctx.checks[name]() is False for name in ctx.tools)
    refused2 = json.loads(ctx.tools["phone_screen_launch"][1]({"app": "Settings"}))
    assert refused2["transport_error"] is True and refused2["code"] == "SURFACE_REFUSED"
