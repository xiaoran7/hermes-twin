"""Published Hermes plugin-API boundary adapters and secret redaction.

Every import of a Hermes core module in this plugin stays strictly within
``hermes_cli/data/plugin_api.json`` so ``hermes plugins validate`` reports zero
private-core import or attribute warnings.
"""

from __future__ import annotations

import logging
import os
import re
import sys
from pathlib import Path
from typing import Any, Callable, Optional

log = logging.getLogger(__name__)

# Mirrors Hermes's non-messaging surface allowlist (default-deny for unknown platforms).
NON_MESSAGING_SESSION_SURFACES = frozenset({
    "",
    "acp",
    "api_server",
    "cli",
    "codex",
    "cron",
    "desktop",
    "gateway",
    "gui",
    "kanban",
    "local",
    "msgraph_webhook",
    "oneshot",
    "tool",
    "tui",
    "webhook",
})

# Strict allowlist for privileged local/dashboard management commands (/herald-push, /phone-twin)
# and interactive control tools. NEVER trusts webhook, msgraph_webhook, api_server, gateway,
# tool, kanban, a2a, or bot_room.
TRUSTED_CONTROL_SURFACES = frozenset({"", "tui", "desktop", "gui", "cli", "local", "acp"})
TRUSTED_OR_CRON_SURFACES = TRUSTED_CONTROL_SURFACES | frozenset({"cron"})

