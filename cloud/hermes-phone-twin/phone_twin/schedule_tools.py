"""Solum-style notification triage and human-confirmed schedule proposal tools.

Privacy & Safety Invariants:
- Read notifications != automatic calendar writes: ``phone_schedule_propose`` NEVER modifies the
  calendar directly; every proposal stays ``pending_confirmation`` until the user explicitly confirms
  or rejects it on the phone.
- Only notification captures explicitly permitted by the user (``user_permitted: true`` and strictly
  ``local_only: false`` / not set) are accepted at ``schedule intake``.
- Every inbound text field is clamped to 2000 characters and egress-redacted before storage.
"""

from __future__ import annotations

import json
import logging
import math
import re
import time
import uuid
from datetime import datetime, timezone
from typing import Any, Callable, Dict, List, Optional, Tuple

from . import push
from .hermes_compat import clamp_text, on_messaging_platform, trusted_or_cron_surface, wrap_no_cache_check
from .phone_bridge import Phones
from .store import DEVICE_ID_RE, Store

log = logging.getLogger(__name__)

TOOLSET = "phone_schedule"
MAX_FIELD_CHARS = 2000
MAX_CAPTURES = 200
MAX_PROPOSALS = 200
MAX_SNAPSHOT_EVENTS = 250
ALLOWED_KINDS = frozenset({"create", "reschedule", "cancel", "todo"})
ALLOWED_DECISIONS = frozenset({"approved", "rejected", "dismissed"})
FORBIDDEN_DIRECT_MUTATION_KEYS = frozenset({"auto_apply", "apply_immediately", "skip_confirmation", "confirmed", "force_write"})
_ISO_PREFIX_RE = re.compile(r"^\d{4}-\d{2}-\d{2}(?:[T ]\d{2}:\d{2}(?::\d{2})?(?:\.\d+)?(?:Z|[+-]\d{2}:?\d{2})?)?$")


def _is_strict_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _parse_iso(value: Any, field_name: str) -> Tuple[str, datetime]:
    if not isinstance(value, str):
        raise ValueError(f"{field_name} must be an ISO-8601 string")
    raw = value.strip()
    if not _ISO_PREFIX_RE.match(raw):
        raise ValueError(f"{field_name} must be a valid ISO-8601 date/time")
    normalized = raw[:-1] + "+00:00" if raw.endswith("Z") else raw
    try:
        parsed = datetime.fromisoformat(normalized)
    except ValueError as exc:
        raise ValueError(f"{field_name} is not a valid calendar date/time") from exc
    return raw, parsed


def _comparable_epoch(dt: datetime) -> float:
    """Convert aware or naive datetimes to UTC epoch seconds without host-TZ drift."""
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc).timestamp()
    return dt.timestamp()


def _sanitize_capture(device_id: str, item: dict, now_ts: int) -> dict:
    """Validate one inbound notification capture from the phone's Solum listener."""
    if not isinstance(item, dict):
        raise ValueError("capture entry must be an object")
    # Strict False check: rejects True, 1, "true", "1", 0, None, etc. (allows explicit False or omitted).
    if item.get("local_only", False) is not False:
        raise ValueError("local_only captures must never leave the device")
    if item.get("user_permitted") is not True:
        raise ValueError("capture rejected: explicit user_permitted=true required")

    capture_id = clamp_text(item.get("capture_id") or item.get("id") or uuid.uuid4().hex, 96, redact=False)
    app = clamp_text(item.get("app") or item.get("package") or "", 160)
    sender = clamp_text(item.get("sender") or item.get("channel") or "", 200)
    title = clamp_text(item.get("title") or "", MAX_FIELD_CHARS)
    body = clamp_text(item.get("body") or item.get("text") or "", MAX_FIELD_CHARS)
    if not title and not body:
        raise ValueError("capture must include title or body")

    raw_ts = item.get("posted_at", item.get("ts", now_ts))
    if isinstance(raw_ts, bool):
        posted_at = now_ts
    else:
        try:
            posted_at = int(raw_ts)
        except (TypeError, ValueError):
            posted_at = now_ts

    return {
        "capture_id": capture_id,
        "device_id": device_id,
        "app": app,
        "sender": sender,
        "title": title,
        "body": body,
        "urgent": bool(item.get("urgent", False)),
        "posted_at": posted_at,
        "received_at": now_ts,
        "triaged": False,
    }


