"""Watches every bot's Bot Chat and cron runs and pushes new replies over E2E ntfy.

Upstream attribution: Giton22/hermes-herald-push (MIT License).
"""

from __future__ import annotations

import json
import logging
import os
import re
import sqlite3
import sys
import threading
import time
from pathlib import Path
from typing import Callable, Dict, Iterable, List, Optional, Tuple

import httpx

from . import cron, push
from .hermes_compat import safe_yaml_load
from .store import Store

log = logging.getLogger(__name__)

PLUGIN_NAMES = ("phone-twin", "herald-push")
BOT_CHAT_TITLE = "Bot Chat"
POLL_SECONDS = 3.0
STALE_SECONDS = 15 * 60
MAX_PER_POLL = 4
MARKS_SAVE_SECONDS = 30
_PROFILE_NAME_RE = re.compile(r"^(?!\.{1,2}$)[A-Za-z0-9_.-]{1,64}$")
_SILENCE = {"[SILENT]", "SILENT", "NO_REPLY", "NO REPLY", "[静默]", "静默", "[沉默]", "沉默"}
_LONG_LIVED_MODULES = ("tui_gateway.server", "gateway.run")


def is_long_lived_process(argv: Optional[List[str]] = None, modules: Optional[Dict[str, object]] = None) -> bool:
    """True inside the dashboard or messaging gateway; False for one-shot chat/CLI/cron commands."""
    args = [a.lower() for a in (argv if argv is not None else sys.argv)]
    if "-q" in args or "chat" in args:
        return False
    loaded = sys.modules if modules is None else modules
    if any(name in loaded for name in _LONG_LIVED_MODULES):
        return True
    return "dashboard" in args or "serve" in args or ("gateway" in args and "run" in args)


def profile_enabled(home: Path) -> bool:
    """Per-profile 'Send notifications' switch (checks both ``phone-twin`` and legacy ``herald-push``)."""
    cfg_path = home / "config.yaml"
    if not cfg_path.is_file():
        return True
    try:
        data = safe_yaml_load(cfg_path.read_text(encoding="utf-8")) or {}
        entries = ((data.get("plugins") or {}).get("entries") or {}) if isinstance(data, dict) else {}
        for name in PLUGIN_NAMES:
            for key, entry in entries.items():
                if str(key).rsplit("/", 1)[-1] == name and isinstance(entry, dict):
                    return (entry.get("settings") or {}).get("enabled") is not False
    except Exception as exc:
        log.debug("phone-twin: profile_enabled fallback for %s: %s", home.name, type(exc).__name__)
    return True


def is_silence(text: str) -> bool:
    stripped = text.strip()
    if not stripped or len(stripped) > 64:
        return False
    normal = lambda s: re.sub(r"\s+", " ", s.upper()).strip()  # noqa: E731
    if normal(stripped) in _SILENCE:
        return True
    trimmed = stripped.strip(
        "".join(ch for ch in set(stripped) if not ch.isalnum() and not ch.isspace() and ch not in "[]_")
    )
    return bool(trimmed) and normal(trimmed) in _SILENCE


def plain_text(content: Optional[str]) -> str:
    if not content:
        return ""
    stripped = content.strip()
    if stripped.startswith("[") and stripped.endswith("]"):
        try:
            parts = json.loads(stripped)
        except ValueError:
            return stripped
        if isinstance(parts, list):
            return "\n".join(
                str(p.get("text", "")) for p in parts if isinstance(p, dict) and p.get("type") == "text"
            ).strip()
    return stripped


def profile_homes(root: Path) -> Iterable[Tuple[str, Path]]:
    yield "default", root
    profiles = root / "profiles"
    if profiles.is_dir():
        for home in sorted(profiles.iterdir()):
            if home.is_dir() and _PROFILE_NAME_RE.match(home.name):
                yield home.name, home


