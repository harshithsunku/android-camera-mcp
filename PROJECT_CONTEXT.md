# Project Context

Use this file as the canonical context when asking an AI coding agent to implement this project. Do not silently change the fixed constraints below.

## Product goal

Build a LAN-first MCP camera system. An Android phone is the physical camera; an on-premises server exposes the phone's camera capabilities to AI agents through MCP.

The goal is to reuse the phone's camera quality, optical zoom/lens options (when supported by the hardware), autofocus and exposure capabilities instead of purchasing a dedicated USB camera.

## Non-negotiable environment and build context

- **Client device:** Android phone.
- **Android deliverable:** APK.
- **Build system:** GitHub Actions must build the APK. The workflow should upload the APK using `actions/upload-artifact`, so it can be downloaded from the Actions run.
- **Primary network:** LAN.
- **Connection direction:** Android initiates an outbound TCP connection to the gateway/server.
- **Acquisition strategy:** Hybrid (C).
  - Default: snapshot on demand.
  - Optional: start a temporary preview/stream when requested.
  - Stop streaming when no longer needed.
- **MCP location:** server side. Android speaks the project's device protocol, not MCP.
- **Initial image format:** JPEG.
- **Initial control format:** JSON messages.
- **Initial transport:** one persistent TCP connection with explicit message framing.

## Roles

### Android Camera Agent

Responsibilities:
- Request camera permission and explain why it is needed.
- Discover available cameras/lenses and supported capabilities.
- Register device identity and capabilities with the gateway.
- Receive validated camera commands.
- Capture JPEG snapshots.
- Apply supported zoom/focus/exposure/torch settings.
- Optionally produce preview frames while streaming is enabled.
- Reconnect after network loss with bounded exponential backoff.
- Keep the camera active only while required; use a foreground service for sustained background operation where Android policy requires it.
- Expose connection, camera, and streaming status in the UI.

Non-responsibilities:
- Does not implement MCP.
- Does not call external AI APIs.
- Does not assume every phone supports every camera control.

### Camera Gateway

Responsibilities:
- Accept Android agent TCP connections.
- Authenticate/pair devices.
- Maintain a device registry and connection state.
- Route requests to a selected device.
- Correlate command IDs and responses.
- Receive and validate framed binary image payloads.
- Apply limits to frame size, stream rate and concurrent sessions.
- Provide an internal API for the MCP server.

### MCP Server

Responsibilities:
- Expose camera operations as MCP tools.
- Validate arguments and enforce timeouts.
- Return image content in the MCP-compatible form supported by the chosen MCP SDK.
- Keep transport details hidden from the AI client.

## Design principles

1. Snapshot-first; streaming is opt-in and temporary.
2. Capability-driven controls; never claim a feature exists until the phone reports it.
3. Camera operations must be serialized per physical camera unless the device/API explicitly supports concurrency.
4. Use request IDs and timeouts for every command.
5. TCP is a byte stream: implement framing; do not assume one read equals one message.
6. LAN is not equivalent to secure. Pair devices and reject unknown clients.
7. Keep the first release simple: JPEG, one active device, one snapshot request at a time.
8. Avoid vendor-specific assumptions. Android hardware capabilities vary substantially.

## Recommended initial technical choices

- Android: Kotlin, Android Studio, Camera2 for fine-grained controls; CameraX may be used for simpler lifecycle/preview integration if it does not block required Camera2 features.
- Minimum Android SDK: choose after checking target phone(s); proposed baseline Android 10+ unless there is a reason to support older devices.
- Gateway/MCP: choose one implementation language and official MCP SDK before coding. Keep device protocol independent of the MCP SDK.
- Device transport: TCP with length-prefixed frames; JSON control messages and binary JPEG payloads.
- Discovery: manual gateway host/port for MVP; mDNS/NSD can be added later.
- CI: GitHub Actions, JDK compatible with the selected Android Gradle Plugin, Gradle wrapper, debug APK artifact.

## Out of scope for the first MVP

- Cloud relay / internet access.
- Multi-user authorization and roles.
- Recording or long-term video storage.
- Real-time AI vision inference on the Android device.
- PTZ hardware movement.
- Guaranteed optical zoom or guaranteed lens switching across all Android models.
- Play Store publication and production signing.

## Acceptance criteria for the first vertical slice

1. App launches and requests camera permission.
2. User enters gateway host and port.
3. App connects and registers device metadata.
4. Gateway can request `capture`.
5. Android returns a JPEG frame and a matching response.
6. MCP tool `camera_capture` returns the image to an MCP client.
7. Disconnect/reconnect is observable and does not crash the app.
8. GitHub Actions produces an APK artifact on every push to the main development branch and on pull requests.