def validate_proposal(args: dict, now_ts: int) -> dict:
    """Strictly validate a ``ScheduleProposal`` and enforce human-confirmation semantics."""
    if not isinstance(args, dict):
        raise ValueError("proposal arguments must be an object")
    forbidden = FORBIDDEN_DIRECT_MUTATION_KEYS.intersection(args.keys())
    if forbidden:
        raise ValueError(f"Direct unconfirmed calendar mutation is forbidden ({', '.join(sorted(forbidden))}).")

    kind = str(args.get("kind") or "").strip().lower()
    if kind not in ALLOWED_KINDS:
        raise ValueError(f"kind must be one of {sorted(ALLOWED_KINDS)}")

    title = clamp_text(args.get("title") or "", 200)
    if not title:
        raise ValueError("title is required")

    start_iso, start_dt = _parse_iso(args.get("start_iso"), "start_iso")
    end_iso: Optional[str] = None
    if args.get("end_iso") is not None and str(args.get("end_iso")).strip():
        end_iso, end_dt = _parse_iso(args.get("end_iso"), "end_iso")
        if (start_dt.tzinfo is None) != (end_dt.tzinfo is None):
            raise ValueError("start_iso and end_iso must both include or both omit a timezone offset")
        if _comparable_epoch(end_dt) < _comparable_epoch(start_dt):
            raise ValueError("end_iso must not precede start_iso")

    original_event_id: Optional[str] = None
    raw_orig = args.get("original_event_id")
    if raw_orig is not None and str(raw_orig).strip():
        original_event_id = clamp_text(raw_orig, 128, redact=False)
    if kind in ("reschedule", "cancel") and not original_event_id:
        raise ValueError(f"original_event_id is required for kind={kind}")

    raw_conf = args.get("confidence")
    if isinstance(raw_conf, bool) or not isinstance(raw_conf, (int, float)):
        raise ValueError("confidence must be a number between 0.0 and 1.0")
    confidence = float(raw_conf)
    if not math.isfinite(confidence) or not (0.0 <= confidence <= 1.0):
        raise ValueError("confidence must be between 0.0 and 1.0")

    reason = clamp_text(args.get("reason") or "", 500)
    if not reason:
        raise ValueError("reason is required")

    source_capture_id: Optional[str] = None
    raw_src = args.get("source_capture_id")
    if raw_src is not None and str(raw_src).strip():
        source_capture_id = clamp_text(raw_src, 96, redact=False)

    device_id: Optional[str] = None
    raw_dev = args.get("device_id")
    if raw_dev is not None and str(raw_dev).strip():
        cleaned_dev = str(raw_dev).strip()
        if not DEVICE_ID_RE.match(cleaned_dev):
            raise ValueError("bad device_id")
        device_id = cleaned_dev

    return {
        "proposal_id": uuid.uuid4().hex,
        "device_id": device_id,
        "kind": kind,
        "title": title,
        "start_iso": start_iso,
        "end_iso": end_iso,
        "original_event_id": original_event_id,
        "confidence": round(confidence, 3),
        "reason": reason,
        "source_capture_id": source_capture_id,
        "urgent": bool(args.get("urgent", False)),
        "status": "pending_confirmation",
        "requires_human_confirmation": True,
        "applied": False,
        "created_at": now_ts,
    }


