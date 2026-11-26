import json

from phone_twin import commands, crypto, push
from phone_twin.phone_bridge import Phones
from phone_twin.store import Device, Store
from phone_twin.vscreen_tools import VScreenConfig, VScreenRunner, register_vscreen_tools
from phone_twin.vscreen_wake import VScreenWakeStore

PHONE = "0b6f2c1e-1111-4222-8333-944445555666"
KEY = "a" * 64
BAD_KEY = "f" * 64


def _register_push_device(store: Store):
    enc, sig = crypto.generate_key(), crypto.generate_key()
    device = Device.parse({
        "device_id": PHONE,
        "name": "Pixel",
        "server": "https://ntfy.sh",
        "push_topic": crypto.new_topic(),
        "reply_topic": crypto.new_topic(),
        "enc_pub": crypto.encode_public(enc.public_key()),
        "sig_pub": crypto.encode_public(sig.public_key()),
    })
    store.upsert(device)
    return device


def test_vscreen_event_ingestion_auth_dedupe_sanitization_and_push(tmp_path, monkeypatch):
    store = Store(tmp_path)
    phones = Phones(store)
    wake_store = VScreenWakeStore(store, max_events=5)
    _register_push_device(store)
    phones.report(PHONE, KEY, "Pixel", ["phone_battery"], push_id=PHONE)

    sent_pushes = []
    monkeypatch.setattr(push, "publish", lambda device, payload, sig, client=None, ntfy=None: sent_pushes.append(payload) or True)

    handle = commands.make_handler(store, "0.8.0", lambda: True, trusted=lambda: True, phones=phones, wake_store=wake_store)

    # 1. Wrong key / missing key MUST be rejected
    assert json.loads(handle("vscreen-event " + json.dumps({"device_id": PHONE, "key": BAD_KEY, "seq": 1, "text": "hi"}))) == {
        "ok": False,
        "error": "unknown phone",
    }
    assert json.loads(handle("vscreen-event " + json.dumps({"device_id": PHONE, "seq": 1, "text": "hi"})))["ok"] is False
    assert wake_store.count() == 0

    # 2. Untrusted surface rejected
    untrusted = commands.make_handler(store, "0.8.0", lambda: True, trusted=lambda: False, phones=phones, wake_store=wake_store)
    assert json.loads(untrusted("vscreen-event " + json.dumps({"device_id": PHONE, "key": KEY, "seq": 1, "text": "hi"})))["ok"] is False

    # 3. Valid broadcast relay with secret redaction + clamping + E2E wake push
    raw_event = {
        "device_id": PHONE,
        "key": KEY,
        "session": "shop-watch",
        "kind": "wake",
        "name": "price-drop",
        "seq": 42,
        "text": "Price dropped! Bearer secret_token_123456789 " + ("x" * 2500),
        "notify": True,
    }
    res = json.loads(handle("vscreen-event " + json.dumps(raw_event)))
    assert res["ok"] is True and res["stored"] is True and res["pushed"] is True
    assert len(res["event"]["text"]) <= 2000
    assert "secret_token_123456789" not in res["event"]["text"]
    assert len(sent_pushes) == 1 and sent_pushes[0]["type"] == "vscreen_wake"

    # 4. Duplicate seq is deduplicated and does not re-push
    dup = json.loads(handle("vscreen-event " + json.dumps(raw_event)))
    assert dup["ok"] is True and dup["stored"] is False and dup["pushed"] is False
    assert len(sent_pushes) == 1

    # 5. Bounded ring eviction works
    for seq in range(43, 52):
        handle("vscreen-event " + json.dumps({"device_id": PHONE, "key": KEY, "session": "shop-watch", "seq": seq, "text": f"ev-{seq}"}))
    assert wake_store.count() == 5
    events = wake_store.list_events(session="shop-watch")
    assert [e["seq"] for e in events] == [47, 48, 49, 50, 51]


