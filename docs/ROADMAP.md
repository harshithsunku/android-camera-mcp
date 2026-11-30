# Roadmap

## Phase 0 — Decisions and skeleton

- [ ] Choose gateway/MCP language and official MCP SDK.
- [ ] Choose Android minimum SDK after checking target phone.
- [ ] Confirm protocol framing and maximum payload size.
- [ ] Create repository skeleton and Gradle Android project.
- [ ] Add GitHub Actions APK build.

Exit: CI produces a valid APK artifact.

## Phase 1 — First vertical slice

- [ ] Android permission and connection UI.
- [ ] TCP client and framed JSON messages.
- [ ] Device registration and heartbeat.
- [ ] Gateway TCP listener and device registry.
- [ ] One-shot JPEG capture command.
- [ ] Binary JPEG response and request correlation.
- [ ] MCP `camera_list`, `camera_info`, `camera_capture`.

Exit: an MCP client can request a photo from the Android phone over LAN.

## Phase 2 — Camera control

- [ ] Enumerate camera IDs and characteristics.
- [ ] Report supported capabilities.
- [ ] Set zoom ratio where supported.
- [ ] Autofocus and manual focus where supported.
- [ ] Exposure compensation / ISO / shutter controls where supported.
- [ ] Torch control.
- [ ] Camera selection and lens mapping UI.

Exit: AI can adjust supported camera controls before capture.

## Phase 3 — Hybrid preview

- [ ] `camera_preview` one-shot low-resolution frame.
- [ ] Start/stop streaming commands.
- [ ] Stream ID and sequence numbers.
- [ ] Bounded frame queue and frame dropping.
- [ ] FPS, resolution and duration limits.
- [ ] Thermal and battery status reporting.

Exit: AI can temporarily inspect a live scene without continuous streaming by default.

## Phase 4 — Reliability and security

- [ ] Pairing token / device approval.
- [ ] Command allowlist and parameter validation.
- [ ] Reconnect and stale-session cleanup.
- [ ] Payload limits and timeouts.
- [ ] LAN threat model and firewall guidance.
- [ ] Automated protocol tests and Android instrumentation tests.

Exit: stable operation during normal Wi-Fi interruptions and safe rejection of unknown devices.

## Phase 5 — Quality and extensibility

- [ ] mDNS/NSD discovery.
- [ ] Multiple Android devices.
- [ ] Capture presets (document, macro, general scene).
- [ ] Optional video recording if a concrete use case emerges.
- [ ] Signed release APK pipeline.
- [ ] Install/update documentation.

## MVP priority

Do not begin with streaming, multi-device orchestration, cloud access or elaborate camera controls. Prove the full path first:

Android -> TCP -> Gateway -> MCP tool -> AI receives image.
