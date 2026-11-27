"""Cron runs for the paired phone Inbox: follow preferences, output parsing, and session attribution.

Upstream attribution: Giton22/hermes-herald-push (MIT License).
"""

from __future__ import annotations

import json
import logging
import os
import re
import sqlite3
import time
from bisect import bisect_right
from dataclasses import dataclass, replace
from datetime import datetime, tzinfo
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Tuple
from zoneinfo import ZoneInfo

from .hermes_compat import safe_yaml_load
from .store import DEVICE_ID_RE, Store, write_private

log = logging.getLogger(__name__)

JOB_ID_RE = re.compile(r"^(?!\.{1,2}$)[A-Za-z0-9_.-]{1,64}$")
RUN_RE = re.compile(r"^\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2}$")
PROFILE_RE = re.compile(r"^(?!\.{1,2}$)[A-Za-z0-9_.-]{1,64}$")
MODES = ("notify", "quiet")
JOB_MODES = MODES + ("off",)
MAX_JOBS = 200
STALE_SECONDS = 30 * 60
SETTLE_SECONDS = 2.0
MAX_READ = 256 * 1024
MAX_LABEL = 64
LIST_TEXT = 600
MAX_TEXT = 48 * 1024
MAX_LIST = 100
MAX_SCAN = 2000

SESSION_END_WINDOW = 60.0
OPEN_SECONDS = 10 * 60.0
ORPHAN_REAP = "orphan_reap"
ORPHANED_COMPRESSION = "orphaned_compression"
SESSION_STAMP_RE = re.compile(r"^\d{8}_\d{6}$")
SESSION_SLACK = 2.0
CRON_PRINCIPAL = "cron-owner"
CRON_REQUEST_PREFIX = "cron:"

OK = "ok"
FAILED = "failed"


@dataclass(frozen=True)
class Follow:
    jobs: Dict[str, str]
    failures: bool = False
    default: str = "off"

    def mode(self, job_id: str) -> str:
        return self.jobs.get(job_id, self.default)

    def follows(self, job_id: str) -> bool:
        return self.mode(job_id) != "off"

    def wants(self, job_id: str, status: str) -> Optional[bool]:
        mode = self.mode(job_id)
        if status == FAILED and self.failures:
            return True
        if mode == "off":
            return None
        return mode == "notify"

    @staticmethod
    def parse(data: object) -> "Follow":
        if not isinstance(data, dict):
            raise ValueError("follow must be an object")
        jobs = data.get("jobs", {})
        if not isinstance(jobs, dict) or len(jobs) > MAX_JOBS:
            raise ValueError(f"jobs must be an object of at most {MAX_JOBS} jobs")
        default = data.get("default", "off")
        if default not in JOB_MODES:
            raise ValueError("default must be notify, quiet or off")
        clean: Dict[str, str] = {}
        for job_id, mode in jobs.items():
            if not isinstance(job_id, str) or not JOB_ID_RE.match(job_id):
                raise ValueError("bad job id")
            if mode not in JOB_MODES:
                raise ValueError("mode must be notify, quiet or off")
            if mode != default:
                clean[job_id] = mode
        failures = data.get("failures", False)
        if not isinstance(failures, bool):
            raise ValueError("failures must be true or false")
        return Follow(clean, failures, default)

    def to_json(self) -> dict:
        return {"jobs": self.jobs, "failures": self.failures, "default": self.default}