def _aligned_interval(
    start_dt: datetime,
    end_dt: Optional[datetime],
    ref_tz: Any,
) -> Tuple[float, float]:
    """Align a datetime interval with ``ref_tz`` when naive, applying +1800s only if ``end_dt`` was omitted."""
    tz = start_dt.tzinfo or ref_tz or timezone.utc
    s_aligned = start_dt if start_dt.tzinfo is not None else start_dt.replace(tzinfo=tz)
    s_ep = s_aligned.timestamp()
    if end_dt is None:
        return s_ep, s_ep + 1800.0
    e_tz = end_dt.tzinfo or s_aligned.tzinfo or timezone.utc
    e_aligned = end_dt if end_dt.tzinfo is not None else end_dt.replace(tzinfo=e_tz)
    return s_ep, max(s_ep, e_aligned.timestamp())


def _bound_proposals(proposals: List[dict], max_items: int = MAX_PROPOSALS) -> List[dict]:
    """Prune oldest terminal proposals before evicting ``pending_confirmation`` items at ``max_items``."""
    if len(proposals) <= max_items:
        return proposals
    excess = len(proposals) - max_items
    kept: List[dict] = []
    for item in proposals:
        if excess > 0 and item.get("status") in ALLOWED_DECISIONS:
            excess -= 1
            continue
        kept.append(item)
    return kept[-max_items:] if len(kept) > max_items else kept


def _detect_conflicts(proposals: List[dict], snapshot_events: List[dict]) -> List[dict]:
    """Find time overlaps between pending proposals and upcoming calendar events (per device)."""
    parsed_events: List[Tuple[dict, datetime, Optional[datetime]]] = []
    for ev in snapshot_events:
        try:
            _, s_dt = _parse_iso(ev.get("start_iso") or ev.get("start"), "start")
            raw_end = ev.get("end_iso") or ev.get("end")
            has_end = raw_end is not None and bool(str(raw_end).strip())
            e_dt = _parse_iso(raw_end, "end")[1] if has_end else None
            parsed_events.append((ev, s_dt, e_dt))
        except ValueError:
            continue

    conflicts: List[dict] = []
    for prop in proposals:
        if prop.get("status") != "pending_confirmation" or prop.get("kind") not in ("create", "reschedule"):
            continue
        try:
            _, p_start = _parse_iso(prop.get("start_iso"), "start_iso")
            raw_p_end = prop.get("end_iso")
            has_p_end = raw_p_end is not None and bool(str(raw_p_end).strip())
            p_end = _parse_iso(raw_p_end, "end_iso")[1] if has_p_end else None
        except ValueError:
            continue
        p_dev = prop.get("device_id")
        for ev, e_start, e_end in parsed_events:
            e_dev = ev.get("device_id")
            if p_dev and e_dev and p_dev != e_dev:
                continue
            if ev.get("event_id") and ev.get("event_id") == prop.get("original_event_id"):
                continue
            shared_tz = p_start.tzinfo or e_start.tzinfo or (p_end.tzinfo if p_end else None) or (e_end.tzinfo if e_end else None)
            ps, pe = _aligned_interval(p_start, p_end, shared_tz)
            es, ee = _aligned_interval(e_start, e_end, shared_tz)
            overlaps = (ps < ee and es < pe) if (pe > ps and ee > es) else (es <= ps < ee or ps <= es < pe or ps == es)
            if overlaps:
                conflicts.append({
                    "proposal_id": prop["proposal_id"],
                    "proposal_title": prop["title"],
                    "device_id": p_dev or e_dev,
                    "event_id": ev.get("event_id"),
                    "event_title": ev.get("title"),
                    "event_start": ev.get("start_iso") or ev.get("start"),
                })
    return conflicts


def _normalize_snapshots_map(raw: dict) -> Dict[str, dict]:
    """Normalize partitioned or legacy flat snapshot storage into ``{device_id: snapshot_dict}``."""
    by_device: Dict[str, dict] = {}
    if isinstance(raw.get("by_device"), dict):
        for dev_id, entry in raw["by_device"].items():
            if isinstance(dev_id, str) and isinstance(entry, dict):
                by_device[dev_id] = entry
    elif isinstance(raw.get("events"), list):
        legacy_dev = str(raw.get("device_id") or "_default")
        by_device[legacy_dev] = {
            "device_id": legacy_dev,
            "updated_at": raw.get("updated_at"),
            "events": raw["events"],
        }
    return by_device


