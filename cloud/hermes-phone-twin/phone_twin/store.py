"""Atomic 0600 storage for gateway identity, registered phones, watcher marks, and schedule state.

One directory shared by every profile (default ``<hermes_root>/plugin-data/herald-push`` so existing
Kyllene registrations migrate seamlessly).

Upstream attribution: Giton22/hermes-herald-push (MIT License).
"""

from __future__ import annotations

import errno
import ipaddress
import json
import logging
import os
import re
import sys
import tempfile
import threading
import time
import uuid
from contextlib import contextmanager
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import urlparse

from . import crypto

log = logging.getLogger(__name__)

TOPIC_RE = re.compile(r"^hp-[0-9a-f]{32}$")
DEVICE_ID_RE = re.compile(r"^[0-9a-fA-F-]{8,64}$")
SERVER_RE = re.compile(r"^https://(\[[0-9A-Fa-f:]+\]|[A-Za-z0-9.-]+)(:[0-9]{1,5})?$")
_HOST_LABEL_RE = re.compile(r"^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
_FORBIDDEN_HOST_SUFFIXES = (".localhost", ".local", ".internal", ".lan")
_FORBIDDEN_V4_NETS = (
    ipaddress.ip_network("0.0.0.0/8"),
    ipaddress.ip_network("10.0.0.0/8"),
    ipaddress.ip_network("100.64.0.0/10"),
    ipaddress.ip_network("127.0.0.0/8"),
    ipaddress.ip_network("169.254.0.0/16"),
    ipaddress.ip_network("172.16.0.0/12"),
    ipaddress.ip_network("192.168.0.0/16"),
    ipaddress.ip_network("224.0.0.0/4"),
    ipaddress.ip_network("240.0.0.0/4"),
)
_FORBIDDEN_V6_NETS = (
    ipaddress.ip_network("::/128"),
    ipaddress.ip_network("::1/128"),
    ipaddress.ip_network("fc00::/7"),
    ipaddress.ip_network("fe80::/10"),
    ipaddress.ip_network("ff00::/8"),
)
_NAT64_NETS = (
    ipaddress.ip_network("64:ff9b::/96"),
    ipaddress.ip_network("64:ff9b:1::/48"),
)
_IPV4_TRANSLATED_NET = ipaddress.ip_network("::ffff:0:0:0/96")
_ALWAYS_FORBIDDEN_V4_NETS = (
    ipaddress.ip_network("0.0.0.0/8"),
    ipaddress.ip_network("169.254.0.0/16"),
    ipaddress.ip_network("224.0.0.0/4"),
    ipaddress.ip_network("240.0.0.0/4"),
)
_ALWAYS_FORBIDDEN_V6_NETS = (
    ipaddress.ip_network("::/128"),
    ipaddress.ip_network("fe80::/10"),
    ipaddress.ip_network("ff00::/8"),
)
MAX_DEVICES = 20
MAX_NAME = 64
_REPLACE_TRIES = 6
_LOCK_RETRY_MAX = 40


class InvalidRegistration(ValueError):
    """Raised when a phone registration payload fails strict field or key validation."""


def is_forbidden_ip(
    ip_obj: ipaddress.IPv4Address | ipaddress.IPv6Address,
    *,
    allow_private: bool = False,
) -> bool:
    """True when ``ip_obj`` is non-global, loopback, RFC1918/ULA, CGNAT, link-local, 6to4, Teredo, or NAT64."""
    ip = ip_obj
    if isinstance(ip, ipaddress.IPv6Address):
        if any(ip in net for net in _NAT64_NETS):
            return True
        if getattr(ip, "sixtofour", None) is not None or getattr(ip, "teredo", None) is not None:
            return True
        if ip.ipv4_mapped is not None:
            ip = ip.ipv4_mapped
        elif ip in _IPV4_TRANSLATED_NET:
            ip = ipaddress.IPv4Address(int(ip) & 0xFFFFFFFF)
    if allow_private:
        always_nets = _ALWAYS_FORBIDDEN_V4_NETS if isinstance(ip, ipaddress.IPv4Address) else _ALWAYS_FORBIDDEN_V6_NETS
        return ip.is_unspecified or ip.is_multicast or ip.is_link_local or any(ip in net for net in always_nets)
    nets = _FORBIDDEN_V4_NETS if isinstance(ip, ipaddress.IPv4Address) else _FORBIDDEN_V6_NETS
    return (not ip.is_global) or any(ip in net for net in nets)


def parse_origin_parts(origin: str, *, allow_http: bool = False) -> Optional[Tuple[str, str, int, str]]:
    """Parse ``origin`` into ``(scheme, host, effective_port, canonical_origin)`` or ``None`` if invalid."""
    cleaned = str(origin or "").strip().rstrip("/")
    if not cleaned:
        return None
    try:
        parsed = urlparse(cleaned)
    except ValueError:
        return None
    scheme = (parsed.scheme or "").lower()
    allowed_schemes = ("http", "https") if allow_http else ("https",)
    if scheme not in allowed_schemes:
        return None
    if parsed.username is not None or parsed.password is not None:
        return None
    if parsed.path not in ("", "/") or parsed.params or parsed.query or parsed.fragment:
        return None
    if parsed.netloc.endswith(":"):
        return None
    try:
        port = parsed.port
    except ValueError:
        return None
    if port is not None and not (1 <= port <= 65535):
        return None
    host = (parsed.hostname or "").strip().lower().rstrip(".")
    if not host or any(ch.isspace() or not ch.isprintable() for ch in host):
        return None
    is_ip = False
    try:
        ipaddress.ip_address(host)
        is_ip = True
    except ValueError:
        if len(host) > 253 or ".." in host or not all(_HOST_LABEL_RE.match(lbl) for lbl in host.split(".")):
            return None
    effective_port = port if port is not None else (443 if scheme == "https" else 80)
    formatted_host = f"[{host}]" if (is_ip and ":" in host) else host
    port_suffix = f":{port}" if port is not None else ""
    return scheme, host, effective_port, f"{scheme}://{formatted_host}{port_suffix}"


def origins_match(origin_a: str, origin_b: str) -> bool:
    """True when two origins have identical ``(scheme, host, effective_port)``."""
    pa = parse_origin_parts(origin_a, allow_http=True)
    pb = parse_origin_parts(origin_b, allow_http=True)
    if pa is None or pb is None:
        return False
    return pa[:3] == pb[:3]


def validate_device_server(raw_server: str, *, allowed_origin: Optional[str] = None) -> str:
    """Validate a phone's registered ntfy server origin against SSRF and malformed ports."""
    if allowed_origin and origins_match(raw_server, allowed_origin):
        parts = parse_origin_parts(raw_server, allow_http=True)
        if parts is None:
            raise InvalidRegistration("server must be a valid origin")
        return parts[3]
    parts = parse_origin_parts(raw_server, allow_http=False)
    if parts is None:
        raise InvalidRegistration("server must be an https origin with a valid port")
    _scheme, host, _port, canonical = parts
    if host == "localhost" or host.endswith(_FORBIDDEN_HOST_SUFFIXES):
        raise InvalidRegistration("server host is not publicly routable")
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        ip = None
    if ip is not None and is_forbidden_ip(ip):
        raise InvalidRegistration("server IP is not publicly routable")
    return canonical


@dataclass(frozen=True)
class Device:
    device_id: str
    name: str
    server: str
    push_topic: str
    reply_topic: str
    enc_pub: str
    sig_pub: str

    @staticmethod
    def parse(data: object, *, allowed_origin: Optional[str] = None) -> "Device":
        """Validate a registration from a phone, refusing any malformed field, SSRF target, or off-curve key."""
        if not isinstance(data, dict):
            raise InvalidRegistration("registration must be an object")
        try:
            fields = {
                k: data[k]
                for k in ("device_id", "name", "server", "push_topic", "reply_topic", "enc_pub", "sig_pub")
            }
        except KeyError as exc:
            raise InvalidRegistration(f"missing {exc.args[0]}") from exc
        if not all(isinstance(v, str) for v in fields.values()):
            raise InvalidRegistration("fields must be strings")
        if not DEVICE_ID_RE.match(fields["device_id"]):
            raise InvalidRegistration("bad device_id")
        server = validate_device_server(fields["server"], allowed_origin=allowed_origin)
        if not TOPIC_RE.match(fields["push_topic"]) or not TOPIC_RE.match(fields["reply_topic"]):
            raise InvalidRegistration("bad topic")
        if fields["push_topic"] == fields["reply_topic"]:
            raise InvalidRegistration("topics must differ")
        try:
            crypto.decode_public(fields["enc_pub"])
            crypto.decode_public(fields["sig_pub"])
        except crypto.Rejected as exc:
            raise InvalidRegistration(f"bad key: {exc}") from exc
        name = "".join(ch for ch in fields["name"] if ch.isprintable())[:MAX_NAME].strip() or "Phone"
        return Device(**{**fields, "server": server, "name": name})


def write_private(path: Path, data: object) -> None:
    """Atomic JSON write with mode 0600 (readable only by the owner user)."""
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(path.parent, 0o700)
    except OSError:
        # Windows ACLs do not implement POSIX 0700 bits; safe to continue.
        pass
    fd, tmp = tempfile.mkstemp(prefix=".tmp-", dir=str(path.parent))
    try:
        try:
            os.chmod(tmp, 0o600)
        except OSError:
            # Windows ACLs do not implement POSIX 0600 bits.
            pass
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            json.dump(data, fh, indent=1, ensure_ascii=False)
            fh.flush()
            os.fsync(fh.fileno())
        for attempt in range(_REPLACE_TRIES):
            try:
                os.replace(tmp, path)
                break
            except PermissionError:
                # Windows briefly rejects replace when another reader holds the handle.
                if sys.platform != "win32" or attempt == _REPLACE_TRIES - 1:
                    raise
                time.sleep(0.05 * (attempt + 1))
    except BaseException:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise


# Alias kept for parity with upstream test hooks.
_write_private = write_private

# One re-entrant lock per process plus an advisory OS file lock across Hermes processes.
_process_lock = threading.RLock()
_lock_state = threading.local()


@contextmanager
def exclusive_lock(root: Path):
    """Acquire a thread-reentrant process lock + cross-process advisory OS lock on ``root/.lock``."""
    key = Path(root).resolve()
    depths: Optional[Dict[Path, int]] = getattr(_lock_state, "depths", None)
    if depths is None:
        depths = {}
        _lock_state.depths = depths

    with _process_lock:
        current = depths.get(key, 0)
        if current > 0:
            depths[key] = current + 1
            try:
                yield
            finally:
                depths[key] -= 1
                if depths[key] <= 0:
                    depths.pop(key, None)
            return

        key.mkdir(parents=True, exist_ok=True)
        lock_path = key / ".lock"
        fd = os.open(str(lock_path), os.O_CREAT | os.O_RDWR, 0o600)
        try:
            try:
                os.chmod(lock_path, 0o600)
            except OSError:
                pass
            fh = os.fdopen(fd, "r+", encoding="utf-8")
        except BaseException:
            os.close(fd)
            raise

        with fh:
            if sys.platform == "win32":
                import msvcrt

                locked = False
                for attempt in range(_LOCK_RETRY_MAX):
                    fh.seek(0)
                    try:
                        msvcrt.locking(fh.fileno(), msvcrt.LK_NBLCK, 1)
                        locked = True
                        break
                    except OSError as exc:
                        if exc.errno not in (errno.EDEADLK, errno.EACCES):
                            raise
                        if attempt == _LOCK_RETRY_MAX - 1:
                            raise TimeoutError(f"timed out acquiring lock on {lock_path}") from exc
                        time.sleep(min(0.5, 0.02 * (attempt + 1)))
                depths[key] = 1
                try:
                    yield
                finally:
                    depths[key] -= 1
                    if depths[key] <= 0:
                        depths.pop(key, None)
                    if locked:
                        try:
                            fh.seek(0)
                            msvcrt.locking(fh.fileno(), msvcrt.LK_UNLCK, 1)
                        except OSError:
                            pass
            else:
                import fcntl

                fcntl.flock(fh.fileno(), fcntl.LOCK_EX)
                depths[key] = 1
                try:
                    yield
                finally:
                    depths[key] -= 1
                    if depths[key] <= 0:
                        depths.pop(key, None)
                    try:
                        fcntl.flock(fh.fileno(), fcntl.LOCK_UN)
                    except OSError:
                        pass


def read_json(path: Path, default: Any) -> Any:
    """Read JSON from ``path`` returning ``default`` if missing or corrupted."""
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return default
    except (OSError, ValueError) as exc:
        log.warning("phone-twin: failed reading %s: %s", path.name, type(exc).__name__)
        return default


class Store:
    """Persistent state store shared across profiles for push identity, phones, and schedule queues."""

    def __init__(self, root: Path, *, allowed_origin: Optional[str] = None):
        self.root = Path(root)
        self._allowed_origin = allowed_origin

    def _lock(self):
        return exclusive_lock(self.root)

    # ── identity ────────────────────────────────────────────────────────────

    def identity(self):
        """Return ``(gateway_id, enc_private_key, sig_private_key)``, generated once."""
        path = self.root / "identity.json"
        with self._lock():
            if path.is_file():
                try:
                    data = json.loads(path.read_text(encoding="utf-8"))
                    if not isinstance(data, dict):
                        raise ValueError("identity.json must be a JSON object")
                    gateway_id = data.get("gateway_id")
                    enc_pem = data.get("enc")
                    sig_pem = data.get("sig")
                    if not all(isinstance(v, str) and v for v in (gateway_id, enc_pem, sig_pem)):
                        raise ValueError("identity.json missing required fields")
                    return (
                        gateway_id,
                        crypto.private_from_pem(enc_pem.encode("utf-8")),
                        crypto.private_from_pem(sig_pem.encode("utf-8")),
                    )
                except (OSError, ValueError, TypeError) as exc:
                    log.error("phone-twin: failed reading identity.json: %s", type(exc).__name__)
                    raise ValueError(f"corrupt gateway identity: {exc}") from exc
            gateway_id = str(uuid.uuid4())
            enc, sig = crypto.generate_key(), crypto.generate_key()
            write_private(
                path,
                {
                    "gateway_id": gateway_id,
                    "enc": crypto.private_to_pem(enc).decode("utf-8"),
                    "sig": crypto.private_to_pem(sig).decode("utf-8"),
                },
            )
            return gateway_id, enc, sig

    def public_identity(self) -> dict:
        gateway_id, enc, sig = self.identity()
        return {
            "gateway_id": gateway_id,
            "enc_pub": crypto.encode_public(enc.public_key()),
            "sig_pub": crypto.encode_public(sig.public_key()),
            "version": crypto.VERSION,
        }

    # ── devices ─────────────────────────────────────────────────────────────

    def _raw_device_entries(self) -> List[dict]:
        raw = read_json(self.root / "devices.json", {})
        items = raw.get("devices", []) if isinstance(raw, dict) else []
        return [item for item in items if isinstance(item, dict)]

    def devices(self) -> List[Device]:
        out: List[Device] = []
        for entry in self._raw_device_entries():
            try:
                out.append(Device.parse(entry, allowed_origin=self._allowed_origin))
            except InvalidRegistration:
                continue
        return out

    def upsert(self, device: Device) -> None:
        with self._lock():
            kept_raw = [
                entry for entry in self._raw_device_entries() if entry.get("device_id") != device.device_id
            ]
            taken = {
                t
                for entry in kept_raw
                for t in (entry.get("push_topic"), entry.get("reply_topic"))
                if isinstance(t, str) and t
            }
            if device.push_topic in taken or device.reply_topic in taken:
                raise InvalidRegistration("topic already registered by another phone")
            if len(kept_raw) >= MAX_DEVICES:
                raise InvalidRegistration("too many phones registered")
            write_private(self.root / "devices.json", {"devices": kept_raw + [asdict(device)]})

    def remove(self, device_id: str) -> bool:
        with self._lock():
            raw_entries = self._raw_device_entries()
            kept_raw = [entry for entry in raw_entries if entry.get("device_id") != device_id]
            if len(kept_raw) == len(raw_entries):
                return False
            write_private(self.root / "devices.json", {"devices": kept_raw})
            return True

    def get(self, device_id: str) -> Optional[Device]:
        return next((d for d in self.devices() if d.device_id == device_id), None)

    # ── watcher marks ───────────────────────────────────────────────────────

    def marks(self) -> Dict[str, int]:
        raw = read_json(self.root / "marks.json", {})
        if not isinstance(raw, dict):
            return {}
        out: Dict[str, int] = {}
        for k, v in raw.items():
            if isinstance(v, bool):
                continue
            try:
                out[str(k)] = int(v)
            except (TypeError, ValueError):
                continue
        return out

    def save_marks(self, marks: Dict[str, int]) -> None:
        write_private(self.root / "marks.json", marks)

    def cron_marks(self) -> Dict[str, str]:
        raw = read_json(self.root / "cron-marks.json", {})
        return {str(k): str(v) for k, v in raw.items()} if isinstance(raw, dict) else {}

    def save_cron_marks(self, marks: Dict[str, str]) -> None:
        write_private(self.root / "cron-marks.json", marks)

    # ── schedule captures, proposals & upcoming events snapshot ─────────────

    @property
    def schedule_dir(self) -> Path:
        return self.root / "schedule"

    def load_captures(self) -> List[dict]:
        raw = read_json(self.schedule_dir / "captures.json", [])
        return [item for item in raw if isinstance(item, dict)] if isinstance(raw, list) else []

    def save_captures(self, captures: List[dict]) -> None:
        write_private(self.schedule_dir / "captures.json", captures)

    def load_proposals(self) -> List[dict]:
        raw = read_json(self.schedule_dir / "proposals.json", [])
        return [item for item in raw if isinstance(item, dict)] if isinstance(raw, list) else []

    def save_proposals(self, proposals: List[dict]) -> None:
        write_private(self.schedule_dir / "proposals.json", proposals)

    def load_events_snapshot(self) -> dict:
        raw = read_json(self.schedule_dir / "events_snapshot.json", {})
        return raw if isinstance(raw, dict) else {}

    def save_events_snapshot(self, snapshot: dict) -> None:
        write_private(self.schedule_dir / "events_snapshot.json", snapshot)