class Follows:
    """Every phone's Follow preferences in ``cron.json`` beside ``devices.json``."""

    def __init__(self, store: Store):
        self.store = store

    @property
    def path(self) -> Path:
        return self.store.root / "cron.json"

    def all(self) -> Dict[str, Follow]:
        try:
            raw = json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return {}
        out: Dict[str, Follow] = {}
        for device_id, entry in (raw.items() if isinstance(raw, dict) else ()):
            try:
                out[device_id] = Follow.parse(entry)
            except ValueError:
                continue
        return out

    def get(self, device_id: str) -> Follow:
        return self.all().get(device_id, Follow({}))

    def set(self, device_id: str, follow: Follow) -> None:
        if not DEVICE_ID_RE.match(device_id):
            raise ValueError("bad device_id")
        if self.store.get(device_id) is None:
            raise ValueError("not registered")
        with self.store._lock():
            data = {k: v.to_json() for k, v in self.all().items() if self.store.get(k) is not None}
            data[device_id] = follow.to_json()
            write_private(self.path, data)


@dataclass(frozen=True)
class Run:
    profile: str
    job_id: str
    run: str
    name: str
    status: str
    text: str
    at: float
    session: Optional[str] = None


_HEADER = re.compile(r"^# Cron Job: (.+)$", re.M)
_STATUS = re.compile(r"^\*\*Status:\*\* (.+)$", re.M)
_MODE = re.compile(r"^\*\*Mode:\*\* (.+)$", re.M)
_FAILED_TAG = re.compile(r"\s*\(FAILED\)$")
_PROMPT_HEADING = "## Prompt\n\n"
_PROMPT_FRAME = re.compile(r"^\*\*Prompt Characters:\*\* (\d+)\n## Prompt\n\n", re.M)
_RESPONSE_FRAME = re.compile(r"\*\*Response Characters:\*\* (\d+)\n## Response\n\n")
FAILURE_MARKER = "[CRON_FAILURE]"
NO_RESPONSE = "(No response generated)"
_ANSI = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]")


def _response(doc: str) -> Optional[str]:
    prompt = _PROMPT_FRAME.search(doc)
    if prompt and doc.find(_PROMPT_HEADING) == prompt.end() - len(_PROMPT_HEADING):
        frame = _RESPONSE_FRAME.match(doc, prompt.end() + int(prompt.group(1)) + 2)
        return doc[frame.end() : frame.end() + int(frame.group(1))] if frame else None
    _, heading, reply = doc.rpartition("\n## Response\n")
    return (reply[1:] if reply.startswith("\n") else reply) if heading else None


def is_cron_silence(text: str) -> bool:
    try:
        from gateway.response_filters import is_autonomous_silence_response
        return is_autonomous_silence_response(text)
    except ImportError:
        pass
    from .watcher import _SILENCE, is_silence

    stripped = text.strip()
    lines = [line for line in stripped.splitlines() if line.strip()]
    bracketed = tuple(m for m in _SILENCE if m.startswith("["))
    return bool(stripped) and (
        stripped.upper().startswith(bracketed)
        or any(is_silence(c) for c in (stripped, lines[0], lines[-1]))
    )


def parse_run(doc: str) -> Optional[Tuple[str, str, str]]:
    name_match = _HEADER.search(doc)
    title = name_match.group(1).strip() if name_match else ""
    failed = bool(_FAILED_TAG.search(title))
    name = _FAILED_TAG.sub("", title)[:MAX_LABEL]
    header = re.split(r"\n## Prompt\n|\n---\n", doc, maxsplit=1)[0]
    status_match = _STATUS.search(header)
    status_line = status_match.group(1).strip().lower() if status_match else ""
    mode_match = _MODE.search(header)
    script = bool(mode_match and "no_agent" in mode_match.group(1))
    if status_line.startswith("silent"):
        return None
    if failed:
        _, heading, error = doc.rpartition("\n## Error\n")
        return name, FAILED, (error.strip().strip("`").strip() if heading else "") or "The run failed."
    if status_line.startswith(("blocked", "monitor source failed")):
        reason = doc[status_match.end() :].strip() if status_match else ""
        return name, FAILED, reason or "The run didn't run."
    response = _response(doc)
    if response is not None:
        lines = response.splitlines()
        if lines and lines[0].rstrip() == FAILURE_MARKER:
            return name, FAILED, "\n".join(lines[1:]).strip() or "The agent reported the run failed."
        response = response.strip()
        if response == NO_RESPONSE:
            return name, FAILED, "The agent gave no response."
        if not response or is_cron_silence(response):
            return None
        return name, OK, response
    if script:
        if status_line.startswith("script failed"):
            reason = doc[status_match.end() :].strip() if status_match else ""
            return name, FAILED, reason or "The script failed."
        body = doc.split("\n---\n", 1)[1] if "\n---\n" in doc else ""
        body = body.rsplit("\n---", 1)[0].strip() if body.rstrip().endswith("---") else body.strip()
        if not body or is_cron_silence(body):
            return None
        return name, OK, body
    tail = doc[name_match.end() :].strip() if name_match else doc.strip()
    if tail.startswith("Error:"):
        return name, FAILED, tail[len("Error:") :].strip() or "The run failed."
    return None


