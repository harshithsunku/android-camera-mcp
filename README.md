# Android Camera MCP

[![Android APK CI](https://github.com/sinhsac/android-camera-mcp/actions/workflows/android-apk.yml/badge.svg)](https://github.com/sinhsac/android-camera-mcp/actions/workflows/android-apk.yml)
[![GitHub Release](https://img.shields.io/github/v/release/sinhsac/android-camera-mcp?include_prereleases&label=APK%20Release)](https://github.com/sinhsac/android-camera-mcp/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Android 10+](https://img.shields.io/badge/Android-10%2B%20(API%2029)-3DDC84?logo=android&logoColor=white)](app/build.gradle.kts)
[![Python 3.10+](https://img.shields.io/badge/Python-3.10%2B-3776AB?logo=python&logoColor=white)](server/pyproject.toml)
[![MCP Compatible](https://img.shields.io/badge/MCP-Model%20Context%20Protocol-8A2BE2)](docs/MCP_TOOLS.md)

**Turn any Android phone into a private, LAN-first remote camera for AI agents via the Model Context Protocol (MCP).**

Android Camera MCP pairs a **Kotlin / CameraX Android foreground service agent** with a persistent **Python asyncio Camera Gateway** and **MCP Server**, giving AI assistants like **Claude Desktop**, **Cursor**, **Kiro**, and custom LLM agents direct visual perception and camera controls (snapshot capture, zoom, lens switching, torch, flash, focus, and exposure) over your local network — with zero cloud dependency.

[Download Latest APK](https://github.com/sinhsac/android-camera-mcp/releases) · [Quick Start](#quick-start) · [MCP Tools](#available-mcp-tools) · [Architecture](#architecture) · [Documentation](#documentation)

---

## Why Android Camera MCP?

Instead of buying a dedicated USB webcam or relying on cloud camera relays, reuse the high-resolution sensor, optical zoom, autofocus, and flash already built into your Android phone:

- **LAN-First & Private**: All control messages and JPEG frames stay on your local network. No cloud servers, no relays, no subscriptions.
- **Decoupled Gateway Daemon**: The Camera Gateway runs persistently on its own (`:8765` for phones, `127.0.0.1:8766` local API), so restarting an MCP client or connecting multiple AI clients simultaneously never drops the phone connection.
- **Background & Screen-Off Ready**: CameraX is bound to an Android `LifecycleService` foreground service so the phone continues serving captures even with the screen off or the app in the background.
- **LLM-Friendly Smart Downscaling**: Captures default to `1600px` on the long edge (and `640px` for `camera_preview`) for fast transfer and optimal vision-model input, with `max_dimension=0` available for full sensor resolution.
- **Capability-Aware & Resilient**: Per-camera hardware capabilities (lenses, zoom ranges, EV steps, manual focus, flash/torch), server-side rate limiting (~1.5s cooldown), 10s heartbeats, and automatic reconnect.
- **Zero-Friction APK Distribution**: GitHub Actions automatically builds the APK, runs Python server tests, and publishes a GitHub Release with an embedded **QR code** for direct phone installation.

---

## Architecture

```mermaid
flowchart LR
    A["Android Camera Agent<br/>(Kotlin + CameraX LifecycleService)<br/>Capture & Hardware Controls"]
    B["Camera Gateway Daemon<br/>(python main.py gateway)<br/>TCP :8765 & Local API 127.0.0.1:8766"]
    C["MCP Server (stdio)<br/>(python main.py mcp)<br/>10 Typed Camera Tools"]
    D["AI Agent / MCP Clients<br/>(Claude Desktop, Cursor, Kiro)"]

    A -- "Persistent TCP :8765<br/>Framed JSON + Binary JPEG" --> B
    B -- "Local Control API :8766" --> C
    C -- "MCP over stdio" --> D
```

### How It Works
1. **Android Camera Agent (`app/`)** runs on Android 10+ and maintains an outbound persistent TCP connection to the gateway (`:8765`) with 10-second heartbeats. It does **not** speak MCP directly.
2. **Camera Gateway (`server/gateway/`)** runs as a standalone daemon maintaining device registration, per-camera capabilities, request-ID correlation, rate limiting, and a local control API (`127.0.0.1:8766`).
3. **MCP Server (`server/mcp_server/`)** runs per MCP client over `stdio`, forwards requests to the gateway daemon, and returns captured photos as native MCP `ImageContent` (`image/jpeg`).

---

## Quick Start

### 1. Install the Android App (APK)

**Option A — Download via GitHub Releases (Recommended)**
1. Scan the QR code below on your Android phone (or open the [Releases page](https://github.com/sinhsac/android-camera-mcp/releases)):

   <a href="https://github.com/sinhsac/android-camera-mcp/releases/download/latest-debug/android-camera-agent-debug.apk">
     <img src="https://github.com/sinhsac/android-camera-mcp/releases/download/latest-debug/apk-download-qr.png" width="180" alt="Scan QR code to download Android Camera Agent APK" />
   </a>

2. Download and install `android-camera-agent-debug.apk` (Android 10 / API 29 or higher required).

**Option B — Build Locally**
```bash
./gradlew assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```

### 2. Start the Camera Gateway Daemon

Requires **Python 3.10+**. (`requirements.txt` pins `mcp<2` for the MCP Python SDK 1.x `FastMCP` API.)

```bash
git clone https://github.com/sinhsac/android-camera-mcp.git
cd android-camera-mcp/server

python -m venv .venv
source .venv/bin/activate   # Windows: .venv\Scripts\activate
pip install -r requirements.txt

# Start the persistent gateway daemon (phone port 8765, local API 127.0.0.1:8766)
python main.py gateway

# Or with verbose debug logging
python main.py gateway -v
```

### 3. Configure Your MCP Client (Claude Desktop / Cursor / Kiro)

Add the MCP server to your `claude_desktop_config.json`, Cursor, or Kiro MCP settings:

```json
{
  "mcpServers": {
    "android-camera": {
      "command": "/absolute/path/to/android-camera-mcp/server/.venv/bin/python",
      "args": ["/absolute/path/to/android-camera-mcp/server/main.py", "mcp"]
    }
  }
}
```

> **Windows users:** Use `C:\\path\\to\\android-camera-mcp\\server\\.venv\\Scripts\\python.exe` as `"command"`.  
> Keep `python main.py gateway` running in the background; if the gateway is stopped, MCP tools return `GATEWAY_UNAVAILABLE`.

### 4. Connect Your Phone & Capture with AI

1. Open **Android Camera Agent** on your phone and grant **Camera** permission (and **Notifications** on Android 13+).
2. Enter your computer's **LAN IP address** and port `8765`.
3. Tap **Connect** — a foreground notification appears and the phone registers its cameras and capabilities (use **Test Capture** to verify locally; tap **Disconnect** to release the camera cleanly).
4. Ask your AI assistant:
   - *"List my connected Android cameras and inspect their capabilities."*
   - *"Take a quick preview shot to check framing, then capture a full-detail photo at 2x zoom."*
   - *"Turn on the torch, capture a close-up photo, then turn the torch off."*

---

## Available MCP Tools

The MCP server exposes **10 tools** built with the official MCP Python SDK (`FastMCP`):

| Category | Tool | Description | Key Parameters |
| :--- | :--- | :--- | :--- |
| **Discovery** | `camera_list` | List connected Android agents, online/stale status, active camera, and cameras | — |
| **Discovery** | `camera_info` | Get per-camera capabilities (zoom/EV ranges, flash, manual focus) and pending commands | `device_id` |
| **Capture** | `camera_capture` | Capture a JPEG still (`1600px` long edge default; `0` for full sensor) and return MCP `ImageContent` | `device_id`, `camera_id`, `max_dimension`, `width`, `height`, `jpeg_quality`, `zoom_ratio`, `torch`, `flash_mode`, `focus_mode`, `exposure_compensation` |
| **Capture** | `camera_preview` | Capture a fast low-resolution snapshot (`640px` long edge) to check framing | `device_id`, `jpeg_quality` |
| **Controls** | `camera_set_zoom` | Adjust zoom ratio on the active camera (clamped on-device, supports ultra-wide `<1.0` if available) | `device_id`, `zoom_ratio` |
| **Controls** | `camera_set_torch` | Toggle continuous flashlight/torch on or off | `device_id`, `enabled` |
| **Controls** | `camera_set_flash` | Set flash mode for subsequent captures | `device_id`, `mode` (`off` \| `auto` \| `on`) |
| **Controls** | `camera_set_focus` | Configure autofocus (`continuous`, one-shot `auto`) or `manual` distance (`0.0–1.0`) | `device_id`, `mode`, `distance` |
| **Controls** | `camera_set_exposure` | Set EV compensation steps or omit to reset to auto exposure (`0`) | `device_id`, `exposure_compensation` |
| **Controls** | `camera_select_lens` | Switch active camera/lens by `camera_id` and refresh capabilities | `device_id`, `camera_id` |

### Agent Safety & Rate Limiting
- **Capture cooldown**: ~1.5 seconds minimum between captures per device; excess requests return `RATE_LIMITED`.
- **Structured error codes**: `GATEWAY_UNAVAILABLE`, `DEVICE_OFFLINE`, `REQUEST_TIMEOUT`, `CAMERA_BUSY`, `UNSUPPORTED_CONTROL`, `INVALID_ARGUMENT` — AI agents never hang on an unreachable phone.

---

## Wire Protocol Overview

The Android app and Camera Gateway communicate over a persistent TCP socket (`:8765`) using length-prefixed framing:

```text
+-----------------------+------------------+----------------------------+
| Length (4B big-endian)| Kind (1B)        | Payload (Length - 1 bytes) |
+-----------------------+------------------+----------------------------+
  Kind 0x01 = UTF-8 JSON control message (register, heartbeat/ack, command, response)
  Kind 0x02 = Raw binary JPEG image frame
```

See [docs/PROTOCOL.md](docs/PROTOCOL.md) for the complete protocol specification.

---

## Running Server Tests

```bash
cd server
pip install -r requirements.txt pytest
python -m pytest -q
```

---

## Project Structure

```text
android-camera-mcp/
├── .github/workflows/
│   └── android-apk.yml       # CI: Android APK build, QR Release & Python server tests
├── app/                      # Android Camera Agent (Kotlin, CameraX, LifecycleService)
│   └── src/main/java/com/androidcameramcp/agent/
│       ├── agent/            # Registration, heartbeat & command dispatcher
│       ├── camera/           # CameraX / Camera2 capability & capture controller
│       ├── service/          # Foreground LifecycleService owning camera lifecycle
│       ├── transport/        # Length-prefixed TCP client with reconnect backoff
│       └── ui/               # MainActivity connection & status UI
├── server/                   # Python Camera Gateway + MCP Server
│   ├── main.py               # CLI entrypoint (`gateway` and `mcp` subcommands)
│   ├── gateway/              # TCP listener, connections, registry, sessions, local API
│   ├── mcp_server/           # FastMCP tool wrappers & local gateway API client
│   ├── protocol/             # Length-prefixed framing codec & message schemas
│   └── tests/                # Unit tests for framing and gateway reconnect behavior
├── docs/                     # Architecture, protocol, MCP contract & roadmap
├── PROJECT_CONTEXT.md        # Canonical architecture & AI agent context
└── LICENSE                   # MIT License
```

---

## Documentation

- [Architecture Overview](docs/ARCHITECTURE.md) — System components, gateway daemon design, and reliability model
- [Wire Protocol Specification](docs/PROTOCOL.md) — TCP framing, registration, heartbeats, and JPEG payloads
- [MCP Tool Contract](docs/MCP_TOOLS.md) — Tool schemas, error codes, and agent guidelines
- [Android App Guide](docs/ANDROID_APP.md) — Permissions, foreground service, and camera controls
- [Server README](server/README.md) — Python server setup, CLI subcommands, and tests
- [Engineering Decisions](docs/DECISIONS.md) — Technical trade-offs and constraints
- [Roadmap](docs/ROADMAP.md) — Planned milestones from MVP to streaming, pairing security, and mDNS

---

## Current Status & Roadmap

**Current Status (`v0.2.0`):** End-to-end snapshot capture and camera controls working (`Android → TCP → Gateway Daemon → Local API → MCP → AI Image`).

- [x] Android CameraX foreground `LifecycleService` agent with configurable LAN host/port
- [x] Per-camera capability discovery, smart JPEG downscaling, and hardware controls
- [x] Decoupled Python Gateway daemon (`:8765` / `127.0.0.1:8766`) + multi-client MCP `stdio` server
- [x] Automated server test suite (`pytest`) and GitHub Actions APK build with QR code Releases
- [ ] On-device verification for screen-off capture, reconnect recovery, and clean camera release
- [ ] Bounded low-FPS live preview streaming pipeline (Phase 3)
- [ ] Device pairing tokens / LAN authentication (Phase 4)
- [ ] mDNS / NSD automatic gateway discovery & capture presets (Phase 5)

---

## Contributing

Contributions, bug reports, and feature requests are welcome! Feel free to open an [Issue](https://github.com/sinhsac/android-camera-mcp/issues) or submit a Pull Request.

## License

This project is licensed under the **MIT License** — see the [LICENSE](LICENSE) file for details.
