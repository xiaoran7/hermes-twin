# Changelog

All notable changes to **Hermes Twin** are documented in this file.

## [0.1.11] - 2026-11-28

### Fixed
- **Long Setup-Silence Window Seeking in `PlaybackAudioAnalyzer`**:
  - Stream-scan full WAV captures in 64 KB chunks to locate the first active audio region (with 1-second pre-roll) while computing whole-file `activePercent`, so recordings with >90 seconds of initial app-switching setup silence (field-validated on a `04:46` Chaoxing capture with `02:48` setup silence) analyze the actual speech/music window instead of reporting `-90.0 dBFS`.

## [0.1.10] - 2026-11-28

### Added
- **Active `MediaSession` Now-Playing Reader (`NowPlayingReader` & `phone_sound`)**:
  - Read active Android `MediaSessionManager` controllers via the authorized `TwinNotificationListener` without screen capture or OCR, exposing live app label, package name, playback state, track title, artist, album, genre, and position/duration.
  - Extend `phone_sound` (cloud plugin `v0.8.1`) with `action="now_playing"` and include `now_playing` + `notification_access_granted` in `phone_sound(action="get")`.
  - Surface live `Now playing` status and one-tap **Select playing app** (`选用正在播放的 App`) in the Phone Control audio capture panel.
- **On-Device Music & Acoustic Perception (`PlaybackAudioAnalyzer`)**:
  - Add pure-Kotlin deterministic DSP analysis on captured 16-bit PCM WAV files (`PlaybackAudioAnalyzer`) extracting tempo/BPM with pulse regularity, Krumhansl-Schmuckler tonal center, dominant musical note & pitch frequency, 3-band spectral energy balance (`<250 Hz` / `250-2000 Hz` / `>2000 Hz`), spectral centroid, and RMS/peak loudness dynamics.
  - Integrate **Analyze music and audio** (`分析音乐与声学特征`) and **Ask Hermes about this audio** (`带音频特征发给 Hermes 分析`) into `PlaybackCaptureController` & `PlaybackCapturePanel`, combining acoustic features, active `MediaSession` metadata, and Deepgram vocal/speech transcripts into a structured prompt so text-only LLM routes can analyze music and audio without hallucination.

## [0.1.9] - 2026-11-28

### Fixed (Full-Stack Adversarial Review Remediation — 6 P0s, 15 P1s, 6 P2s)
- **Cloud `hermes-phone-twin` & `hermes-acp-bridge`**:
  - Allow `"gui"` (Desktop/WebUI/Android) and `"acp"` sessions in `TRUSTED_CONTROL_SURFACES` and `"cron"`/`"oneshot"` in non-messaging surfaces while gating `agenthub_*` on `trusted_tool_surface()` and `phone_*` / `schedule_*` (with `check_fn`) on `trusted_or_cron_surface()` so external webhooks/API turns cannot invoke privileged tools.
  - Keep chronological `order="latest"` message slices un-reversed and request `include_compacted=1` in `hermes_api.mjs`; default `defaultCwd` to `"."`, resolve omitted `cwd` via `session/list` on `session/load`, strip/restore `hermes:` & `hermes_` prefixes, translate `_meta.{model,permissionMode}`, drain stdin EOF before shutdown, and clean up `-child.pid` process groups on exit.
  - Migrate Bot Chat `Watcher` and cron lineage lookup to `persistence_assembly` (with `SessionDB` & SQLite fallbacks) for Hermes `>=0.21.5`, recompute `next_cursor` when `_bounded_json` trims `events`, set `trust_env=False` on local/Tailnet/self-hosted `httpx` clients, harden special-use IPv6 & connect-time DNS pinning in `push.py`, preserve cross-profile `devices.json` entries, align naive/aware schedule conflict timezones, match `VScreenWakeStore` consumption by `event_id`, reject leading `"-"` on positional VScreen args, and close `HTTPError` sockets on retry in `deploy/deepgram-stt.py`.
