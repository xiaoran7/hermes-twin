"""Seals E2E push envelopes and publishes them to public or self-hosted ntfy.

Upstream attribution: Giton22/hermes-herald-push (MIT License).
"""

from __future__ import annotations

import base64
import ipaddress
import json
import logging
import os
import re
import socket
import time
import uuid
from dataclasses import dataclass
from typing import Any, Callable, Optional

import httpx

from . import crypto
from .hermes_compat import read_ctx_config
from .store import Device, is_forbidden_ip, origins_match, parse_origin_parts

log = logging.getLogger(__name__)

DEFAULT_NTFY_URL = "https://ntfy.sh"
MAX_BODY = 4096
MAX_TEXT = 1800
MAX_TEXT_BYTES = 2200
_TIMEOUT = httpx.Timeout(15.0, connect=10.0)
_NTFY_ORIGIN_RE = re.compile(r"^https?://(\[[0-9A-Fa-f:]+\]|[A-Za-z0-9._-]+)(:[0-9]{1,5})?$")
_FORBIDDEN_HOST_SUFFIXES = (".localhost", ".local", ".internal", ".lan")


def _resolve_host_ips(host: str, port: int) -> list[ipaddress.IPv4Address | ipaddress.IPv6Address]:
    """Resolve ``host`` via system DNS into IP address objects (monkeypatchable in tests)."""
    infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    out: list[ipaddress.IPv4Address | ipaddress.IPv6Address] = []
    for _family, _socktype, _proto, _canon, sockaddr in infos:
        raw_ip = sockaddr[0].split("%", 1)[0]
        try:
            out.append(ipaddress.ip_address(raw_ip))
        except ValueError:
            continue
    return out


@dataclass(frozen=True)
class NtfyConfig:
    """Server-side ntfy delivery settings (supports self-hosted loopback or HTTPS instances)."""

    base_url: str = DEFAULT_NTFY_URL
    override_device_server: bool = False
    bearer_token: str = ""
    basic_auth: str = ""

    @classmethod
    def from_env_and_ctx(cls, ctx: Any = None) -> "NtfyConfig":
        env_url = os.getenv("HERMES_TWIN_NTFY_URL", "").strip()
        cfg_url = str(read_ctx_config(ctx, "ntfy_url", "") or "").strip()
        raw_url = env_url or cfg_url
        override = False
        base_url = DEFAULT_NTFY_URL
        if raw_url:
            cleaned = raw_url.rstrip("/")
            parts = parse_origin_parts(cleaned, allow_http=True) if _NTFY_ORIGIN_RE.match(cleaned) else None
            if parts is not None:
                base_url = parts[3]
                override = not origins_match(base_url, DEFAULT_NTFY_URL)
            else:
                log.warning("phone-twin: ignoring invalid ntfy_url origin (must be http(s)://host[:port])")

        bearer = (
            os.getenv("HERMES_TWIN_NTFY_TOKEN", "").strip()
            or str(read_ctx_config(ctx, "ntfy_auth_token", "") or "").strip()
        )
        basic = (
            os.getenv("HERMES_TWIN_NTFY_BASIC_AUTH", "").strip()
            or str(read_ctx_config(ctx, "ntfy_basic_auth", "") or "").strip()
        )
        return cls(
            base_url=base_url,
            override_device_server=override,
            bearer_token=bearer,
            basic_auth=basic,
        )

    def auth_header_for(self, target_origin: str) -> Optional[str]:
        """Return Authorization header ONLY when target ``(scheme, host, port)`` matches configured ``base_url``."""
        if not self.bearer_token and not self.basic_auth:
            return None
        if not origins_match(target_origin, self.base_url):
            return None
        if self.bearer_token:
            return f"Bearer {self.bearer_token}"
        encoded = base64.b64encode(self.basic_auth.encode("utf-8")).decode("ascii")
        return f"Basic {encoded}"

    def resolve_origin(self, device: Device) -> str:
        """Use configured self-hosted ntfy_url when explicitly set, else device's registered server."""
        if self.override_device_server:
            return self.base_url
        return device.server.rstrip("/")