class ScheduleService:
    """Manages Solum notification captures, human-confirmed proposals, and per-device calendar snapshots."""

    def __init__(
        self,
        store: Store,
        ntfy: Optional[push.NtfyConfig] = None,
        clock: Callable[[], float] = time.time,
    ):
        self.store = store
        self.ntfy = ntfy
        self.clock = clock

    def intake_captures(self, device_id: str, items: List[dict]) -> Tuple[int, int]:
        """Accept explicitly permitted captures, skipping duplicates. Returns ``(added, rejected)``."""
        now_ts = int(self.clock())
        added = 0
        rejected = 0
        with self.store._lock():
            existing = self.store.load_captures()
            seen_ids = {c.get("capture_id") for c in existing}
            for raw in items[:100]:
                try:
                    clean = _sanitize_capture(device_id, raw, now_ts)
                except ValueError:
                    rejected += 1
                    continue
                if clean["capture_id"] in seen_ids:
                    continue
                existing.append(clean)
                seen_ids.add(clean["capture_id"])
                added += 1
            if len(existing) > MAX_CAPTURES:
                existing = existing[-MAX_CAPTURES:]
            self.store.save_captures(existing)
        return added, rejected

    def triage_pending(
        self,
        *,
        limit: int = 25,
        urgent_only: bool = False,
        mark_triaged_ids: Optional[List[str]] = None,
        device_id: Optional[str] = None,
    ) -> dict:
        if not _is_strict_int(limit):
            raise ValueError("limit must be an integer")
        cap = max(1, min(limit, 100))
        with self.store._lock():
            captures = self.store.load_captures()
            marked = 0
            if mark_triaged_ids:
                mark_set = {str(x) for x in mark_triaged_ids}
                for item in captures:
                    if item.get("capture_id") in mark_set and not item.get("triaged"):
                        if device_id and item.get("device_id") and item.get("device_id") != device_id:
                            continue
                        item["triaged"] = True
                        marked += 1
                if marked:
                    self.store.save_captures(captures)
            pending = [
                c
                for c in captures
                if not c.get("triaged")
                and (not urgent_only or bool(c.get("urgent")))
                and (not device_id or c.get("device_id") == device_id)
            ]
        return {"ok": True, "marked_triaged": marked, "pending_count": len(pending), "captures": pending[-cap:]}

    def create_proposal(self, args: dict) -> Tuple[dict, bool]:
        """Validate, queue for phone confirmation, and optionally push an urgent E2E ntfy alert."""
        proposal = validate_proposal(args, int(self.clock()))
        with self.store._lock():
            if proposal.get("source_capture_id"):
                captures = self.store.load_captures()
                changed = False
                for c in captures:
                    if c.get("capture_id") == proposal["source_capture_id"]:
                        if proposal["device_id"] is None and isinstance(c.get("device_id"), str):
                            proposal["device_id"] = c["device_id"]
                        if not c.get("triaged"):
                            c["triaged"] = True
                            changed = True
                if changed:
                    self.store.save_captures(captures)
            proposals = self.store.load_proposals()
            proposals.append(proposal)
            proposals = _bound_proposals(proposals, MAX_PROPOSALS)
            self.store.save_proposals(proposals)

        pushed = False
        if proposal["urgent"]:
            target_dev = proposal.get("device_id")
            if target_dev:
                one = self.store.get(target_dev)
                devices = [one] if one is not None else self.store.devices()
            else:
                devices = self.store.devices()
            if devices:
                _, _, sig = self.store.identity()
                payload = push.message(
                    "schedule_proposal",
                    proposal_id=proposal["proposal_id"],
                    kind=proposal["kind"],
                    title=proposal["title"],
                    start_iso=proposal["start_iso"],
                    end_iso=proposal["end_iso"],
                    confidence=proposal["confidence"],
                    text=push.clip(f"{proposal['title']} ({proposal['start_iso']}): {proposal['reason']}"),
                )
                for device in devices:
                    if push.publish(device, payload, sig, ntfy=self.ntfy):
                        pushed = True
        return proposal, pushed

    def update_snapshot(self, device_id: str, events: List[dict]) -> int:
        clean_events: List[dict] = []
        for item in events[:MAX_SNAPSHOT_EVENTS]:
            if not isinstance(item, dict):
                continue
            title = clamp_text(item.get("title") or "", 200)
            start = clamp_text(item.get("start_iso") or item.get("start") or "", 64, redact=False)
            end = clamp_text(item.get("end_iso") or item.get("end") or "", 64, redact=False)
            if not title or not start:
                continue
            clean_events.append({
                "device_id": device_id,
                "event_id": clamp_text(item.get("event_id") or item.get("id") or "", 96, redact=False) or None,
                "title": title,
                "start_iso": start,
                "end_iso": end or None,
                "location": clamp_text(item.get("location") or "", 200) or None,
            })
        now_ts = int(self.clock())
        with self.store._lock():
            existing = _normalize_snapshots_map(self.store.load_events_snapshot())
            existing[device_id] = {
                "device_id": device_id,
                "updated_at": now_ts,
                "events": clean_events,
            }
            self.store.save_events_snapshot({"by_device": existing, "updated_at": now_ts})
        return len(clean_events)

    def decide_proposal(
        self,
        proposal_id: str,
        decision: str,
        *,
        device_id: Optional[str] = None,
    ) -> Optional[dict]:
        clean_decision = str(decision or "").strip().lower()
        if clean_decision not in ALLOWED_DECISIONS:
            raise ValueError(f"decision must be one of {sorted(ALLOWED_DECISIONS)}")
        with self.store._lock():
            proposals = self.store.load_proposals()
            found: Optional[dict] = None
            for item in proposals:
                if item.get("proposal_id") == proposal_id:
                    owner = item.get("device_id")
                    if device_id and owner and owner != device_id:
                        return None
                    item["status"] = clean_decision
                    item["decided_at"] = int(self.clock())
                    if device_id and not owner:
                        item["decided_by"] = device_id
                    found = dict(item)
                    break
            if found is not None:
                self.store.save_proposals(proposals)
            return found

    def list_schedule(
        self,
        *,
        status: str = "pending_confirmation",
        include_snapshot: bool = True,
        device_id: Optional[str] = None,
    ) -> dict:
        with self.store._lock():
            proposals = self.store.load_proposals()
            raw_snapshot = self.store.load_events_snapshot() if include_snapshot else {}

        if status != "all":
            filtered = [p for p in proposals if p.get("status") == status]
        else:
            filtered = list(proposals)
        if device_id:
            filtered = [p for p in filtered if p.get("device_id") in (None, device_id)]

        events: List[dict] = []
        updated_at: Optional[int] = None
        if include_snapshot:
            by_device = _normalize_snapshots_map(raw_snapshot)
            if device_id:
                entry = by_device.get(device_id)
                if isinstance(entry, dict):
                    updated_at = entry.get("updated_at")
                    raw_ev = entry.get("events")
                    if isinstance(raw_ev, list):
                        events = [
                            (ev if ev.get("device_id") else {**ev, "device_id": device_id})
                            for ev in raw_ev
                            if isinstance(ev, dict)
                        ]
            else:
                ts_vals: List[int] = []
                for dev_key, entry in by_device.items():
                    if isinstance(entry.get("updated_at"), int) and not isinstance(entry.get("updated_at"), bool):
                        ts_vals.append(entry["updated_at"])
                    raw_ev = entry.get("events")
                    if isinstance(raw_ev, list):
                        for ev in raw_ev:
                            if isinstance(ev, dict):
                                events.append(ev if ev.get("device_id") else {**ev, "device_id": dev_key})
                updated_at = max(ts_vals) if ts_vals else None

        conflicts = _detect_conflicts(filtered, events)
        return {
            "ok": True,
            "proposals": filtered,
            "snapshot_updated_at": updated_at,
            "upcoming_events": events if include_snapshot else [],
            "conflicts": conflicts,
        }