- **Android Shizuku, VirtualDisplay, Audio Capture, FGS & Permissions**:
  - Use UID-matched `com.android.shell` / `root` context for privileged clipboard staging & readback (`IShizukuShellService.getClipboardText`) without clobbering clipboard in the background; preserve native Display 0 pixel resolution and `Display.getRealSize` logical dimensions so main-screen screenshots match `input tap` coordinates 1:1.
  - Enforce `EXTERNAL_AGENT_VSCREEN` + verified sender/secret in `VScreenEventReceiver`, bind `PhoneTool.VScreenRun` advertisement to live `VScreenController.config.armed` (`disarmImmediate` before disk I/O), reject stale `#id` taps after intra-batch UI mutations (`15s` cache TTL), isolate `BiometricGuard` from `AppLockGate` (`ON_STOP` cancel), track & kill `:shizuku_shell` child processes on `destroy()`, clip off-screen UI bounds, and preserve static virtual-display frames on same-package relaunch.
  - Add `Service.onTimeout` handlers to `PlaybackCaptureService` and `ChatService` (`targetSdk 36`), cancel `PlaybackCaptureService` scope on destroy, allow stopping from `Starting` phase, support `sharedUserId` apps, preserve in-memory resumable transcript checkpoints across recording switches, and fix Android 13–16 permission prompt tracking & partial visual media checks.
- **Android AgentHub Client, Solum Schedule & Self-Hosted `ntfy` Push**:
  - Migrate `host_generation` to `String` across `AgentHubRunner`/`AgentHubSession`/`AgentHubWireParser`/`AgentHubClient`/`AgentHubRepository` (fetching session detail when blank), support live `approval_requested`/`question_requested`/`question_resolved` nested payloads, reset `tracker.cursor = 0L` with immediate `after=0` retry on `page.truncated`, guard `AgentHubViewModel` polling on screen lifecycle, clear `isLoadingTranscript` on HTTP 401, and normalize blank `subagent_id` keys.
  - Propagate monotonic `localOnly` onto `ScheduleEvent` and exclude `local_only` events from `syncUpcomingSnapshot`, drain notification spools in `<= 200`-file chunks with conflated urgent wakes, catch up missed pre-start alarms off the main thread (`goAsync`), load installed apps on `Dispatchers.IO`, surface cloud sync errors honestly in `ScheduleViewModel.syncNow()`, validate `NtfyConfigDialog` URLs so private `ntfyToken` never falls back to `https://ntfy.sh`, and reconnect `PushListener` on `PushStore.changes`.

## [0.1.8] - 2026-11-27

### Added
- Add a Deepgram prerecorded STT adapter for the Hermes gateway's command-provider interface. It reads credentials from a separate key file and preserves silent recording segments as empty transcripts.
- Persist completed playback transcripts beside each WAV recording (`*.transcript.txt`), auto-load saved transcripts when switching recordings or reopening the app, and add recording deletion with confirmation plus file-size/transcribed indicators.
- Add live audio-signal detection status while recording (`Audio detected` / `Waiting for audio`) and transcription cancellation with resumable checkpoints that keep partial transcripts visible.
- Add a loopback HTTP `pytest` suite for `deploy/deepgram-stt.py` and JVM unit tests covering `PlaybackCaptureController`.

### Changed
- Skip pure-silence 24-second playback chunks locally before calling Hermes/Deepgram while preserving exact original recording timestamps, cutting redundant uploads and STT cost on recordings with long idle margins.
- Harden `deploy/deepgram-stt.py` with magic-byte audio MIME detection and bounded retry on transient HTTP `429`/`5xx` and network errors while keeping redirects rejected and credentials redacted.

### Fixed
- Detect actual signal presence when recovering interrupted `.part` playback drafts instead of marking silent drafts non-silent, clean up stale `.transcript.tmp` files during recovery, and guard `quietCut` bounds on short buffers.
- Fix stale Compose closure capture when exporting WAV files after switching the selected recording in `PlaybackCapturePanel`.

## [0.1.7] - 2026-11-27

### Fixed
- Let a pending Android foreground service start finish before releasing it when phone control is quickly disarmed.
- Prefer quiet boundaries when splitting long recordings for the configured Hermes transcription backend. Resume a failed request from the last acknowledged segment while the app stays open.

