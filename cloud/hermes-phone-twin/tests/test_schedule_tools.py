import json

import pytest

from phone_twin import commands, crypto, push, schedule_tools
from phone_twin.phone_bridge import Phones
from phone_twin.schedule_tools import MAX_FIELD_CHARS, ScheduleService, register_schedule_tools
from phone_twin.store import Device, Store

PHONE = "0b6f2c1e-1111-4222-8333-944445555666"
KEY = "a" * 64
BAD_KEY = "c" * 64


class FakeCtx:
    def __init__(self):
        self.tools = {}

    def register_tool(self, name, toolset, schema, handler, check_fn=None, emoji=""):
        assert toolset == schedule_tools.TOOLSET and schema["name"] == name
        self.tools[name] = (schema, handler)


def _setup(tmp_path):
    store = Store(tmp_path)
    enc, sig = crypto.generate_key(), crypto.generate_key()
    store.upsert(Device.parse({
        "device_id": PHONE,
        "name": "Pixel",
        "server": "https://ntfy.sh",
        "push_topic": crypto.new_topic(),
        "reply_topic": crypto.new_topic(),
        "enc_pub": crypto.encode_public(enc.public_key()),
        "sig_pub": crypto.encode_public(sig.public_key()),
    }))
    phones = Phones(store)
    phones.report(PHONE, KEY, "Pixel", ["phone_calendar"], push_id=PHONE)
    service = ScheduleService(store)
    handle = commands.make_handler(
        store, "0.8.0", lambda: True, trusted=lambda: True, phones=phones, schedule_service=service
    )
    ctx = FakeCtx()
    register_schedule_tools(ctx, service)
    return store, phones, service, handle, ctx


def test_schedule_intake_enforces_user_permission_clamping_redaction_and_auth(tmp_path):
    _store, _phones, _service, handle, ctx = _setup(tmp_path)

    # Unauthenticated phone rejected
    bad = json.loads(handle("schedule intake " + json.dumps({"device_id": PHONE, "key": BAD_KEY, "captures": []})))
    assert bad == {"ok": False, "error": "unknown phone"}

    payload = {
        "device_id": PHONE,
        "key": KEY,
        "captures": [
            # Rejected: local_only=True must NEVER be ingested
            {"capture_id": "c-local", "user_permitted": True, "local_only": True, "title": "Private", "body": "Stay local"},
            # Rejected: missing explicit user_permitted=True
            {"capture_id": "c-unperm", "title": "Bank", "body": "OTP 123456"},
            # Accepted: explicit user_permitted=True; huge text clamped to 2000 chars and secrets redacted
            {
                "capture_id": "c-ok-1",
                "user_permitted": True,
                "app": "com.tencent.mm",
                "sender": "Alice",
                "title": "Flight change " + ("T" * 2500),
                "body": "Move standup to 15:00; Bearer secret_token_abcdef12345 " + ("B" * 2500),
                "urgent": True,
            },
        ],
    }
    res = json.loads(handle("schedule intake " + json.dumps(payload)))
    assert res == {"ok": True, "added": 1, "rejected": 2}

    triaged = json.loads(ctx.tools["phone_notifications_triage"][1]({"urgent_only": True}))
    assert triaged["ok"] is True and triaged["pending_count"] == 1
    cap = triaged["captures"][0]
    assert cap["capture_id"] == "c-ok-1"
    assert len(cap["title"]) <= MAX_FIELD_CHARS
    assert len(cap["body"]) <= MAX_FIELD_CHARS
    assert "secret_token_abcdef12345" not in cap["body"]