def is_safe_target_origin(
    origin: str,
    cfg: Optional[NtfyConfig] = None,
    *,
    resolver: Optional[Callable[[str, int], list[ipaddress.IPv4Address | ipaddress.IPv6Address]]] = None,
) -> bool:
    """Validate that ``origin`` is either operator-configured ``ntfy_url`` or a public HTTPS endpoint."""
    active_cfg = cfg or NtfyConfig()
    # Explicitly operator-configured self-hosted ntfy origin (e.g. http://127.0.0.1:8095 or private LAN).
    if active_cfg.base_url and not origins_match(active_cfg.base_url, DEFAULT_NTFY_URL):
        if origins_match(origin, active_cfg.base_url):
            return parse_origin_parts(origin, allow_http=True) is not None
    parts = parse_origin_parts(origin, allow_http=False)
    if parts is None:
        return False
    _scheme, host, port, _canonical = parts
    if host == "localhost" or host.endswith(_FORBIDDEN_HOST_SUFFIXES):
        return False
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        ip = None
    if ip is not None:
        return not is_forbidden_ip(ip)
    resolve_fn = resolver or _resolve_host_ips
    try:
        resolved_ips = resolve_fn(host, port)
    except OSError as exc:
        log.warning("phone-twin: DNS resolution failed for %s: %s", host, type(exc).__name__)
        return False
    if not resolved_ips:
        return False
    return all(not is_forbidden_ip(addr) for addr in resolved_ips)


def message(msg_type: str, /, **fields: Any) -> dict:
    out: dict = {"id": str(uuid.uuid4()), "ts": int(time.time()), "type": msg_type}
    out.update({k: v for k, v in fields.items() if v is not None})
    return out


def clip(text: str) -> str:
    """Clamp to MAX_TEXT chars and MAX_TEXT_BYTES UTF-8 so sealed base64 stays under 4096 bytes."""
    text = text.strip()
    if len(text) <= MAX_TEXT and len(text.encode("utf-8")) <= MAX_TEXT_BYTES:
        return text
    cut = text[: MAX_TEXT - 1]
    while len(cut.encode("utf-8")) > MAX_TEXT_BYTES - 3:
        cut = cut[: max(0, len(cut) - max(1, (len(cut.encode("utf-8")) - MAX_TEXT_BYTES) // 2 + 1))]
    return cut.rstrip() + "…"


def clip_bytes(text: str, limit: int) -> str:
    """Trim text to at most ``limit`` UTF-8 bytes at a character boundary."""
    text = text.strip()
    if len(text.encode("utf-8")) <= limit:
        return text
    cut = text.encode("utf-8")[: max(0, limit - 3)].decode("utf-8", "ignore")
    return cut.rstrip() + "…"


SHRINKABLE = ("text", "details", "reason", "summary")


def envelope_for(device: Device, payload: dict, sig_key) -> str:
    """Seal ``payload`` for ``device``, progressively trimming shrinkable fields if needed for ntfy's 4KB cap."""
    while True:
        plaintext = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        env = crypto.seal(plaintext, device.push_topic, crypto.G2P, crypto.decode_public(device.enc_pub), sig_key)
        body = env.to_json()
        if len(body.encode("utf-8")) <= MAX_BODY:
            return body
        field = next((k for k in SHRINKABLE if isinstance(payload.get(k), str) and len(payload[k]) > 1), None)
        if field is None:
            raise ValueError("push message too large")
        value = payload[field]
        payload = dict(payload, **{field: value[: len(value) * 3 // 4 - 1].rstrip() + "…"})


def publish(
    device: Device,
    payload: dict,
    sig_key,
    client: Optional[httpx.Client] = None,
    ntfy: Optional[NtfyConfig] = None,
) -> bool:
    """Publish a sealed envelope to ntfy. No plaintext Title/Tags/Priority headers are ever sent."""
    try:
        body = envelope_for(device, payload, sig_key)
    except ValueError:
        log.warning("phone-twin: a %s message is too large to send", payload.get("type"))
        return False

    cfg = ntfy or NtfyConfig()
    origin = cfg.resolve_origin(device)
    if not is_safe_target_origin(origin, cfg):
        log.warning("phone-twin: refused unsafe ntfy target origin %s", origin)
        return False
    url = f"{origin}/{device.push_topic}"
    headers = {"Content-Type": "text/plain"}
    auth = cfg.auth_header_for(origin)
    if auth:
        headers["Authorization"] = auth

    try:
        if client is None:
            with httpx.Client(timeout=_TIMEOUT, follow_redirects=False) as own:
                response = own.post(url, content=body.encode("utf-8"), headers=headers)
        else:
            response = client.post(url, content=body.encode("utf-8"), headers=headers)
    except httpx.HTTPError as exc:
        log.warning("phone-twin: couldn't reach %s: %s", origin, type(exc).__name__)
        return False
    if response.status_code >= 300:
        log.warning("phone-twin: %s answered %s", origin, response.status_code)
        return False
    return True