def bot_chat_tip(home: Path) -> Optional[str]:
    db_path = home / "state.db"
    if not db_path.is_file():
        return None
    resolved_id: Optional[str] = None
    try:
        from persistence_assembly import open_persistence_reader, profile_scope

        scope = profile_scope(home=home)
        target = scope.profile_dir if (scope.profile_dir / "state.db").is_file() else db_path
        with open_persistence_reader(target) as store:
            sid = store.sessions.resolve_by_title(BOT_CHAT_TITLE)
            if not sid:
                return None
            return str(store.lineage.tip(sid) or sid)
    except ImportError:
        pass
    except Exception as exc:
        if cron._is_lock_error(exc):
            raise
        log.debug("phone-twin: persistence_assembly fallback for bot_chat_tip: %s", type(exc).__name__)

    try:
        from hermes_state import SessionDB

        if hasattr(SessionDB, "resolve_session_by_title") or hasattr(SessionDB, "get_session_by_title"):
            db = SessionDB(db_path=db_path, read_only=True)
            try:
                resolve_fn = getattr(db, "resolve_session_by_title", None) or getattr(db, "get_session_by_title", None)
                if callable(resolve_fn):
                    found = resolve_fn(BOT_CHAT_TITLE)
                    resolved_id = (
                        found.get("id")
                        if isinstance(found, dict)
                        else (str(found) if isinstance(found, str) and found else None)
                    )
                    if not resolved_id:
                        return None
                    tip_fn = getattr(db, "get_compression_tip", None)
                    if callable(tip_fn):
                        return tip_fn(resolved_id) or resolved_id
            finally:
                db.close()
    except ImportError:
        pass
    except Exception as exc:
        if cron._is_lock_error(exc):
            raise
        log.debug("phone-twin: SessionDB fallback for bot_chat_tip: %s", type(exc).__name__)

    uri = f"file:{db_path.as_posix()}?mode=ro"
    conn = sqlite3.connect(uri, uri=True, timeout=2.0)
    try:
        if not resolved_id:
            if not conn.execute("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'sessions'").fetchone():
                return None
            cols = {row[1] for row in conn.execute("PRAGMA table_info(sessions)")}
            if "id" not in cols or "title" not in cols:
                return None
            where = ["title = ?"]
            if "archived" in cols:
                if "auto_archived" in cols:
                    where.append("(COALESCE(archived, 0) = 0 OR COALESCE(auto_archived, 0) != 0)")
                else:
                    where.append("COALESCE(archived, 0) = 0")
            order = "started_at DESC, id DESC" if "started_at" in cols else "rowid DESC"
            row = conn.execute(
                f"SELECT id FROM sessions WHERE {' AND '.join(where)} ORDER BY {order} LIMIT 1",
                (BOT_CHAT_TITLE,),
            ).fetchone()
            if not row or not row[0]:
                return None
            resolved_id = str(row[0])
        return cron._compression_tip_sql(conn, resolved_id)
    finally:
        conn.close()


def bot_label(home: Path, profile: str) -> str:
    prof_path = home / "profile.yaml"
    if not prof_path.is_file():
        return profile
    try:
        data = safe_yaml_load(prof_path.read_text(encoding="utf-8")) or {}
        meta = ((data.get("ui_meta") or {}).get("hermes-bots") or {}) if isinstance(data, dict) else {}
        title = meta.get("title") if isinstance(meta, dict) else None
        if isinstance(title, str) and title.strip():
            return title.strip()[:64]
    except Exception as exc:
        log.debug("phone-twin: bot_label fallback for %s: %s", profile, type(exc).__name__)
    return profile


def new_replies(home: Path, session_id: str, after_id: int) -> Tuple[int, List[Tuple[int, float, str]]]:
    uri = f"file:{(home / 'state.db').as_posix()}?mode=ro"
    conn = sqlite3.connect(uri, uri=True, timeout=2.0)
    try:
        columns = {row[1] for row in conn.execute("PRAGMA table_info(messages)")}
        carried = " + ".join(c for c in ("_compressed_summary", "compacted") if c in columns) or "0"
        rows = conn.execute(
            f"SELECT id, role, content, tool_calls, active, display_kind, timestamp, ({carried}) FROM messages "
            "WHERE session_id = ? AND id > ? ORDER BY id LIMIT 200",
            (session_id, after_id),
        ).fetchall()
    finally:
        conn.close()
    newest = after_id
    replies = []
    for msg_id, role, content, tool_calls, active, display_kind, ts, carried_over in rows:
        newest = max(newest, int(msg_id))
        if carried_over or role != "assistant" or not active or (tool_calls and tool_calls.strip() not in ("", "[]", "null")):
            continue
        if display_kind and display_kind not in ("assistant", "message", "text"):
            continue
        text = plain_text(content)
        if text and not is_silence(text):
            replies.append((int(msg_id), float(ts or 0), text))
    return newest, replies


