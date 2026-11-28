"""Kyllene-compatible phone tool schemas, call helpers, and A2UI screen prompt hints.

Split out of upstream ``phone.py`` to keep every module cleanly bounded under 800 lines.
Upstream attribution: Giton22/hermes-herald-push (MIT License).
"""

from __future__ import annotations

import json
import re
from typing import Dict, List, Optional

TOOLSET = "herald_phone"

# Timeouts in seconds: reads answer immediately; mutations wait for phone confirmation.
READ_TIMEOUT = 30
CONFIRM_TIMEOUT = 120
CALL_TIMEOUT = 75
SCREEN_TIMEOUT = 300
VSCREEN_BRIDGE_TIMEOUT = 100

MAX_SCREEN_MESSAGES = 100
SHOW_UI_TOOL = "phone_show_ui"
CALL_TOOL = "phone_call_me"
VSCREEN_BRIDGE_TOOL = "phone_vscreen_run"

MAX_REASON = 300
MAX_DETAILS = 2000

_ISO = "Local date and time, ISO 8601 (2026-10-14T09:30). Without a time, the start of that day."
_CLOCK = re.compile(r"(?:[01]\d|2[0-3]):[0-5]\d")

_SCREEN_DESC = (
    "Use this, not a list in text or an HTML page, when you ask the user to pick between options, confirm, or "
    "fill in a few values. Shows a small A2UI v0.9 screen under your reply in the Android phone shell and "
    "(with wait, default true) waits up to 5 minutes for a tap. Only works for chats open on the paired phone. "
    "Returns {event, surface_id, component_id, context, data} for the tapped button, {shown: true} with wait false, "
    "or an error. Messages in order (fresh SURFACE id per new request): "
    '{"version":"v0.9","createSurface":{"surfaceId":"SURFACE","catalogId":'
    '"https://a2ui.org/specification/v0_9/catalogs/basic/catalog.json","sendDataModel":true}} '
    '(optional "theme":{"primaryColor":"#RRGGBB"}), then '
    '{"version":"v0.9","updateComponents":{"surfaceId":"SURFACE","components":[...]}} with root id "root"; '
    'optionally {"version":"v0.9","updateDataModel":{"surfaceId":"SURFACE","path":"/","value":{...}}}. '
    "Supported components: Column, Row, List, Card, Divider, Modal, Tabs, Text, Icon, Image, Video, AudioPlayer, "
    "Button (event or openUrl), TextField, CheckBox, ChoicePicker, Slider, DateTimeInput. "
    "To update an existing screen within the same task, send only updateComponents/updateDataModel/deleteSurface "
    "for that surfaceId without createSurface; for a new request always use a new surfaceId."
)

CALL_NOTES = {
    "answered": (
        "The user picked up. They're talking with Hermes by voice now, and the call opened with your "
        "reason. What they say comes in as their next messages. End this turn with one short line; don't "
        "repeat the reason."
    ),
    "declined": (
        "The user declined the call. If it still matters, reach them another way now, for example a "
        "message or a reminder."
    ),
    "no_answer": (
        "The user didn't pick up. If it still matters, reach them another way now, for example a "
        "message or a reminder."
    ),
    "busy": (
        "The user is already on a call with Hermes, so it didn't ring. If it still matters, send a message "
        "instead."
    ),
    "quiet": (
        "The user set quiet hours on their phone, so it didn't ring, and another call won't ring before they "
        "end. Reach them another way now: send a message, or set a reminder for after quiet hours. Only if it "
        "truly can't wait, start your message by saying it's urgent."
    ),
}

UNREACHABLE_NOTE = (
    "The call didn't get through to the user's phone. If it still matters, reach them another way "
    "now, for example a message or a reminder."
)

SCREEN_HINT_ID = "kyllene-screens"
SCREEN_HINT = (
    "The user's paired Android phone shell can show a small screen under your reply with phone_show_ui. When you "
    "ask the user to pick between a few options, confirm or cancel something, or fill in a few values, call "
    "phone_show_ui for it instead of listing the choices in text or writing an HTML page, and still say the "
    "question in your reply. Not for answers, long content or anything to read. For progress or the next step "
    "of the same task, update that screen; for a new request, show a new one. If the call says the user can't "
    "see it, ask in words."
)


def _schema(name: str, description: str, properties: dict, required: Optional[List[str]] = None) -> dict:
    params: dict = {"type": "object", "properties": properties, "additionalProperties": False}
    if required:
        params["required"] = required
    return {"name": name, "description": description, "parameters": params}


