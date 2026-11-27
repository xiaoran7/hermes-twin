"""Agent-VScreen wake event relay (``com.kilon.agentvscreen.action.EVENT``).

When ``Agent-VScreen`` fires a targeted broadcast for ``--keep wake``, the Android phone shell
forwards it via ``/herald-push vscreen-event <json>`` (authenticated with ``device_id`` + ``key``).
Events are sanitized, deduplicated, stored in a bounded ring on disk, optionally pushed over E2E
ntfy, and made queryable via ``phone_screen_observe(action="events")``.
"""

from __future__ import annotations

from collections import Counter
import json
import logging
import re
import time
import uuid
from pathlib import Path
from typing import Callable, List, Optional

from . import push
from .hermes_compat import clamp_text
from .phone_bridge import Phones
from .store import Store, read_json, write_private

log = logging.getLogger(__name__)

MAX_RING_EVENTS = 200
MAX_TEXT_CHARS = 2000
MAX_NAME_CHARS = 128
MAX_KIND_CHARS = 64
SESSION_RE = re.compile(r"^[A-Za-z0-9_.:-]{1,64}$")
ALLOWED_KINDS = frozenset({"wake", "watch", "keep", "ask", "teach", "handback", "schedule", "takeover", "event"})


def _sanitize_event(device_id: str, data: dict, now_ms: int) -> dict:
    """Validate and sanitize a relayed VScreen broadcast event."""
    nested = data.get("event")
    if isinstance(data.get("json"), str):
        try:
            parsed = json.loads(data["json"])
            if isinstance(parsed, dict) and nested is None:
                nested = parsed
        except ValueError:
            pass
    src = nested if isinstance(nested, dict) else data

    session = str(src.get("session") or data.get("session") or "default").strip()
    if not SESSION_RE.match(session):
        raise ValueError("bad session")

    raw_kind = str(src.get("kind") or data.get("kind") or "wake").strip().lower()
    kind = raw_kind if raw_kind in ALLOWED_KINDS else clamp_text(raw_kind, MAX_KIND_CHARS, redact=False) or "wake"
    if not re.fullmatch(r"[A-Za-z0-9_.:-]{1,64}", kind):
        raise ValueError("bad kind")

    raw_seq = src.get("seq", data.get("seq", 0))
    if isinstance(raw_seq, bool):
        raise ValueError("bad seq")
    try:
        seq = int(raw_seq)
    except (TypeError, ValueError) as exc:
        raise ValueError("bad seq") from exc
    if seq < 0:
        raise ValueError("seq must be non-negative")

    raw_at = src.get("at", data.get("at"))
    if isinstance(raw_at, bool):
        at_ms = now_ms
    else:
        try:
            at_ms = int(raw_at) if raw_at is not None else now_ms
        except (TypeError, ValueError):
            at_ms = now_ms

    name = clamp_text(src.get("name") or data.get("name") or "", MAX_NAME_CHARS)
    text = clamp_text(src.get("text") or data.get("text") or "", MAX_TEXT_CHARS)
    if not text and not name:
        raise ValueError("event must include text or name")

    raw_eid = src.get("event_id") or data.get("event_id")
    event_id = (
        str(raw_eid).strip()
        if isinstance(raw_eid, str) and re.fullmatch(r"[A-Za-z0-9_.:-]{8,96}", raw_eid.strip())
        else uuid.uuid4().hex
    )

    return {
        "event_id": event_id,
        "device_id": device_id,
        "session": session,
        "kind": kind,
        "name": name,
        "seq": seq,
        "text": text,
        "at": at_ms,
        "received_at": now_ms,
    }


