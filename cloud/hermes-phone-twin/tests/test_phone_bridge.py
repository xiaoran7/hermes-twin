import json
import threading
import time

import pytest

from phone_twin import commands, phone_bridge, phone_schemas, plugin
from phone_twin.phone_bridge import Phones
from phone_twin.store import Store

PHONE = "0b6f2c1e-1111-4222-8333-944445555666"
OTHER = "99999999-aaaa-bbbb-cccc-dddddddddddd"
KEY = "a" * 64
OTHER_KEY = "b" * 64


def answer_when_asked(phones: Phones, device_id: str, result=None, error=None, wait: float = 5.0):
    def run():
        deadline = time.time() + wait
        while time.time() < deadline:
            waiting = phones.pending(device_id)
            if waiting:
                phones.answer(device_id, waiting[0]["id"], result, error)
                return
            time.sleep(0.02)

    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    return thread


class FakeCtx:
    def __init__(self):
        self.tools = {}
        self.prompt_sections = {}

    def register_tool(self, name, toolset, schema, handler, check_fn=None, emoji=""):
        assert toolset == phone_schemas.TOOLSET and schema["name"] == name
        self.tools[name] = (handler, check_fn)

    def register_system_prompt_section(self, section_id, content):
        self.prompt_sections[section_id] = content


def test_only_known_tools_are_kept_and_key_binding_enforced(tmp_path):
    phones = Phones(Store(tmp_path))
    kept = phones.report(PHONE, KEY, "Pixel", ["phone_battery", "rm_rf", "phone_vscreen_run", "phone_battery"])
    assert kept == ["phone_battery", "phone_vscreen_run"]
    assert phones.offered("phone_battery") and phones.offered("phone_vscreen_run")
    assert not phones.offered("phone_location")

    with pytest.raises(ValueError):
        phones.report(PHONE, OTHER_KEY, "Thief", ["phone_battery"])
    assert phones.verify(PHONE, KEY) and not phones.verify(PHONE, OTHER_KEY)
    stored = (tmp_path / "phone" / "phones.json").read_text(encoding="utf-8")
    assert KEY not in stored


def test_routing_by_chat_connection_and_user_order(tmp_path):
    now = [1_000_000.0]
    phones = Phones(Store(tmp_path), clock=lambda: now[0])
    phones.report(PHONE, KEY, "Pixel", ["phone_battery"])
    phones.report(OTHER, OTHER_KEY, "Tablet", ["phone_battery"])
    assert phones.here(PHONE, "sid-pixel")
    now[0] += 10
    assert phones.here(OTHER, "sid-tablet")
    assert phones.phone_for("phone_battery", "sid-pixel") == PHONE
    assert phones.phone_for("phone_battery", "sid-tablet") == OTHER
    assert phones.order([PHONE, OTHER])
    now[0] += phone_bridge.JUST_SENT_SECONDS
    assert phones.phone_for("phone_battery") == PHONE


def test_phone_tool_registration_dispatch_and_messaging_refusal(tmp_path, monkeypatch):
    ctx = FakeCtx()
    phones = Phones(Store(tmp_path))
    phone_bridge.register_phone_tools(ctx, phones)
    assert set(ctx.tools) == set(phone_schemas.TOOLS)
    handler, check = ctx.tools["phone_battery"]
    assert check() is False

    phones.report(PHONE, KEY, "Pixel", ["phone_battery", phone_schemas.SHOW_UI_TOOL])
    assert check() is True
    assert phone_schemas.SHOW_UI_TOOL in ctx.prompt_sections[phone_schemas.SCREEN_HINT_ID]({"platform": ""})
    assert ctx.prompt_sections[phone_schemas.SCREEN_HINT_ID]({"platform": "telegram"}) == ""

    answer_when_asked(phones, PHONE, result={"level": 88, "charging": True})
    out = json.loads(handler({}, session_id="s1"))
    assert out == {"level": 88, "charging": True}

    monkeypatch.setattr(phone_bridge, "on_messaging_platform", lambda: True)
    refused = json.loads(handler({}, session_id="s1"))
    assert "messaging platform" in refused["error"]


def test_phone_commands_require_device_key(tmp_path):
    store = Store(tmp_path)
    phones = Phones(store)
    handle = commands.make_handler(store, "0.8.0", lambda: True, trusted=lambda: True, phones=phones)
    ok = json.loads(handle("phone tools " + json.dumps({"device_id": PHONE, "key": KEY, "name": "Pixel", "tools": ["phone_battery"]})))
    assert ok == {"ok": True, "tools": ["phone_battery"]}

    for op in ("pending", "answer", "here", "list", "order", "remove"):
        bad = json.loads(
            handle(
                f"phone {op} "
                + json.dumps({"device_id": PHONE, "key": OTHER_KEY, "id": "0" * 32, "sid": "s1", "ids": []})
            )
        )
        assert bad == {"ok": False, "error": "unknown phone"}


def test_call_me_wake_message_and_result_handling():
    req = {
        "id": "f" * 32,
        "tool": phone_schemas.CALL_TOOL,
        "session": "sess-1",
        "expires": 1_800_000_075,
        "args": {"reason": "Urgent alert", "details": "Deploy failed on build 99"},
    }
    msg = plugin.wake_message(req)
    assert msg["type"] == "phone_call" and msg["reason"] == "Urgent alert"
    quiet = json.loads(phone_schemas.call_result(json.dumps({"status": "quiet", "until": "07:00"})))
    assert quiet["status"] == "quiet" and quiet["until"] == "07:00"
    unreachable = json.loads(phone_schemas.call_result(json.dumps({"error": "timeout"})))
    assert unreachable["status"] == "unreachable"


def test_phone_bridge_device_cap_and_vscreen_limits(tmp_path):
    assert phone_bridge.MAX_BRIDGE_RESULT == 2_150_000
    assert phone_schemas.VSCREEN_BRIDGE_TIMEOUT == 100
    phones = Phones(Store(tmp_path))
    for i in range(phone_bridge.MAX_DEVICES):
        dev_id = f"{i:08x}-1111-4222-8333-944445555666"
        phones.report(dev_id, f"{i:064x}", f"Phone-{i}", ["phone_battery"])
    # Updating an existing device still succeeds at cap
    phones.report("00000000-1111-4222-8333-944445555666", f"{0:064x}", "Phone-0-updated", ["phone_battery"])
    # Adding a 33rd distinct device is refused
    with pytest.raises(ValueError, match="too many"):
        phones.report("ffffffff-1111-4222-8333-944445555666", "f" * 64, "Overflow", ["phone_battery"])