# Exposed LLM phone tools: name -> (schema, timeout_seconds, emoji)
TOOLS: Dict[str, tuple] = {
    "phone_battery": (
        _schema(
            "phone_battery",
            "The user's phone battery: level in percent, whether it's charging and from what, and estimated "
            "time until full when known.",
            {},
        ),
        READ_TIMEOUT,
        "🔋",
    ),
    "phone_network": (
        _schema(
            "phone_network",
            "How the user's phone is connected: Wi-Fi, mobile data, ethernet or offline, whether metered, "
            "and whether a VPN is active.",
            {},
        ),
        READ_TIMEOUT,
        "📶",
    ),
    "phone_sound": (
        _schema(
            "phone_sound",
            "Read or change the user's phone sound and active media session: Do Not Disturb, ringer mode, "
            "stream volumes, and what app/track is currently playing (title, artist, album, playback state). "
            "Changes require confirmation on the phone.",
            {
                "action": {"type": "string", "enum": ["get", "now_playing", "set"]},
                "dnd": {"type": "string", "enum": ["off", "priority", "alarms", "silence"]},
                "ringer": {"type": "string", "enum": ["normal", "vibrate", "silent"]},
                "stream": {"type": "string", "enum": ["ring", "notification", "media", "alarm"]},
                "volume": {"type": "integer", "minimum": 0, "maximum": 100},
            },
            ["action"],
        ),
        CONFIRM_TIMEOUT,
        "🔔",
    ),
    "phone_alarm": (
        _schema(
            "phone_alarm",
            "Set an alarm or timer in the user's phone clock app. Shown on the phone and only set if allowed.",
            {
                "kind": {"type": "string", "enum": ["alarm", "timer"]},
                "hour": {"type": "integer", "minimum": 0, "maximum": 23},
                "minute": {"type": "integer", "minimum": 0, "maximum": 59},
                "days": {
                    "type": "array",
                    "items": {"type": "string", "enum": ["mon", "tue", "wed", "thu", "fri", "sat", "sun"]},
                },
                "seconds": {"type": "integer", "minimum": 1, "maximum": 86400},
                "label": {"type": "string", "maxLength": 80},
            },
            ["kind"],
        ),
        CONFIRM_TIMEOUT,
        "⏰",
    ),
    "phone_screen_time": (
        _schema(
            "phone_screen_time",
            "Which apps the user used on the phone and for how long, today or over the last few days.",
            {"days": {"type": "integer", "minimum": 1, "maximum": 7}},
        ),
        READ_TIMEOUT,
        "📱",
    ),
    "phone_open": (
        _schema(
            "phone_open",
            "Open something on the user's phone: a web link, maps place/route, app, or share sheet. "
            "Requires confirmation on the phone.",
            {
                "kind": {"type": "string", "enum": ["url", "map", "app", "share"]},
                "value": {"type": "string", "maxLength": 2000},
                "navigate": {"type": "boolean"},
            },
            ["kind", "value"],
        ),
        CONFIRM_TIMEOUT,
        "📲",
    ),
    "phone_clipboard": (
        _schema(
            "phone_clipboard",
            "Put up to 300 characters on the user's phone clipboard after confirmation on the phone.",
            {"text": {"type": "string", "maxLength": 300}},
            ["text"],
        ),
        CONFIRM_TIMEOUT,
        "📋",
    ),
    "phone_location": (
        _schema(
            "phone_location",
            "Where the user's phone is: latitude, longitude, accuracy in meters, timestamp, and nearest address.",
            {"fresh": {"type": "boolean"}},
        ),
        READ_TIMEOUT,
        "📍",
    ),
    "phone_geofence": (
        _schema(
            "phone_geofence",
            "Places the phone watches: add, list, or remove geofences. Adding requires phone confirmation.",
            {
                "action": {"type": "string", "enum": ["add", "list", "remove"]},
                "name": {"type": "string", "maxLength": 60},
                "latitude": {"type": "number", "minimum": -90, "maximum": 90},
                "longitude": {"type": "number", "minimum": -180, "maximum": 180},
                "radius_m": {"type": "integer", "minimum": 100, "maximum": 5000},
                "trigger": {"type": "string", "enum": ["enter", "exit"]},
                "message": {"type": "string", "maxLength": 500},
                "id": {"type": "string", "maxLength": 64},
            },
            ["action"],
        ),
        CONFIRM_TIMEOUT,
        "🗺️",
    ),
    "phone_calendar": (
        _schema(
            "phone_calendar",
            "The user's phone calendar: list events in a time range, or request adding/moving an event "
            "(mutations always require explicit user confirmation on the phone).",
            {
                "action": {"type": "string", "enum": ["list", "add", "move"]},
                "from": {"type": "string", "description": "For list. " + _ISO},
                "to": {"type": "string", "description": "For list. " + _ISO},
                "title": {"type": "string", "maxLength": 200},
                "start": {"type": "string", "description": _ISO},
                "end": {"type": "string", "description": _ISO},
                "all_day": {"type": "boolean"},
                "location": {"type": "string", "maxLength": 200},
                "notes": {"type": "string", "maxLength": 2000},
                "event_id": {"type": "string", "maxLength": 32},
            },
            ["action"],
        ),
        CONFIRM_TIMEOUT,
        "📅",
    ),
    "phone_contacts": (
        _schema(
            "phone_contacts",
            "Look up people in the user's phone contacts by name, number or email.",
            {
                "query": {"type": "string", "maxLength": 100},
                "limit": {"type": "integer", "minimum": 1, "maximum": 20},
            },
            ["query"],
        ),
        READ_TIMEOUT,
        "👤",
    ),
    "phone_health": (
        _schema(
            "phone_health",
            "The user's Health Connect data from the phone: steps, sleep sessions or heart rate.",
            {
                "metric": {"type": "string", "enum": ["steps", "sleep", "heart_rate"]},
                "from": {"type": "string", "description": _ISO},
                "to": {"type": "string", "description": _ISO},
            },
            ["metric"],
        ),
        READ_TIMEOUT,
        "❤️",
    ),
    CALL_TOOL: (
        _schema(
            CALL_TOOL,
            "Ring the user's own phone like an incoming voice call when something is urgent or requested. "
            "Waits for answered/declined/no_answer/busy/quiet status.",
            {
                "reason": {"type": "string", "maxLength": MAX_REASON},
                "details": {"type": "string", "maxLength": MAX_DETAILS},
            },
            ["reason"],
        ),
        CALL_TIMEOUT,
        "📞",
    ),
    SHOW_UI_TOOL: (
        _schema(
            SHOW_UI_TOOL,
            _SCREEN_DESC,
            {
                "messages": {
                    "type": "array",
                    "minItems": 1,
                    "maxItems": MAX_SCREEN_MESSAGES,
                    "items": {"type": "object"},
                },
                "wait": {"type": "boolean"},
            },
            ["messages"],
        ),
        SCREEN_TIMEOUT,
        "🧩",
    ),
}