def handle_schedule_command(
    phones: Phones,
    service: ScheduleService,
    raw: str,
    reply: Callable[..., str],
) -> str:
    """Handle ``/herald-push schedule intake|snapshot|proposals|decide <json>``."""
    parts = (raw or "").strip().split(None, 1)
    op = parts[0] if parts else ""
    rest = parts[1].strip() if len(parts) == 2 else ""
    try:
        data = json.loads(rest)
    except ValueError:
        return reply(ok=False, error="not JSON")
    if not isinstance(data, dict):
        return reply(ok=False, error="not an object")
    device_id, key = data.get("device_id"), data.get("key")
    if not isinstance(device_id, str) or not isinstance(key, str):
        return reply(ok=False, error="bad device_id or key")
    if not phones.verify(device_id, key):
        return reply(ok=False, error="unknown phone")

    if op == "intake":
        items = data.get("captures")
        if items is None and isinstance(data.get("capture"), dict):
            items = [data["capture"]]
        if not isinstance(items, list):
            return reply(ok=False, error="captures must be a list")
        added, rejected = service.intake_captures(device_id, items)
        return reply(ok=True, added=added, rejected=rejected)
    if op == "snapshot":
        events = data.get("events")
        if not isinstance(events, list):
            return reply(ok=False, error="events must be a list")
        count = service.update_snapshot(device_id, events)
        return reply(ok=True, count=count)
    if op == "proposals":
        status = str(data.get("status") or "pending_confirmation")
        sched = service.list_schedule(status=status, include_snapshot=False, device_id=device_id)
        return reply(ok=True, proposals=sched["proposals"])
    if op == "decide":
        proposal_id = str(data.get("proposal_id") or "")
        try:
            updated = service.decide_proposal(proposal_id, str(data.get("decision") or ""), device_id=device_id)
        except ValueError as exc:
            return reply(ok=False, error=str(exc))
        if updated is None:
            return reply(ok=False, error="unknown proposal_id")
        return reply(ok=True, proposal=updated)
    return reply(ok=False, error="usage: schedule intake|snapshot|proposals|decide <json>")


