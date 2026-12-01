# Roadmap

## Phase 0 — Decisions and skeleton

- [x] Choose gateway/MCP language and official MCP SDK (Python, MCP SDK 1.x `FastMCP`).
- [x] Choose Android minimum SDK after checking target phone (API 29, Android 10).
- [x] Confirm protocol framing and maximum payload size (4-byte length + kind byte, 20 MiB).
- [x] Create repository skeleton and Gradle Android project.
- [x] Add GitHub Actions APK build.

Exit: CI produces a valid APK artifact.

## Phase 1 — First vertical slice

- [x] Android permission and connection UI.
- [x] TCP client and framed JSON messages.
- [x] Device registration and heartbeat.
- [x] Gateway TCP listener and device registry.
- [x] One-shot JPEG capture command.
- [x] Binary JPEG response and request correlation.
- [x] MCP `camera_list`, `camera_info`, `camera_capture`.

Exit: an MCP client can request a photo from the Android phone over LAN.

## Phase 2 — Camera control

- [x] Enumerate camera IDs and characteristics.
- [x] Report supported capabilities.
- [x] Set zoom ratio where supported.
- [x] Autofocus and manual focus where supported.
- [x] Exposure compensation where supported (ISO / shutter not exposed).
- [x] Torch control.
- [x] Camera selection and lens mapping UI.

Exit: AI can adjust supported camera controls before capture.

## Phase 3 — Hybrid preview

- [x] `camera_preview` one-shot low-resolution frame (from the live analysis stream, no shutter).
- [x] Start/stop streaming commands (`camera_stream_start` / `camera_stream_frame` / `camera_stream_stop`).
- [x] Stream ID and sequence numbers.
- [x] Bounded frame queue and frame dropping (gateway keeps the newest frame; phone drops frames while a send is running).
- [x] FPS, resolution and duration limits, plus idle auto-stop.
- [x] Thermal and battery status reporting (heartbeat + `camera_status`; streaming refused/stopped at SEVERE thermal).

Exit: AI can temporarily inspect a live scene without continuous streaming by default.

## Phase 4 — Reliability and security

- [ ] Pairing token / device approval. Deferred: ADR-008 (trusted home LAN, no auth).
- [x] Command allowlist and parameter validation.
- [x] Reconnect and stale-session cleanup (also immediate reconnect on network change).
- [x] Payload limits and timeouts (per-command `timeout_ms` honoured by the phone, capture watchdog).
- [x] Per-device FIFO command queue instead of rejecting back-to-back calls.
- [x] Trace logging: phone SQLite log database + log screen, gateway/MCP `--log-file`, per-command timing.
- [ ] Upload phone logs to the server (`synced` column and `LogStore.unsynced/markSynced` are ready).
- [x] LAN threat model and firewall guidance (README "LAN security").
- [x] Automated protocol tests (server, real TCP sockets).
- [ ] Android instrumentation tests.

Exit: stable operation during normal Wi-Fi interruptions and safe rejection of unknown devices.

## Phase 5 — Quality and extensibility

- [ ] mDNS/NSD discovery.
- [ ] Multiple Android devices (registry supports several; untested with real phones).
- [ ] Capture presets (document, macro, general scene).
- [ ] Optional video recording if a concrete use case emerges.
- [ ] Signed release APK pipeline.
- [ ] Install/update documentation.

## MVP priority

Do not begin with streaming, multi-device orchestration, cloud access or elaborate camera controls. Prove the full path first:

Android -> TCP -> Gateway -> MCP tool -> AI receives image.