def test_schedule_propose_validation_human_confirmation_and_urgent_push(tmp_path, monkeypatch):
    _store, _phones, _service, handle, ctx = _setup(tmp_path)
    sent = []
    monkeypatch.setattr(push, "publish", lambda device, payload, sig, client=None, ntfy=None: sent.append(payload) or True)

    propose = ctx.tools["phone_schedule_propose"][1]

    # Refuses unconfirmed direct mutation attempts
    for forbidden_key in ("auto_apply", "apply_immediately", "skip_confirmation", "confirmed", "force_write"):
        refused = json.loads(propose({
            "kind": "create",
            "title": "Sneaky write",
            "start_iso": "2026-11-26T14:00:00+08:00",
            "confidence": 0.9,
            "reason": "test",
            forbidden_key: True,
        }))
        assert refused["ok"] is False and "forbidden" in refused["error"].lower()

    # Refuses invalid kind, missing original_event_id for reschedule/cancel, bad ISO, end < start, bad confidence
    bad_cases = [
        {"kind": "delete_all", "title": "X", "start_iso": "2026-11-26T14:00", "confidence": 0.8, "reason": "r"},
        {"kind": "reschedule", "title": "X", "start_iso": "2026-11-26T14:00", "confidence": 0.8, "reason": "r"},
        {"kind": "cancel", "title": "X", "start_iso": "2026-11-26T14:00", "confidence": 0.8, "reason": "r"},
        {"kind": "create", "title": "X", "start_iso": "next tuesday", "confidence": 0.8, "reason": "r"},
        {"kind": "create", "title": "X", "start_iso": "2026-11-26T15:00", "end_iso": "2026-11-26T14:00", "confidence": 0.8, "reason": "r"},
        {"kind": "create", "title": "X", "start_iso": "2026-11-26T15:00", "confidence": 1.5, "reason": "r"},
    ]
    for case in bad_cases:
        assert json.loads(propose(case))["ok"] is False

    # Valid urgent proposal queues for human confirmation and triggers E2E push
    created = json.loads(propose({
        "kind": "create",
        "title": "Design Review",
        "start_iso": "2026-11-26T14:30:00+08:00",
        "end_iso": "2026-11-26T15:30:00+08:00",
        "confidence": 0.92,
        "reason": "User-permitted message requested 14:30 design review.",
        "urgent": True,
    }))
    assert created["ok"] is True and created["urgent_push_sent"] is True
    prop = created["proposal"]
    assert prop["status"] == "pending_confirmation"
    assert prop["requires_human_confirmation"] is True
    assert prop["applied"] is False
    assert len(sent) == 1 and sent[0]["type"] == "schedule_proposal"

    # Sync upcoming calendar events snapshot from phone and verify overlap conflict detection
    snap = json.loads(handle("schedule snapshot " + json.dumps({
        "device_id": PHONE,
        "key": KEY,
        "events": [
            {
                "event_id": "ev-99",
                "title": "Existing Architecture Sync",
                "start_iso": "2026-11-26T14:00:00+08:00",
                "end_iso": "2026-11-26T15:00:00+08:00",
            }
        ],
    })))
    assert snap == {"ok": True, "count": 1}

    listed = json.loads(ctx.tools["phone_schedule_list"][1]({"status": "pending_confirmation"}))
    assert listed["ok"] is True
    assert len(listed["proposals"]) == 1
    assert len(listed["upcoming_events"]) == 1
    assert len(listed["conflicts"]) == 1
    assert listed["conflicts"][0]["event_id"] == "ev-99"

    # Phone confirms decision via authenticated slash command
    decided = json.loads(handle("schedule decide " + json.dumps({
        "device_id": PHONE,
        "key": KEY,
        "proposal_id": prop["proposal_id"],
        "decision": "approved",
    })))
    assert decided["ok"] is True and decided["proposal"]["status"] == "approved"


def test_schedule_tools_refused_on_messaging_platform(tmp_path, monkeypatch):
    _store, _phones, _service, _handle, ctx = _setup(tmp_path)
    monkeypatch.setattr(schedule_tools, "on_messaging_platform", lambda: True)
    for name in ("phone_notifications_triage", "phone_schedule_propose", "phone_schedule_list"):
        out = json.loads(ctx.tools[name][1]({}))
        assert "messaging" in out["error"].lower()