def _schema(name: str, description: str, properties: dict, required: Optional[List[str]] = None) -> dict:
    params: dict = {"type": "object", "properties": properties, "additionalProperties": False}
    if required:
        params["required"] = required
    return {"name": name, "description": description, "parameters": params}


SCHEDULE_SCHEMAS = {
    "phone_notifications_triage": _schema(
        "phone_notifications_triage",
        "Fetch user-permitted notification captures forwarded from the phone awaiting semantic triage, "
        "and optionally mark processed capture IDs as triaged.",
        {
            "limit": {"type": "integer", "minimum": 1, "maximum": 100},
            "urgent_only": {"type": "boolean"},
            "mark_triaged_ids": {"type": "array", "items": {"type": "string", "maxLength": 96}, "maxItems": 100},
            "device_id": {"type": "string", "maxLength": 64},
        },
    ),
    "phone_schedule_propose": _schema(
        "phone_schedule_propose",
        "Queue a strictly validated ScheduleProposal for explicit human confirmation on the user's phone. "
        "NEVER modifies the calendar silently. Urgent proposals also trigger an E2E ntfy alert.",
        {
            "kind": {"type": "string", "enum": ["create", "reschedule", "cancel", "todo"]},
            "title": {"type": "string", "minLength": 1, "maxLength": 200},
            "start_iso": {"type": "string", "description": "ISO-8601 start date/time, e.g. 2026-11-26T14:30:00+08:00."},
            "end_iso": {"type": "string", "description": "Optional ISO-8601 end date/time."},
            "original_event_id": {"type": "string", "maxLength": 128, "description": "Required for reschedule/cancel."},
            "confidence": {"type": "number", "minimum": 0.0, "maximum": 1.0},
            "reason": {"type": "string", "minLength": 1, "maxLength": 500},
            "source_capture_id": {"type": "string", "maxLength": 96},
            "device_id": {"type": "string", "maxLength": 64},
            "urgent": {"type": "boolean"},
        },
        ["kind", "title", "start_iso", "confidence", "reason"],
    ),
    "phone_schedule_list": _schema(
        "phone_schedule_list",
        "Inspect queued schedule proposals, synced upcoming phone calendar events, and detected overlaps.",
        {
            "status": {"type": "string", "enum": ["pending_confirmation", "approved", "rejected", "dismissed", "all"]},
            "include_snapshot": {"type": "boolean"},
            "device_id": {"type": "string", "maxLength": 64},
        },
    ),
}