def output_dirs(homes: Iterable[Tuple[str, Path]]) -> Iterable[Tuple[str, str, Path]]:
    for profile, home in homes:
        root = home / "cron" / "output"
        if not PROFILE_RE.match(profile) or not root.is_dir():
            continue
        try:
            entries = sorted(root.iterdir())
        except OSError:
            continue
        for folder in entries:
            if folder.is_dir() and JOB_ID_RE.match(folder.name):
                yield profile, folder.name, folder


def runs_after(folder: Path, after: str) -> List[Path]:
    try:
        files = [p for p in folder.iterdir() if p.suffix == ".md" and RUN_RE.match(p.stem) and p.stem > after]
    except OSError:
        return []
    return sorted(files, key=lambda p: p.stem)


def newest_run(folder: Path) -> str:
    runs = runs_after(folder, "")
    return runs[-1].stem if runs else ""


def zone_of(profile: str, home: Path) -> Optional[tzinfo]:
    name = ""
    cfg_path = home / "config.yaml"
    if cfg_path.is_file():
        try:
            data = safe_yaml_load(cfg_path.read_text(encoding="utf-8")) or {}
            value = data.get("timezone") if isinstance(data, dict) else None
            name = value.strip() if isinstance(value, str) else ""
        except Exception as exc:
            log.debug("phone-twin: couldn't read timezone for %s: %s", profile, type(exc).__name__)
    if not name and profile == "default":
        name = os.getenv("HERMES_TIMEZONE", "").strip()
    if not name:
        return None
    try:
        return ZoneInfo(name)
    except Exception as exc:
        log.debug("phone-twin: invalid timezone %r: %s", name, type(exc).__name__)
        return None


def run_time(run: str, zone: Optional[tzinfo] = None, fold: int = 0) -> float:
    started = datetime.strptime(run, "%Y-%m-%d_%H-%M-%S").replace(tzinfo=zone, fold=fold)
    return started.timestamp()


def run_times(run: str, zone: Optional[tzinfo] = None) -> Tuple[float, ...]:
    first, second = run_time(run, zone), run_time(run, zone, fold=1)
    return (first,) if first == second else (first, second)


def read_run(profile: str, job_id: str, path: Path, zone: Optional[tzinfo] = None) -> Optional[Run]:
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as fh:
            doc = fh.read(MAX_READ)
        at = run_time(path.stem, zone)
    except (OSError, ValueError):
        return None
    parsed = parse_run(doc)
    if parsed is None:
        return None
    name, status, text = parsed
    return Run(profile, job_id, path.stem, name or job_id, status, _ANSI.sub("", text), at)


