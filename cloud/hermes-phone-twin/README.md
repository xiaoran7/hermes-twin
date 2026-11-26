# Hermes Phone Twin (`phone-twin`)

Cloud companion plugin for **Hermes Twin**, evolved from [`Giton22/hermes-herald-push`](https://github.com/Giton22/hermes-herald-push) (MIT License) and integrating with [`kilolonion/agent-vscreen`](https://github.com/kilolonion/agent-vscreen) (MIT License) and AgentHub.

## Capabilities

1. **100% Kyllene `herald-push/v1` Wire Compatibility + Self-Hosted `ntfy`**:
   - Byte-compatible P-256 ECDH + HKDF-SHA256 + AES-256-GCM (AAD = topic) + ECDSA-P256-SHA256 envelopes (`phone_twin/crypto.py`).
   - Supports private self-hosted `ntfy` instances (`ntfy_url` / `HERMES_TWIN_NTFY_URL` + optional Bearer/Basic auth) while defaulting to `https://ntfy.sh`.
   - Registers `/herald-push` and `/phone-twin` dashboard-only slash commands (`info`, `status`, `register`, `unregister`, `test`, `phone ...`, `cron ...`, `vscreen-event`, `schedule`).
2. **3 Slim Shizuku VirtualDisplay Tools (`phone_twin/vscreen_tools.py`)**:
   - `phone_screen_launch`, `phone_screen_act`, `phone_screen_observe` (3 tools instead of 26 MCP tools).
   - Dual transports: direct Tailscale HTTP `/v2/run` (`HERMES_TWIN_VSCREEN_URL` + Bearer + `X-VScreen-Session`) or phone-shell bridge fallback (`phone_vscreen_run`).
   - Recoverable UI outcomes (`NOT_FOUND`, `AMBIGUOUS`, `STALE_ELEMENT`, `STEP_MISSED`, `NO_CHANGE`, `USER_TAKEOVER`, `APP_PARKED`, `BUSY`, `APP_WITH_USER`) stay non-fatal (`ok: false, recoverable: true`) and preserve their deduplicated screenshot via Hermes's `_multimodal` envelope without tripping error circuit breakers.
3. **VScreen Wake Relay (`phone_twin/vscreen_wake.py`)**:
   - Ingests authenticated `/herald-push vscreen-event <json>` broadcasts relayed from `com.kilon.agentvscreen.action.EVENT` (`--keep wake`), persists a bounded ring, optionally pushes over E2E `ntfy`, and exposes events via `phone_screen_observe(action="events")`.
4. **Solum-Style Notification Triage & Schedule Planning (`phone_twin/schedule_tools.py`)**:
   - Accepts only explicitly `user_permitted: true` (non-`local_only`) notification captures with 2000-char field clamping and secret redaction.
   - `phone_notifications_triage`, `phone_schedule_propose` (strictly queued for human confirmation on the phone, never silently mutating calendars), and `phone_schedule_list` (with overlap conflict detection).
5. **AgentHub Remote Control (`phone_twin/agenthub_tools.py`)**:
   - `agenthub_list_sessions`, `agenthub_read_session`, `agenthub_send_prompt`, `agenthub_approve` over `/v3/remote/*` with fail-closed Bearer auth (`AGENTHUB_API_TOKEN`), bounded outputs, and secret redaction.

## Upstream Attribution

- `Giton22/hermes-herald-push` (MIT): `herald-push/v1` E2E push protocol, store, cron watcher, and phone tool bridge design.
- `kilolonion/agent-vscreen` (MIT): `/v2/run` HTTP contract, `EventHub` wake event format, and recoverable UI error taxonomy.

## Testing

```bash
cd cloud/hermes-phone-twin
python -m pytest -v
```