def latest_id(home: Path, session_id: str) -> int:
    uri = f"file:{(home / 'state.db').as_posix()}?mode=ro"
    conn = sqlite3.connect(uri, uri=True, timeout=2.0)
    try:
        row = conn.execute("SELECT MAX(id) FROM messages WHERE session_id = ?", (session_id,)).fetchone()
    finally:
        conn.close()
    return int(row[0] or 0) if row else 0


class _LeaderLock:
    """Non-blocking exclusive file lock ensuring only one process watches at a time."""

    def __init__(self, path: Path):
        self.path = path
        self._fh = None

    def acquire(self) -> bool:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        fd = os.open(str(self.path), os.O_CREAT | os.O_RDWR, 0o600)
        try:
            try:
                os.chmod(self.path, 0o600)
            except OSError:
                pass
            fh = os.fdopen(fd, "r+", encoding="utf-8")
        except BaseException:
            os.close(fd)
            raise
        try:
            if sys.platform == "win32":
                import msvcrt

                fh.seek(0)
                msvcrt.locking(fh.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl

                fcntl.flock(fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            fh.close()
            return False
        self._fh = fh
        return True

    def release(self) -> None:
        if self._fh is None:
            return
        try:
            if sys.platform == "win32":
                import msvcrt

                self._fh.seek(0)
                msvcrt.locking(self._fh.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                import fcntl

                fcntl.flock(self._fh.fileno(), fcntl.LOCK_UN)
        except OSError:
            # Lock already released on descriptor teardown.
            pass
        self._fh.close()
        self._fh = None


class Watcher:
    def __init__(
        self,
        root: Path,
        store: Store,
        enabled: Callable[[Path], bool] = profile_enabled,
        now: Callable[[], float] = time.time,
        ntfy: Optional[push.NtfyConfig] = None,
    ):
        self.root = root
        self.store = store
        self.enabled = enabled
        self.now = now
        self.ntfy = ntfy
        self._stop = threading.Event()
        self._thread: Optional[threading.Thread] = None
        self._lock = _LeaderLock(store.root / "leader.lock")
        self._marks_lock = threading.Lock()
        self._marks: Dict[str, int] = {}
        self._marks_dirty = False
        self._marks_saved_at = 0.0
        self._tips: Dict[str, str] = {}
        self._pushed: Dict[str, Dict[str, float]] = {}
        self.follows = cron.Follows(store)
        self._cron = cron.CronWatcher(now=lambda: self.now())
        self._cron_marks: Dict[str, str] = {}
        self._cron_marks_loaded = False

    def start(self) -> None:
        if self._thread is not None:
            return
        self._thread = threading.Thread(target=self._run, name="phone-twin-watcher", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        thread = self._thread
        if thread is not None:
            thread.join(timeout=10)
            if thread.is_alive():
                log.warning("phone-twin: watcher thread did not exit before join timeout")
            self._thread = None
            return
        # Direct flush/release only when Watcher was polled without ever starting _run().
        with self._marks_lock:
            snapshot = dict(self._marks) if self._marks_dirty else None
            self._marks_dirty = False
        if snapshot is not None:
            try:
                self.store.save_marks(snapshot)
            except OSError as exc:
                log.warning("phone-twin: failed saving watcher marks on stop: %s", exc)
        self._lock.release()

    def _run(self) -> None:
        acquired = False
        while not self._stop.is_set():
            if self._lock.acquire():
                acquired = True
                break
            self._stop.wait(30)
        if not acquired:
            return
        try:
            if self._stop.is_set():
                return
            loaded = self.store.marks()
            with self._marks_lock:
                self._marks = loaded
            with push.new_ntfy_client(self.ntfy) as client:
                while not self._stop.is_set():
                    try:
                        self.poll(client)
                    except Exception:
                        log.exception("phone-twin: watcher poll failed")
                    self._stop.wait(POLL_SECONDS)
        finally:
            with self._marks_lock:
                snapshot = dict(self._marks) if self._marks_dirty else None
                self._marks_dirty = False
            if snapshot is not None:
                try:
                    self.store.save_marks(snapshot)
                except OSError as exc:
                    log.warning("phone-twin: failed saving watcher marks on exit: %s", exc)
            self._lock.release()

    def poll(self, client: Optional[httpx.Client] = None) -> int:
        devices = self.store.devices()
        sent = self.poll_cron(devices, client)
        changed = False
        errored_profiles: set[str] = set()
        for profile, home in profile_homes(self.root):
            try:
                tip = bot_chat_tip(home)
            except Exception:
                log.debug("phone-twin: can't read %s", profile, exc_info=True)
                errored_profiles.add(profile)
                continue
            if not tip:
                continue
            key = f"{profile}:{tip}"
            previous_tip = self._tips.get(profile)
            self._tips[profile] = tip
            try:
                with self._marks_lock:
                    has_mark = key in self._marks
                    after_id = self._marks.get(key, 0)
                if not has_mark:
                    baseline_id = 0 if previous_tip and previous_tip != tip else latest_id(home, tip)
                    with self._marks_lock:
                        self._marks[key] = baseline_id
                    changed = True
                    if not (previous_tip and previous_tip != tip):
                        continue
                    after_id = baseline_id
                newest, replies = new_replies(home, tip, after_id)
            except Exception:
                log.debug("phone-twin: transient SQLite read error on %s", profile, exc_info=True)
                errored_profiles.add(profile)
                continue
            if newest != after_id:
                with self._marks_lock:
                    self._marks[key] = newest
                changed = True
            fresh = [r for r in replies if self.now() - r[1] <= STALE_SECONDS]
            if previous_tip and previous_tip != tip:
                pushed = self._pushed.get(profile, {})
                fresh = [r for r in fresh if self.now() - pushed.get(r[2], -STALE_SECONDS * 2) > STALE_SECONDS]
            fresh = fresh[-MAX_PER_POLL:]
            if not fresh or not devices or not self.enabled(home):
                continue
            _, sig = self.store.identity()[1:]
            label = bot_label(home, profile)
            pushed = self._pushed.setdefault(profile, {})
            for _msg_id, _ts, text in fresh:
                pushed[text] = self.now()
                if len(pushed) > 16:
                    del pushed[next(iter(pushed))]
                payload = push.message("bot_message", bot=profile, label=label, session=tip, text=push.clip(text))
                for device in devices:
                    if push.publish(device, payload, sig, client, ntfy=self.ntfy):
                        sent += 1
        snapshot_to_save: Optional[Dict[str, int]] = None
        with self._marks_lock:
            if changed:
                live = {f"{p}:{t}" for p, t in self._tips.items()}
                self._marks = {
                    k: v
                    for k, v in self._marks.items()
                    if k in live or k.partition(":")[0] in errored_profiles
                }
                self._marks_dirty = True
            if self._marks_dirty and (sent or self.now() - self._marks_saved_at >= MARKS_SAVE_SECONDS):
                snapshot_to_save = dict(self._marks)
                self._marks_dirty = False
                self._marks_saved_at = self.now()
        if snapshot_to_save is not None:
            self.store.save_marks(snapshot_to_save)
        return sent

    def poll_cron(self, devices, client: Optional[httpx.Client] = None) -> int:
        if not self._cron_marks_loaded:
            self._cron_marks = self.store.cron_marks()
            self._cron_marks_loaded = True
        runs, changed = self._cron.poll(profile_homes(self.root), self._cron_marks)
        if changed:
            self.store.save_cron_marks(self._cron_marks)
        if not runs or not devices:
            return 0
        follows = self.follows.all()
        _, sig = self.store.identity()[1:]
        sent = 0
        for run in runs:
            for device in devices:
                notify = follows.get(device.device_id, cron.Follow({})).wants(run.job_id, run.status)
                if notify is None:
                    continue
                payload = push.message(
                    "cron_run",
                    bot=run.profile,
                    job=run.job_id,
                    run=run.run,
                    label=run.name,
                    status=run.status,
                    notify=notify,
                    text=push.clip(run.text),
                    at=int(run.at),
                    session=run.session,
                )
                if push.publish(device, payload, sig, client, ntfy=self.ntfy):
                    sent += 1
        return sent