def _job_sessions(conn: sqlite3.Connection, job_id: str) -> List[Tuple[float, Optional[float], str, str]]:
    prefix = f"cron_{job_id}_"
    rows = conn.execute(
        "SELECT id, started_at, ended_at, end_reason FROM sessions WHERE source = 'cron' AND substr(id, 1, ?) = ?",
        (len(prefix), prefix),
    ).fetchall()
    found = [
        (float(started), None if ended is None else float(ended), sid, reason or "")
        for sid, started, ended, reason in rows
        if started is not None and SESSION_STAMP_RE.match(sid[len(prefix) :])
    ]
    if conn.execute("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'session_admissions'").fetchone():
        request = f"{CRON_REQUEST_PREFIX}{job_id}:"
        admitted = conn.execute(
            "SELECT DISTINCT s.id, s.started_at, s.ended_at, s.end_reason FROM session_admissions a"
            " JOIN sessions s ON s.id = a.target_session_id"
            f" WHERE a.principal_id = '{CRON_PRINCIPAL}' AND a.request_id >= ? AND a.request_id < ?"
            " AND length(a.request_id) > ? AND instr(substr(a.request_id, ? + 1), ':') = 0"
            " AND s.ended_at IS NOT NULL",
            (request, request[:-1] + chr(ord(request[-1]) + 1), len(request), len(request)),
        ).fetchall()
        found += [
            (float(started), None if ended is None else float(ended), sid, reason or "")
            for sid, started, ended, reason in admitted
            if started is not None
        ]
    return sorted(set(found))


def _epoch(value: Optional[float]) -> float:
    try:
        return float(value) if value is not None else 0.0
    except (TypeError, ValueError):
        return 0.0


def _continues(source: Optional[str], model_config: Optional[str]) -> bool:
    if source == "tool":
        return False
    try:
        marks = json.loads(model_config) if model_config else {}
    except ValueError:
        marks = {}
    return not isinstance(marks, dict) or all(
        marks.get(mark) is None for mark in ("_branched_from", "_delegate_from", "_reset_from")
    )


def _is_lock_error(exc: BaseException) -> bool:
    msg = str(exc).lower()
    return "locked" in msg or "busy" in msg or type(exc).__name__ == "StoreContention"


def _compression_tip_sql(conn: sqlite3.Connection, session_id: str) -> str:
    columns = {row[1] for row in conn.execute("PRAGMA table_info(sessions)")}
    if "parent_session_id" not in columns or "end_reason" not in columns:
        return session_id
    src_col = "source" if "source" in columns else "NULL"
    config = "model_config" if "model_config" in columns else "NULL"
    ended_col = "ended_at" if "ended_at" in columns else "NULL"
    started_col = "started_at" if "started_at" in columns else "NULL"
    active = "last_activity_at" if "last_activity_at" in columns else "NULL"
    said = (
        "(SELECT MAX(timestamp) FROM messages WHERE session_id = sessions.id)"
        if conn.execute("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'messages'").fetchone()
        else "NULL"
    )
    seen = {session_id}
    while True:
        row = conn.execute("SELECT end_reason FROM sessions WHERE id = ?", (session_id,)).fetchone()
        if not row or row[0] != "compression":
            return session_id
        children = conn.execute(
            f"SELECT id, {src_col}, {config}, end_reason, {ended_col}, {started_col}, {active}, {said} FROM sessions"
            " WHERE parent_session_id = ?",
            (session_id,),
        ).fetchall()
        live = [c for c in children if c[0] not in seen and _continues(c[1], c[2])]
        if not live:
            return session_id
        live.sort(key=lambda c: c[0], reverse=True)
        session_id = min(
            live,
            key=lambda c: (
                0 if c[3] == "compression" else 1 if c[4] is None else 2,
                -(max(_epoch(c[6]), _epoch(c[7])) or _epoch(c[5])),
                -_epoch(c[5]),
            ),
        )[0]
        seen.add(session_id)