class VScreenWakeStore:
    """Bounded persistent ring of relayed Agent-VScreen wake events."""

    def __init__(self, store: Store, clock: Callable[[], float] = time.time, max_events: int = MAX_RING_EVENTS):
        self.store = store
        self.clock = clock
        self.max_events = max(1, int(max_events))

    @property
    def path(self) -> Path:
        return self.store.root / "vscreen" / "wake_events.json"

    def _load(self) -> List[dict]:
        raw = read_json(self.path, [])
        return [item for item in raw if isinstance(item, dict)] if isinstance(raw, list) else []

    def ingest(self, device_id: str, payload: dict) -> tuple[dict, bool]:
        """Validate, deduplicate, and append one wake event. Returns ``(event, is_new)``."""
        now_ms = int(self.clock() * 1000)
        event = _sanitize_event(device_id, payload, now_ms)
        with self.store._lock():
            ring = self._load()
            if event["seq"] > 0:
                for existing in ring:
                    if (
                        existing.get("device_id") == device_id
                        and existing.get("session") == event["session"]
                        and existing.get("seq") == event["seq"]
                    ):
                        return existing, False
            ring.append(event)
            if len(ring) > self.max_events:
                ring = ring[-self.max_events :]
            write_private(self.path, ring)
        return event, True

    def list_events(
        self,
        *,
        session: Optional[str] = None,
        since_seq: int = 0,
        limit: int = 50,
        consume: bool = False,
    ) -> List[dict]:
        """Return matching wake events (oldest first), optionally consuming them from the pending ring."""
        safe_limit = 50 if isinstance(limit, bool) else int(limit)
        safe_since = 0 if isinstance(since_seq, bool) else int(since_seq)
        cap = max(1, min(safe_limit, self.max_events))
        with self.store._lock():
            ring = self._load()
            matched: List[dict] = []
            kept: List[dict] = []
            for item in ring:
                sess_ok = not session or item.get("session") == session
                seq_ok = int(item.get("seq", 0)) > safe_since if safe_since > 0 else True
                if sess_ok and seq_ok:
                    matched.append(item)
                else:
                    kept.append(item)
            selected = matched[:cap]
            if consume and selected:
                # Keep overflow if cap clipped matched items.
                remaining = kept + matched[cap:]
                write_private(self.path, remaining[-self.max_events :])
            return selected

    def consume_events(self, events: List[dict]) -> int:
        """Remove previously peeked events from the ring atomically under lock by ``event_id``."""
        if not events:
            return 0
        target_ids = {
            e["event_id"]
            for e in events
            if isinstance(e, dict) and isinstance(e.get("event_id"), str) and e["event_id"]
        }
        fallback_counts: Counter = Counter(
            (e.get("device_id"), e.get("session"), e.get("seq"), e.get("received_at"), e.get("text"))
            for e in events
            if isinstance(e, dict) and not (isinstance(e.get("event_id"), str) and e.get("event_id"))
        )
        if not target_ids and not fallback_counts:
            return 0
        with self.store._lock():
            ring = self._load()
            remaining: List[dict] = []
            removed = 0
            for item in ring:
                eid = item.get("event_id")
                if isinstance(eid, str) and eid in target_ids:
                    target_ids.discard(eid)
                    removed += 1
                    continue
                sig = (
                    item.get("device_id"),
                    item.get("session"),
                    item.get("seq"),
                    item.get("received_at"),
                    item.get("text"),
                )
                if fallback_counts.get(sig, 0) > 0:
                    fallback_counts[sig] -= 1
                    removed += 1
                else:
                    remaining.append(item)
            if removed:
                write_private(self.path, remaining)
            return removed

    def count(self) -> int:
        return len(self._load())


def handle_vscreen_event(
    store: Store,
    phones: Phones,
    wake_store: VScreenWakeStore,
    raw_json: str,
    reply: Callable[..., str],
    ntfy: Optional[push.NtfyConfig] = None,
) -> str:
    """Handle ``/herald-push vscreen-event <json>`` with strict device-key authentication."""
    try:
        data = json.loads(raw_json.strip())
    except ValueError:
        return reply(ok=False, error="not JSON")
    if not isinstance(data, dict):
        return reply(ok=False, error="not an object")

    device_id, key = data.get("device_id"), data.get("key")
    if not isinstance(device_id, str) or not isinstance(key, str):
        return reply(ok=False, error="bad device_id or key")
    if not phones.verify(device_id, key):
        return reply(ok=False, error="unknown phone")

    try:
        event, is_new = wake_store.ingest(device_id, data)
    except ValueError as exc:
        return reply(ok=False, error=str(exc))

    pushed = False
    if is_new and bool(data.get("notify") or data.get("push")):
        push_id = phones.push_id_for(device_id) or device_id
        device = store.get(push_id)
        if device is not None:
            _, _, sig = store.identity()
            summary = f"[{event['name'] or event['kind']}] {event['text']}".strip()
            msg = push.message(
                "vscreen_wake",
                session=event["session"],
                kind=event["kind"],
                name=event["name"] or None,
                seq=event["seq"],
                text=push.clip(summary),
            )
            pushed = push.publish(device, msg, sig, ntfy=ntfy)

    return reply(ok=True, stored=is_new, pushed=pushed, event=event)