# Bridge-only internal phone capabilities reportable by the phone shell (not directly registered as raw LLM tools).
BRIDGE_TOOL_TIMEOUTS: Dict[str, int] = {
    VSCREEN_BRIDGE_TOOL: VSCREEN_BRIDGE_TIMEOUT,
}


def known_phone_capabilities() -> frozenset[str]:
    return frozenset(TOOLS) | frozenset(BRIDGE_TOOL_TIMEOUTS)


def call_result(raw: str) -> str:
    """Interpret the phone's answer to a voice ring with next-step guidance."""
    try:
        data = json.loads(raw)
    except ValueError:
        data = None
    status = data.get("status") if isinstance(data, dict) else None
    if status in CALL_NOTES:
        out: dict = {"status": status, "note": CALL_NOTES[status]}
        until = data.get("until")
        if status == "quiet" and isinstance(until, str) and _CLOCK.fullmatch(until):
            out["until"] = until
            out["note"] += f" Quiet hours end at {until}, the phone's local time."
        return json.dumps(out, ensure_ascii=False)
    error = data.get("error") if isinstance(data, dict) else None
    out = {"status": "unreachable", "note": UNREACHABLE_NOTE}
    if isinstance(error, str):
        out["error"] = error
    return json.dumps(out, ensure_ascii=False)


def call_args(args: dict) -> Optional[dict]:
    """Validate and trim ``phone_call_me`` arguments; returns None without a non-empty reason."""
    reason = args.get("reason") if isinstance(args, dict) else None
    if not isinstance(reason, str) or not reason.strip():
        return None
    out = {"reason": reason.strip()[:MAX_REASON]}
    details = args.get("details")
    if isinstance(details, str) and details.strip():
        out["details"] = details.strip()[:MAX_DETAILS]
    return out