def _compression_tip(home: Path, conn: sqlite3.Connection, session_id: str) -> str:
    db_path = home / "state.db"
    try:
        from persistence_assembly import open_persistence_reader, profile_scope

        scope = profile_scope(home=home)
        with open_persistence_reader(scope.profile_dir if (scope.profile_dir / "state.db").is_file() else db_path) as store:
            return str(store.lineage.tip(session_id) or session_id)
    except ImportError:
        pass
    except Exception as exc:
        if _is_lock_error(exc):
            raise
        log.debug("phone-twin: persistence_assembly fallback for compression tip: %s", type(exc).__name__)
    try:
        from hermes_state import SessionDB

        if hasattr(SessionDB, "get_compression_tip"):
            db = SessionDB(db_path=db_path, read_only=True)
            try:
                fn = getattr(db, "get_compression_tip", None)
                if callable(fn):
                    return fn(session_id) or session_id
            finally:
                db.close()
    except ImportError:
        pass
    except Exception as exc:
        if _is_lock_error(exc):
            raise
        log.debug("phone-twin: SessionDB fallback for compression tip: %s", type(exc).__name__)
    return _compression_tip_sql(conn, session_id)


def _ended_with(at: float, ended: Optional[float], reason: str, now: float) -> bool:
    if reason.endswith(ORPHAN_REAP) or reason == ORPHANED_COMPRESSION:
        return False
    if ended is None:
        return now - at <= OPEN_SECONDS
    return abs(ended - at) <= SESSION_END_WINDOW


def run_sessions(
    home: Path,
    job_id: str,
    runs: Iterable[str],
    zone: Optional[tzinfo] = None,
    now: Optional[float] = None,
) -> Dict[str, str]:
    db_path = home / "state.db"
    if not db_path.is_file():
        return {}
    now = time.time() if now is None else now
    found: Dict[str, str] = {}
    try:
        conn = sqlite3.connect(f"file:{db_path.as_posix()}?mode=ro", uri=True, timeout=2.0)
        try:
            sessions = _job_sessions(conn, job_id)
            starts = [s[0] for s in sessions]
            previous: Optional[float] = None
            claimed = set()
            for run in sorted(runs):
                times = run_times(run, zone)
                after, previous = previous, times[0]
                for at in times:
                    latest = bisect_right(starts, at + SESSION_SLACK) - 1
                    if latest < 0 or (after is not None and starts[latest] <= after):
                        continue
                    _, ended, session_id, reason = sessions[latest]
                    if reason == "compression":
                        session_id = _compression_tip(home, conn, session_id)
                        row = conn.execute(
                            "SELECT ended_at, end_reason FROM sessions WHERE id = ?",
                            (session_id,),
                        ).fetchone()
                        ended, reason = (row[0], row[1] or "") if row else (None, "")
                    if session_id not in claimed and _ended_with(at, ended, reason, now):
                        found[run] = session_id
                        claimed.add(session_id)
                        break
        finally:
            conn.close()
    except (sqlite3.Error, ValueError):
        return found
    return found


def with_sessions(runs: List[Run], home: Path, folder: Path, zone: Optional[tzinfo] = None) -> List[Run]:
    if not runs:
        return runs
    sessions = run_sessions(home, runs[0].job_id, (p.stem for p in runs_after(folder, "")), zone)
    return [replace(run, session=sessions.get(run.run)) for run in runs]


class CronWatcher:
    def __init__(self, now=time.time):
        self.now = now
        self._polled = False

    def poll(self, homes: Iterable[Tuple[str, Path]], marks: Dict[str, str]) -> Tuple[List[Run], bool]:
        found: List[Run] = []
        changed = False
        baseline = not self._polled and not marks
        self._polled = True
        homes = list(homes)
        for profile, job_id, folder in output_dirs(homes):
            key = f"cron:{profile}:{job_id}"
            home = folder.parent.parent.parent
            zone: Optional[tzinfo] = None
            new: List[Run] = []
            if key not in marks:
                marks[key] = newest_run(folder) if baseline else ""
                changed = True
                if baseline:
                    continue
            for path in runs_after(folder, marks[key]):
                try:
                    age = self.now() - path.stat().st_mtime
                except OSError:
                    continue
                if age < SETTLE_SECONDS:
                    break
                marks[key] = path.stem
                changed = True
                if age > STALE_SECONDS:
                    continue
                zone = zone or zone_of(profile, home)
                run = read_run(profile, job_id, path, zone)
                if run is not None:
                    new.append(run)
            found.extend(with_sessions(new, home, folder, zone))
        outputs = {profile: home / "cron" / "output" for profile, home in homes}
        for key in list(marks):
            parts = key.split(":", 2)
            root = outputs.get(parts[1]) if len(parts) == 3 and JOB_ID_RE.match(parts[2]) else None
            if root is not None and root.is_dir() and not (root / parts[2]).exists():
                del marks[key]
                changed = True
        return found, changed