_REDACT_PATTERNS = (
    # Authorization / Bearer / Basic tokens
    (re.compile(r"(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{8,}"), r"\1 [REDACTED]"),
    # HTTP Cookie / Set-Cookie header values
    (re.compile(r"(?i)\b(Set-Cookie|Cookie)\s*:\s*[^\r\n]+"), r"\1: [REDACTED]"),
    # AgentHub session cookies anywhere in text
    (re.compile(r"(?i)(?<![A-Za-z0-9_-])((?:__Host-)?agent_pulse_session)\s*=\s*[^\s;,&\"'\r\n]+"), r"\1=[REDACTED]"),
    # PEM private keys
    (re.compile(r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----"),
     "[REDACTED_PRIVATE_KEY]"),
    # Agent-VScreen scoped tokens (avs_<id>_<secret>)
    (re.compile(r"\bavs_[A-Za-z0-9_-]+_[A-Za-z0-9_-]{8,}\b"), "avs_[REDACTED]"),
    # Common API token prefixes
    (re.compile(r"\b(?:sk|pk|rk|ghp|gho|ghu|ghs|glpat|xoxb|xoxp|AKIA|AIza)[A-Za-z0-9_-]{12,}\b"),
     "[REDACTED_TOKEN]"),
    # Key=value secrets in URLs, headers, or logs
    (re.compile(r"(?i)\b(password|passwd|secret|api[_-]?key|access[_-]?token|refresh[_-]?token|auth[_-]?token|token)\s*([:=])\s*([^\s,&;\"']{6,})"),
     r"\1\2[REDACTED]"),
)


def hermes_root() -> Path:
    """Hermes root directory (shared across profiles for push identity and phone pairing)."""
    try:
        from hermes_constants import get_default_hermes_root
        return Path(get_default_hermes_root())
    except ImportError:
        try:
            from hermes_constants import get_hermes_home
            return Path(get_hermes_home())
        except ImportError:
            return Path(os.getenv("HERMES_HOME") or (Path.home() / ".hermes"))


def session_env(name: str, default: str = "") -> str:
    """Read a task-local Hermes session variable via the published ``gateway.session_context:get_session_env``."""
    try:
        from gateway.session_context import get_session_env
        val = get_session_env(name, default)
        return "" if val is None else str(val)
    except ImportError:
        return os.getenv(name, default)
    except Exception as exc:
        log.debug("phone-twin: get_session_env(%s) failed: %s", name, type(exc).__name__)
        return default


def messaging_platform(platform: str) -> bool:
    """True when ``platform`` names a human messaging channel rather than a local/dashboard surface."""
    ident = str(platform or "").strip().lower()
    if not ident:
        return False
    return ident not in NON_MESSAGING_SESSION_SURFACES


def on_messaging_platform() -> bool:
    """True when the current turn comes from an untrusted messaging channel (Telegram, Discord, ...)."""
    platform = os.getenv("HERMES_PLATFORM") or session_env("HERMES_SESSION_PLATFORM", "")
    source = session_env("HERMES_SESSION_SOURCE", "")
    if not source:
        try:
            from hermes_cli.plugin_session import session_source
            source = str(session_source() or "")
        except ImportError:
            source = ""
        except Exception as exc:
            log.debug("phone-twin: session_source() failed: %s", type(exc).__name__)
            source = ""
    return any(messaging_platform(ident) for ident in (platform, source))


def is_trusted_surface_name(surface: str) -> bool:
    """True only for explicit local/dashboard/CLI/ACP control surfaces."""
    return str(surface or "").strip().lower() in TRUSTED_CONTROL_SURFACES


def _collect_surface_identifiers(platform: str = "") -> Optional[tuple[str, ...]]:
    try:
        env_platform = os.getenv("HERMES_PLATFORM", "")
        sess_platform = session_env("HERMES_SESSION_PLATFORM", "")
        sess_source = session_env("HERMES_SESSION_SOURCE", "")
        plugin_source = ""
        try:
            from hermes_cli.plugin_session import session_source
            plugin_source = str(session_source() or "")
        except ImportError:
            plugin_source = ""
        except Exception as exc:
            log.debug("phone-twin: session_source() failed: %s", type(exc).__name__)
            return None
        return (platform, env_platform, sess_platform, sess_source, plugin_source)
    except Exception as exc:
        log.debug("phone-twin: surface check failed: %s", type(exc).__name__)
        return None


def trusted_tool_surface(platform: str = "") -> bool:
    """True only on explicit trusted tool surfaces (empty/tui/desktop/gui/cli/local/acp); fails closed.

    Rejects messaging channels AND ``webhook``, ``msgraph_webhook``, ``api_server``, ``kanban``,
    ``tool``, ``gateway``, ``a2a``, and ``bot_room`` via ``HERMES_PLATFORM``,
    ``HERMES_SESSION_PLATFORM``, ``HERMES_SESSION_SOURCE``, and ``session_source()`` without
    requiring ``tui_gateway`` in ``sys.modules`` (so CLI sessions and unit tests work cleanly).
    """
    idents = _collect_surface_identifiers(platform)
    return idents is not None and all(is_trusted_surface_name(ident) for ident in idents)


def trusted_or_cron_surface(platform: str = "") -> bool:
    """True only on ``TRUSTED_CONTROL_SURFACES | {'cron'}``; fails closed on untrusted/messaging surfaces."""
    idents = _collect_surface_identifiers(platform)
    return idents is not None and all(
        str(ident or "").strip().lower() in TRUSTED_OR_CRON_SURFACES
        for ident in idents
    )


def trusted_surface(platform: str = "") -> bool:
    """Only the authenticated local/dashboard or standalone CLI surface may manage phones; fails closed."""
    has_dashboard = "tui_gateway.server" in sys.modules or "tui_gateway" in sys.modules
    has_standalone_cli = (
        "cli" in sys.modules
        or "hermes_cli.main" in sys.modules
        or "hermes_cli.commands" in sys.modules
    )
    if not (has_dashboard or has_standalone_cli):
        return False
    return trusted_tool_surface(platform=platform) and not on_messaging_platform()


def turn_connection() -> str:
    """Chat connection id (`HERMES_UI_SESSION_ID`) for the running turn, or empty string."""
    return session_env("HERMES_UI_SESSION_ID", "")


def wrap_no_cache_check(fn: Callable[[], bool]) -> Callable[[], bool]:
    """Mark a tool availability predicate uncached using published ``tools.registry:no_cache_check_fn``."""
    try:
        from tools.registry import no_cache_check_fn
        return no_cache_check_fn(fn)
    except ImportError:
        return fn


def safe_yaml_load(text: str) -> Any:
    """Load YAML using Hermes's published ``hermes_yaml:safe_load`` with PyYAML fallback."""
    try:
        from hermes_yaml import safe_load
        return safe_load(text)
    except ImportError:
        import yaml
        return yaml.safe_load(text)


def read_ctx_config(ctx: Any, key: str, default: Any = None) -> Any:
    """Safely read a plugin setting from ``PluginContext.get_config`` when available."""
    getter = getattr(ctx, "get_config", None)
    if not callable(getter):
        return default
    try:
        value = getter(key, default)
        return default if value is None else value
    except Exception as exc:
        log.debug("phone-twin: ctx.get_config(%s) failed: %s", key, type(exc).__name__)
        return default


def redact_text(text: str) -> str:
    """Redact credentials/tokens from outbound or tool-visible text."""
    if not isinstance(text, str) or not text:
        return ""
    cleaned = text
    try:
        from agent.redact import redact_sensitive_text
        cleaned = redact_sensitive_text(cleaned, force=True)
    except ImportError:
        pass
    except Exception as exc:
        log.debug("phone-twin: agent.redact fallback triggered: %s", type(exc).__name__)
    for pattern, repl in _REDACT_PATTERNS:
        cleaned = pattern.sub(repl, cleaned)
    return cleaned


def clamp_text(value: Any, max_chars: int, *, redact: bool = True, strip_controls: bool = True) -> str:
    """Convert to string, optionally strip non-printable control chars, redact secrets, and clamp length."""
    text = "" if value is None else str(value)
    if strip_controls:
        text = "".join(ch for ch in text if ch.isprintable() or ch in ("\n", "\t"))
    text = text.strip()
    if redact:
        text = redact_text(text)
    if len(text) <= max_chars:
        return text
    return text[: max(0, max_chars - 1)].rstrip() + "…"