def test_schedule_local_only_strict_mixed_tz_utc_and_device_partitioning(tmp_path):
    store, phones, service, handle, ctx = _setup(tmp_path)
    phone_b = "11111111-2222-4333-8444-555555555666"
    key_b = "b" * 64
    phones.report(phone_b, key_b, "Tablet", ["phone_calendar"])

    # Rejects truthy/non-False local_only variants (1, "true", "0", 0, None)
    intake = json.loads(
        handle(
            "schedule  intake  "
            + json.dumps({
                "device_id": PHONE,
                "key": KEY,
                "captures": [
                    {"capture_id": "c-int-1", "user_permitted": True, "local_only": 1, "title": "Secret"},
                    {"capture_id": "c-str-t", "user_permitted": True, "local_only": "true", "title": "Secret"},
                    {"capture_id": "c-int-0", "user_permitted": True, "local_only": 0, "title": "Ambiguous"},
                    {"capture_id": "c-none", "user_permitted": True, "local_only": None, "title": "Ambiguous"},
                    {"capture_id": "c-explicit-false", "user_permitted": True, "local_only": False, "title": "Allowed"},
                ],
            })
        )
    )
    assert intake == {"ok": True, "added": 1, "rejected": 4}

    # Rejects bool-as-int on triage limit
    bad_triage = json.loads(ctx.tools["phone_notifications_triage"][1]({"limit": True}))
    assert bad_triage["ok"] is False

    # Rejects mixed naive + aware start_iso/end_iso
    propose = ctx.tools["phone_schedule_propose"][1]
    mixed1 = json.loads(propose({
        "kind": "create",
        "title": "Mixed TZ",
        "start_iso": "2026-11-26T14:00:00+08:00",
        "end_iso": "2026-11-26T15:00:00",
        "confidence": 0.9,
        "reason": "test",
    }))
    mixed2 = json.loads(propose({
        "kind": "create",
        "title": "Mixed TZ 2",
        "start_iso": "2026-11-26T14:00:00",
        "end_iso": "2026-11-26T15:00:00Z",
        "confidence": 0.9,
        "reason": "test",
    }))
    assert mixed1["ok"] is False and mixed2["ok"] is False

    # Naive datetime epoch matches explicit UTC without host-TZ drift
    _, naive_dt = schedule_tools._parse_iso("2026-11-26T14:00:00", "start_iso")
    _, utc_dt = schedule_tools._parse_iso("2026-11-26T14:00:00Z", "start_iso")
    assert schedule_tools._comparable_epoch(naive_dt) == schedule_tools._comparable_epoch(utc_dt)

    # Multi-device snapshot & proposal partitioning: Phone B cannot overwrite Phone A's snapshot or decide Phone A's proposal
    assert json.loads(handle("schedule snapshot " + json.dumps({
        "device_id": PHONE, "key": KEY, "events": [{"event_id": "ea", "title": "A Sync", "start_iso": "2026-11-26T10:00:00Z"}]
    }))) == {"ok": True, "count": 1}
    assert json.loads(handle("schedule snapshot " + json.dumps({
        "device_id": phone_b, "key": key_b, "events": [{"event_id": "eb", "title": "B Sync", "start_iso": "2026-11-26T10:00:00Z"}]
    }))) == {"ok": True, "count": 1}
    all_sched = service.list_schedule(include_snapshot=True)
    assert {e["event_id"] for e in all_sched["upcoming_events"]} == {"ea", "eb"}

    # Proposal tied to c-explicit-false inherits PHONE device_id
    prop_a = json.loads(propose({
        "kind": "create",
        "title": "A Only",
        "start_iso": "2026-11-26T10:00:00Z",
        "confidence": 0.85,
        "reason": "from phone A capture",
        "source_capture_id": "c-explicit-false",
    }))["proposal"]
    assert prop_a["device_id"] == PHONE
    # Phone B cannot see or decide Phone A's proposal
    b_props = json.loads(handle("schedule proposals " + json.dumps({"device_id": phone_b, "key": key_b})))
    assert b_props["ok"] is True and b_props["proposals"] == []
    b_decide = json.loads(handle("schedule decide " + json.dumps({
        "device_id": phone_b, "key": key_b, "proposal_id": prop_a["proposal_id"], "decision": "approved"
    })))
    assert b_decide["ok"] is False
    # Phone A can decide its own proposal
    a_decide = json.loads(handle("schedule decide " + json.dumps({
        "device_id": PHONE, "key": KEY, "proposal_id": prop_a["proposal_id"], "decision": "approved"
    })))
    assert a_decide["ok"] is True and a_decide["proposal"]["status"] == "approved"