def _clip(text: str, limit: int) -> str:
    return text if len(text) <= limit else text[: limit - 1].rstrip() + "…"


def as_item(run: Run, limit: int) -> dict:
    return {
        "bot": run.profile,
        "job": run.job_id,
        "run": run.run,
        "label": run.name,
        "status": run.status,
        "at": int(run.at),
        "text": _clip(run.text, limit),
        "session": run.session or None,
    }


def inbox(homes: Iterable[Tuple[str, Path]], follow: Follow, limit: int = 50, before: float = 0) -> List[dict]:
    if isinstance(limit, bool) or isinstance(before, bool):
        raise ValueError("limit and before must be numeric")
    limit = max(1, min(int(limit), MAX_LIST))
    candidates: List[Tuple[float, str, str, bool, Path, Optional[tzinfo]]] = []
    zones: Dict[str, Optional[tzinfo]] = {}
    folders: Dict[Tuple[str, str], Path] = {}
    for profile, job_id, folder in output_dirs(homes):
        followed = follow.follows(job_id)
        if not followed and not follow.failures:
            continue
        if profile not in zones:
            zones[profile] = zone_of(profile, folder.parent.parent.parent)
        folders[(profile, job_id)] = folder
        for path in runs_after(folder, ""):
            try:
                at = run_time(path.stem, zones[profile])
            except ValueError:
                continue
            if not before or at < before:
                candidates.append((at, profile, job_id, followed, path, zones[profile]))
    candidates.sort(key=lambda c: c[0], reverse=True)
    found: List[Run] = []
    for at, profile, job_id, followed, path, zone in candidates[:MAX_SCAN]:
        if len(found) >= limit and int(found[-1].at) != int(at):
            break
        run = read_run(profile, job_id, path, zone)
        if run is not None and (followed or run.status == FAILED):
            found.append(run)
    sessions: Dict[Tuple[str, str], Dict[str, str]] = {}
    for run in found:
        key = (run.profile, run.job_id)
        if key not in sessions:
            folder = folders[key]
            sessions[key] = run_sessions(
                folder.parent.parent.parent,
                run.job_id,
                (p.stem for p in runs_after(folder, "")),
                zones[run.profile],
            )
    return [
        as_item(replace(run, session=sessions[(run.profile, run.job_id)].get(run.run)), LIST_TEXT)
        for run in found
    ]


def read(homes: Iterable[Tuple[str, Path]], profile: str, job_id: str, run: str) -> Optional[dict]:
    if not (PROFILE_RE.match(profile) and JOB_ID_RE.match(job_id) and RUN_RE.match(run)):
        return None
    for name, home in homes:
        if name != profile:
            continue
        output_root = (home / "cron" / "output").resolve()
        path = home / "cron" / "output" / job_id / f"{run}.md"
        try:
            resolved = path.resolve()
        except OSError:
            return None
        if not resolved.is_relative_to(output_root):
            return None
        zone = zone_of(profile, home)
        found = read_run(profile, job_id, resolved, zone) if resolved.is_file() else None
        if found is None:
            return None
        item = as_item(with_sessions([found], home, resolved.parent, zone)[0], MAX_TEXT)
        if len(found.text) > MAX_TEXT:
            item["truncated"] = True
        return item
    return None