def test_vscreen_observe_events_reads_and_consumes_relayed_wake_events(tmp_path):
    store = Store(tmp_path)
    phones = Phones(store)
    wake_store = VScreenWakeStore(store)
    phones.report(PHONE, KEY, "Pixel", [])
    wake_store.ingest(PHONE, {"session": "watch-1", "kind": "wake", "name": "order-ready", "seq": 7, "text": "Order ready for pickup"})

    class FakeCtx:
        def __init__(self):
            self.tools = {}

        def register_tool(self, name, toolset, schema, handler, check_fn=None, emoji=""):
            self.tools[name] = handler

    ctx = FakeCtx()
    register_vscreen_tools(ctx, VScreenRunner(VScreenConfig(), phones=phones, wake_store=wake_store))

    peek = json.loads(ctx.tools["phone_screen_observe"]({"action": "events", "session": "watch-1", "consume_relay": False}))
    assert peek["ok"] is True
    assert len(peek["relayed_events"]) == 1
    assert peek["relayed_events"][0]["name"] == "order-ready"
    assert wake_store.count() == 1

    consumed = json.loads(ctx.tools["phone_screen_observe"]({"action": "events", "session": "watch-1", "consume_relay": True}))
    assert len(consumed["relayed_events"]) == 1
    assert wake_store.count() == 0


def test_vscreen_observe_events_preserves_relayed_events_on_live_failure_and_multimodal(tmp_path):
    import base64
    import httpx

    store = Store(tmp_path)
    phones = Phones(store)
    wake_store = VScreenWakeStore(store)
    wake_store.ingest(PHONE, {"session": "watch-err", "kind": "wake", "name": "alert-1", "seq": 1, "text": "Battery low"})

    class FakeCtx:
        def __init__(self):
            self.tools = {}

        def register_tool(self, name, toolset, schema, handler, check_fn=None, emoji=""):
            self.tools[name] = handler

    # 1. Live direct HTTP failure (500 transport_error) still returns relayed_events before consuming
    fail_runner = VScreenRunner(
        VScreenConfig(url="http://100.64.0.12:18765", token="tok"),
        phones=phones,
        wake_store=wake_store,
        http_client_factory=lambda: httpx.Client(transport=httpx.MockTransport(lambda _req: httpx.Response(500, text="down"))),
    )
    ctx_fail = FakeCtx()
    register_vscreen_tools(ctx_fail, fail_runner)
    res_err = json.loads(ctx_fail.tools["phone_screen_observe"]({"action": "events", "session": "watch-err", "consume_relay": True}))
    assert res_err["transport_error"] is True
    assert len(res_err["relayed_events"]) == 1 and res_err["relayed_events"][0]["name"] == "alert-1"
    assert wake_store.count() == 0

    # 2. Live _multimodal response attaches relayed_events to both text_summary and content text block
    wake_store.ingest(PHONE, {"session": "watch-mm", "kind": "wake", "name": "alert-2", "seq": 2, "text": "Done"})
    fake_jpeg = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00\xff\xd9"
    mm_runner = VScreenRunner(
        VScreenConfig(url="http://100.64.0.12:18765", token="tok"),
        phones=phones,
        wake_store=wake_store,
        http_client_factory=lambda: httpx.Client(
            transport=httpx.MockTransport(
                lambda _req: httpx.Response(
                    200,
                    json={"ok": True, "events": [], "screenshot_b64": base64.b64encode(fake_jpeg).decode("ascii")},
                )
            )
        ),
    )
    ctx_mm = FakeCtx()
    register_vscreen_tools(ctx_mm, mm_runner)
    res_mm = ctx_mm.tools["phone_screen_observe"]({"action": "events", "session": "watch-mm", "consume_relay": True})
    assert isinstance(res_mm, dict) and res_mm["_multimodal"] is True
    assert len(json.loads(res_mm["text_summary"])["relayed_events"]) == 1
    assert len(json.loads(res_mm["content"][0]["text"])["relayed_events"]) == 1
    assert wake_store.count() == 0