def register_schedule_tools(ctx, service: ScheduleService) -> None:
    """Register the 3 Solum-style notification triage & schedule planning tools."""

    def _allowed_surface() -> bool:
        return trusted_or_cron_surface() and not on_messaging_platform()

    def _guard() -> Optional[str]:
        if not _allowed_surface():
            return json.dumps(
                {"ok": False, "error": "Schedule and notification triage tools are unavailable on untrusted or messaging platforms."},
                ensure_ascii=False,
            )
        return None

    check = wrap_no_cache_check(_allowed_surface)

    def handle_triage(args: dict, **_kwargs) -> str:
        if blocked := _guard():
            return blocked
        raw_limit = args.get("limit", 25)
        if not _is_strict_int(raw_limit):
            return json.dumps({"ok": False, "error": "limit must be an integer"}, ensure_ascii=False)
        dev = str(args.get("device_id") or "").strip() or None
        res = service.triage_pending(
            limit=raw_limit,
            urgent_only=bool(args.get("urgent_only", False)),
            mark_triaged_ids=args.get("mark_triaged_ids") if isinstance(args.get("mark_triaged_ids"), list) else None,
            device_id=dev,
        )
        return json.dumps(res, ensure_ascii=False)

    def handle_propose(args: dict, **_kwargs) -> str:
        if blocked := _guard():
            return blocked
        try:
            proposal, pushed = service.create_proposal(args if isinstance(args, dict) else {})
        except ValueError as exc:
            return json.dumps({"ok": False, "error": str(exc)}, ensure_ascii=False)
        return json.dumps({"ok": True, "proposal": proposal, "urgent_push_sent": pushed}, ensure_ascii=False)

    def handle_list(args: dict, **_kwargs) -> str:
        if blocked := _guard():
            return blocked
        status = str(args.get("status") or "pending_confirmation")
        include_snapshot = bool(args.get("include_snapshot", True))
        dev = str(args.get("device_id") or "").strip() or None
        return json.dumps(
            service.list_schedule(status=status, include_snapshot=include_snapshot, device_id=dev),
            ensure_ascii=False,
        )

    ctx.register_tool(name="phone_notifications_triage", toolset=TOOLSET, schema=SCHEDULE_SCHEMAS["phone_notifications_triage"], handler=handle_triage, check_fn=check, emoji="📥")
    ctx.register_tool(name="phone_schedule_propose", toolset=TOOLSET, schema=SCHEDULE_SCHEMAS["phone_schedule_propose"], handler=handle_propose, check_fn=check, emoji="🗓️")
    ctx.register_tool(name="phone_schedule_list", toolset=TOOLSET, schema=SCHEDULE_SCHEMAS["phone_schedule_list"], handler=handle_list, check_fn=check, emoji="📋")