## [0.1.6] - 2026-11-27

### Added
- Record a selected app's playback on the main screen with Android's consent dialog and a separate foreground service. Recordings continue locally during network interruptions and stop from the app, notification, or system capture control.
- Preserve complete and interrupted recordings as local WAV files. Phone Control supports playback, WAV export, and explicit transcription through the selected Hermes gateway. Transcripts can be brought into a chat draft.

## [0.1.5] - 2026-11-27

### Fixed
- Keep the Hermes gateway connection in the Android foreground service while phone screen control is armed, including when no chat is open and Notifications anywhere is off. The service notification includes a screen-control stop action.
- Verify native virtual-display launches against the resumed activity on the requested display, even when window focus stays on the main screen. If placement fails or the display disappears, return a recoverable result. Use Main Screen or an explicit handoff to open the app on the physical screen.
- Preserve the virtual display's pixel dimensions in screenshots so image coordinates match input coordinates. Drop the previous launch's cached frame and briefly wait if the display has yet to return one.

## [0.1.4] - 2026-11-26

### Added
- **Native Shizuku SDK Backend (`dev.rikka.shizuku:api:13.1.5` + `provider:13.1.5`)**:
  - Embedded privileged `IShizukuShellService` (`uid=2000` UserService with explicit `destroy() = 16777114` AIDL transaction code, R8/ProGuard keep rules, strict UI-automation binary allowlist, gzipped `dumpUiXml` & `<= 350 KB` JPEG `screencap` well below Android's 1 MiB Binder cap, and readback-verified privileged CJK/Unicode clipboard input with automatic restore).
  - Eliminated the mandatory external `Agent-VScreen` companion app dependency: Hermes Twin now controls Android directly via Shizuku (defaulting to reliable **Main Screen** mode on Display 0, with **Virtual Display (Experimental)** plus honest automatic launch fallback and optional external `Agent-VScreen` kept as a secondary backend).
  - Arming screen control with StrongBox/TEE biometrics now automatically enables `phone_vscreen_run` (without silently re-enabling unrelated previously disabled Phone Tools) and triggers `PhoneToolsBridge.setUp()`, while the Emergency Kill Switch immediately disarms, unbinds in-flight Shizuku IPC, and removes `phone_vscreen_run` from advertised tools.
- **AgentHub Cookie Session Login (`POST /v1/auth/login`)**:
  - Added email + password Cookie session authentication (`__Host-agent_pulse_session` over HTTPS, `agent_pulse_session` over LAN/Tailnet HTTP) alongside Bearer Token auth in both Android `AgentHubClient`/`AgentHubConfigSheet` and Cloud `agenthub_tools.py`, supporting deployments whose reverse proxy strips `Authorization` headers.
  - Added end-to-end HTTP 401 session-expiry handling (clears expired cookie while preserving `baseUrl` & `accountEmail`, stops background pollers, shows a localized re-sign-in banner on both overview and session detail screens), local-first `signOut()`/`clearConfig()` with remote logout, and cross-origin/account in-memory state resets.
- **Schedule One-Tap Common App Presets**:
  - Added a cold-start-flicker-free setup banner on `ScheduleScreen` and one-tap **Select common apps** (`一键勾选常见应用`) in `ScheduleSettingsSheet`, strictly adding to read-only `allowedPackages` and never mutating `autoEventPackages` or `cloudTriageEnabled`.

### Fixed
- **Cloud `hermes-phone-twin` Eager Tool Visibility & Cache Invalidation**:
  - Fixed stale `_tool_defs_cache` in long-lived `hermes-dashboard` processes via monotonic `config.yaml` mtime bump (active profile path, symlink-safe) + published `tools.registry:invalidate_check_fn_cache()`.
  - Made `phone_screen_launch` / `phone_screen_act` / `phone_screen_observe` always visible on trusted control surfaces (`tui`/`desktop`/`cli`/`local`, denying messaging channels & webhooks) with structured recoverable `PHONE_SCREEN_NOT_ARMED` guidance when unarmed (both cloud-side and Android `AndroidVScreenToolHandler`), benign unarmed `stop`/`release`/`done`, and a `< 120`-word dynamic `phone_twin_capabilities` system prompt section.
  - Fixed all adversarial code review findings across Cloud, AgentHub/Schedule, and Shizuku/VirtualDisplay (4 P0s, 16 P1s, 14 P2s), including RFC 6265 §5.3 cookie clearing, Base64 `=` redaction safety, explicit `env:` bindings on `plugin.yaml` secrets, redaction-before-slicing, VirtualDisplay Gralloc last-row copy & Display-0 safety isolation, `uiautomator` stale XML prevention, and duplicate Koin singleton cleanup.

## [0.1.3] - 2026-11-26

### Added
- **Proactive Android Permissions System**:
  - Added unified `AppPermissions` platform bridge (`shared/ui/.../permissions/`) tracking 5 core capabilities with live `ON_RESUME` refresh: system notifications (`POST_NOTIFICATIONS`), app notification access (`NotificationListenerService`), media/storage read (`READ_MEDIA_{IMAGES,VIDEO,AUDIO}` / `READ_EXTERNAL_STORAGE`), exact alarms (`SCHEDULE_EXACT_ALARM`), and battery keep-alive (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`).
  - Replaced delayed first-turn notification prompt in `HeraldActivity` with immediate first-launch runtime permission requests (notifications + storage/media), plus a dismissible one-time **Permissions Setup** onboarding dialog (`PermissionsOnboardingHost`) after sign-in.
  - Added a dedicated **Permissions** section in Settings, immediate `POST_NOTIFICATIONS` auto-request when enabling `Notifications anywhere` / tapping `Send test notification` / enabling notification toggles, and a one-tap permission banner at the top of `ScheduleScreen`.

### Changed
- **MIT Fork Rebranding & Upstream Attribution**:
  - Replaced user-facing `Kyllene` brand copy across Android/Compose resources, sidebar header, and phone tool diagnostics with **Hermes Twin**, disabled the legacy Herald-to-Kyllene rename banner, removed upstream's community Discord invite link, and hid the GitHub update switch when `RELEASES_REPO` is unset.
  - Preserved original MIT license copyright (`Giton22`) alongside `Tanner` in `LICENSE`, pointed `HealthPrivacyActivity` to `xiaoran7/hermes-twin`, and added a clean **Open-source attribution** entry in Settings -> About.

## [0.1.2] - 2026-11-26

### Added
- **Full Bilingual Localization (English / 简体中文)**:
  - Extracted all 270 UI strings across `AgentHub`, `PhoneControl` (Shizuku VirtualDisplay), and `Schedule` (Solum Notification Triage & Schedule) into `shared/ui/src/commonMain/composeResources/values/strings.xml` and `values-zh-rCN/strings.xml` with 100% key and format-placeholder parity.
  - Migrated transient ViewModel banners and notices in `AgentHubViewModel`, `PhoneControlViewModel`, and `ScheduleViewModel` to Kyllene's reactive `Words` resource model so switching `Settings -> Language` updates every screen and live banner immediately without restart.
  - Localized relative schedule date/time formatting (`Today`, `Tomorrow`, `Yesterday` / `今天`, `明天`, `昨天`) and all status badges, dialogs, permission cards, and ledger captions.

## [0.1.1] - 2026-11-26

### Fixed (Adversarial Full-Stack Code Review Remediation — 22 P0 & Core P1 Fixes)
- **AgentHub Bidirectional Wire Parity (`AgentHub v2.8.9`)**:
  - Aligned Android `AgentHubClient`, `AgentHubModels`, and Cloud `agenthub_tools.py` with live AgentHub Remote v3: `POST /v3/remote/runners/{runnerId}/commands` with `{ client_cmd_id, hub_session_id, host_generation, command: { action, ... } }` (`send_prompt`, `resolve_approval`, `answer_question`, `interrupt`), `session.binding` & `runner.hello` unwrapping, `cursor` + `payload.event` parsing, monotonic cursor advance, and `truncated` reset.
  - Hardened `isAllowedPlainHttpHost` (`100.64.0.0/10` Tailnet, strict IPv4/IPv6 parsing, userinfo rejection), added `LifecycleStartEffect` background polling stop, Unicode-safe `<think>`/`<thinking>` parsing, `AnnotatedString` diffs, and bounded `PendingInterventionCard`.
  - Fixed `cloud/hermes-acp-bridge`: added `session_prefix: "hermes:"` (`hermes:`/`hermes_` stripping), local `initialize` handling preserving lazy `hermes-acp` spawn under 6s metadata polls, `StringDecoder("utf8")` pipe decoding, stale-child listener guards, process-group kill, subpath preservation, `order="latest"` history fetching, and atomic `$PLUGINS_ROOT/installed/hermes/` + `state.json` installation in `deploy/install-hermes-acp-bridge.sh`.
- **Shizuku VirtualDisplay & StrongBox Biometric Hardening**:
  - Decoupled `VScreenEventReceiver` `goAsync()` (<3s local record) from async cloud relay, added API 34+ `sentFromPackage` verification + optional `eventSecret` + rate limiting + 48 KB cap.
  - Added explicit `socketTimeoutMillis` in `VScreenClient` (preventing 10s OkHttp aborts & non-idempotent retries), non-2xx rejection, 4 MiB response cap, `1.2 MB` fetched/inline screenshot cap (`<= 1.6 MB` Base64), `JsonObject`-only recoverable checks, and single-scan `status()`.
  - Fixed `VScreenConfigStore` cold-start overwrite race, made `VScreenConfig.armed` strictly session-only (`@Transient`), isolated kill-switch `CancellationException` inside `VScreenController.runControlled` (no 75s hang or `PhoneToolsBridge.running` leak), and offloaded `BiometricGuard` KeyStore/ECDSA signing to `Dispatchers.IO` with `Mutex`, `isStateSaved`, and `ON_DESTROY` cancellation guards.
- **Solum Notification & Schedule Engine**:
  - Stamped `local_only` immutably inside `TwinNotificationListener` spool files at capture time (plus pre-opt-in spool drain in `ScheduleViewModel`) to close batch-lane history backfill privacy leak.
  - Fixed `CloudIntakeResult` failure detection + 50-item / 45 KB chunking + offline decision retry, wired `ScheduleSpoolDrainer` (`NotifSpoolDrainer`) into `ScheduleViewModel.syncNow()`, wrapped `TwinNotificationListener.onNotificationPosted` in full `Throwable` guard + background `ExecutorService` + `MessagingStyle`/`BigTextStyle` extraction + `FLAG_GROUP_SUMMARY` drop, prioritized future active events over 500-event cap, persisted fired alarm IDs to prevent ghost duplicate reminders, moved `TwinAlarmScheduler` I/O off Main Thread, and fixed 6 `DeterministicScheduleExtractor` parsing edge cases.
- **Cloud `hermes-phone-twin`, Self-Hosted `ntfy` Auth, & Deploy**:
  - Added HTTPS-only `ntfyToken` subscriber auth header support in Android `NtfyClient`, `PushListener`, `SettingsStore`, and `NtfyConfigDialog` (resolving `deny-all` 403 loop with `deploy/ntfy-compose.yml`).
  - Added `PushApi` `"phone-twin"` toggle/detection guard against upstream `herald-push` overwrite, shared `PhoneToolsBridge.ensurePairedIdentity()` bootstrapper for Schedule & VScreen wake relay, and `PushListener` handling for `schedule_proposal` & `vscreen_wake` pushes.
  - Added SSRF IP validation on `Device.server`, fixed `store.py:exclusive_lock` re-entrancy deadlock, blocked `..` path traversal in `cron.py`, tightened `trusted_surface()`, synced all 15 fatal VScreen codes + safe `observe(events)` peek-before-consume, refcounted multi-profile `Watcher`, and hardened `deploy/install-hermes-phone-twin.sh` (stage-validate-swap + rollback + `tests/` exclusion).

## [0.1.0] - 2026-11-26

### Added
- **Android Mobile Shell (`dev.tanner.hermestwin`)**:
  - Bootstrapped from `Giton22/kyllene` (MIT), stripped desktop/Wear OS/Pebble/WebRTC targets, and rebranded to **Hermes Twin** (`compileSdk 37`, `targetSdk 36`, `minSdk 26`).
  - Added three dedicated sidebar screens (`PhoneControl`, `Schedule`, `AgentHub`) with full English & Simplified Chinese localization (`values/strings.xml`, `values-zh-rCN/strings.xml`) and updated command palette / navigation tests.
- **Shizuku VirtualDisplay Background Control & Hardware Biometric Guard**:
  - Added `VScreenModels`, `VScreenConfigStore`, `VScreenClient` (`/v2/run`, `/v2/ping` port discovery `18765..18774`, same-origin bounded screenshot fetch, recoverable UI error preservation), `VScreenWakeRelay`, and `VScreenController` (fail-closed `armed = false` default + atomic `disarmAndStop` kill-switch).
  - Added `BiometricGuard` using AndroidKeyStore EC P-256 (StrongBox preferred, TEE fallback) per-use `BiometricPrompt.CryptoObject` signature proofs.
  - Wired `PhoneTool.VScreenRun` (`phone_vscreen_run`) through `AndroidPhoneTools` -> `AndroidVScreenToolHandler`, plus `VScreenEventReceiver` for `com.kilon.agentvscreen.action.EVENT` wake broadcasts.
- **Solum-Style Notification Listener & Intelligent Schedule Engine**:
  - Added `ScheduleModels`, `DeterministicScheduleExtractor` (offline Chinese/English date & time parser), `ScheduleRepository`, `NotificationTriageEngine` (dual-lane urgent/batch routing, 10-minute dedup, split read vs auto-create consent, immutable `local_only` provenance, per-app daily auto-create cap, human-confirmed cloud proposals), and `CommandScheduleCloudTransport` over `PushApi.schedule(...)`.
  - Added Android edge services: `TwinNotificationListener` (fail-closed policy gate, atomic per-file spool, `.mark` overflow honesty), `NotifSpoolDrainer` (malformed file quarantine to `notif-spool/failed/`, urgent immediate + periodic batch drain), `TwinAlarmScheduler` (persist-before-cancel `alarm-schedule.json`), `TwinAlarmReceiver`, `TwinBootReceiver`, and `SchedulePlatformAccess`.
  - Added `ScheduleScreen`, `ScheduleTabCards`, `ScheduleSettingsSheet`, and `ScheduleViewModel`.
- **AgentHub Bidirectional Integration**:
  - Added Android Remote v3 client (`AgentHubModels`, `AgentHubConfigStore`, `AgentHubClient`, `AgentHubTranscriptFold`, `AgentHubRepository` with 25s single-flight polling and idempotent `client_cmd_id` commands) and Compose screens (`AgentHubScreen`, `AgentHubSessionDetail`, `AgentHubViewModel`).
  - Added zero-dependency Node ESM AgentHub Runner plugin in `cloud/hermes-acp-bridge/` (`manifest.json` schema v1, `id: "hermes"`) bridging `hermes-acp` + Hermes Gateway HTTP APIs with `agenthub/{probe,discover,models,history}` and zombie-free shutdown.
- **Cloud Hermes Plugin (`cloud/hermes-phone-twin/`) & Turnkey Deploy Bundle (`deploy/`)**:
  - Implemented `hermes-phone-twin` with byte-for-byte `herald-push/v1` E2E `ntfy` crypto parity, 3 slim VirtualDisplay tools (`vscreen_launch`, `vscreen_act`, `vscreen_observe` — fixing recoverable UI error / screenshot preservation), wake event relay, Solum schedule proposal tools, and AgentHub tools.
  - Added `deploy/ntfy-compose.yml`, `deploy/install-hermes-phone-twin.sh`, and `deploy/install-hermes-acp-bridge.sh`.
- **Governance & Quality**:
  - Added `AGENTS.md` and `scripts/check-line-limits.py` enforcing `<= 800` lines on all newly authored production source files.
