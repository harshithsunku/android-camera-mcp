# Android Camera MCP

[![Android APK CI](https://github.com/sinhsac/android-camera-mcp/actions/workflows/android-apk.yml/badge.svg)](https://github.com/sinhsac/android-camera-mcp/actions/workflows/android-apk.yml)
[![GitHub Release](https://img.shields.io/github/v/release/sinhsac/android-camera-mcp?include_prereleases&label=APK%20Release)](https://github.com/sinhsac/android-camera-mcp/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Android 10+](https://img.shields.io/badge/Android-10%2B%20(API%2029)-3DDC84?logo=android&logoColor=white)](app/build.gradle.kts)
[![Python 3.10+](https://img.shields.io/badge/Python-3.10%2B-3776AB?logo=python&logoColor=white)](server/pyproject.toml)
[![MCP Compatible](https://img.shields.io/badge/MCP-Model%20Context%20Protocol-8A2BE2)](docs/MCP_TOOLS.md)

**Turn any Android phone into a private, LAN-first remote camera for AI agents via the Model Context Protocol (MCP).**

Android Camera MCP connects a lightweight **Kotlin / CameraX Android agent** to a local **Python asyncio TCP Gateway & MCP Server**, giving AI assistants like **Claude Desktop**, **Cursor**, and custom LLM agents direct visual perception and camera controls (snapshot capture, zoom, lens selection, torch, flash, focus, and exposure) over your local network — with zero cloud dependency.

[Download Latest APK](https://github.com/sinhsac/android-camera-mcp/releases) · [Quick Start](#quick-start) · [MCP Tools](#available-mcp-tools) · [Architecture](#architecture) · [Documentation](#documentation)

---

## Why Android Camera MCP?

Instead of buying a dedicated USB webcam or relying on cloud camera relays, reuse the high-resolution sensor, optical zoom, autofocus, and flash already sitting in your Android phone:

- **LAN-First & Private**: All control messages and JPEG frames stay on your local network. No cloud servers, no third-party relays, no subscriptions.
- **Snapshot-First Hybrid Design**: Captures high-quality JPEG stills on demand to conserve battery and thermals, with optional low-FPS preview support.
- **Capability-Aware Controls**: The phone advertises its real hardware capabilities (lenses, zoom ratio range, EV steps, flash/torch) so AI agents only use controls the device actually supports.
- **Built-In Agent Resilience**: Server-side rate limiting (~1.5s between captures, max 2 in-flight commands), per-request timeouts, deterministic camera cleanup, and automatic TCP reconnect with exponential backoff.
- **Zero-Friction APK Distribution**: Every release is built automatically by GitHub Actions with an embedded **QR code** in the Release Notes so you can scan and install the APK directly on your Android phone.

---

## Architecture

```mermaid
flowchart LR
    A["Android Camera Agent<br/>(Kotlin + CameraX)<br/>Capture & Hardware Controls"]
    B["Camera Gateway<br/>(Python asyncio)<br/>Device Registry, Rate Limit, Framing"]
    C["MCP Server<br/>(Official MCP Python SDK)<br/>12 Camera Tools"]
    D["AI Agent / MCP Client<br/>(Claude Desktop, Cursor, etc.)"]

    A -- "Persistent TCP<br/>Length-Prefixed JSON + Binary JPEG" --> B
    B -- "In-Process Gateway API" --> C
    C -- "MCP over stdio" --> D
```

### How It Works
1. **Android Camera Agent (`app/`)** runs on Android 10+ and initiates an outbound persistent TCP connection to the local gateway. It does **not** speak MCP directly.
2. **Camera Gateway (`server/gateway/`)** maintains the device registry, heartbeats, request-ID correlation, rate limiting, and binary JPEG frame validation.
3. **MCP Server (`server/mcp_server/`)** exposes clean, typed MCP tools over `stdio` and returns captured photos as native MCP `ImageContent` (`image/jpeg`).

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

### 2. Set Up the Python Gateway & MCP Server

Requires **Python 3.10+**.

```bash
git clone https://github.com/sinhsac/android-camera-mcp.git
cd android-camera-mcp/server

python -m venv .venv
source .venv/bin/activate   # Windows: .venv\Scripts\activate
pip install -r requirements.txt
```

Run both the TCP Gateway and the MCP Server (over `stdio`):
```bash
python main.py --host 0.0.0.0 --port 8765
```

Or run the TCP Gateway standalone to test your phone connection first:
```bash
python main.py --gateway-only --port 8765 -v
```

### 3. Configure Your MCP Client (Claude Desktop / Cursor)

Add the server to your `claude_desktop_config.json` or Cursor MCP configuration:

```json
{
  "mcpServers": {
    "android-camera": {
      "command": "/absolute/path/to/android-camera-mcp/server/.venv/bin/python",
      "args": [
        "/absolute/path/to/android-camera-mcp/server/main.py",
        "--host", "0.0.0.0",
        "--port", "8765"
      ]
    }
  }
}
```

> **Windows users:** Use `C:\\path\\to\\android-camera-mcp\\server\\.venv\\Scripts\\python.exe` as `"command"`.

### 4. Connect Your Phone & Capture with AI

1. Open **Android Camera Agent** on your phone and grant **Camera** permission.
2. Enter your computer's **LAN IP address** and port `8765`.
3. Tap **Connect** — the device registers automatically with its camera capabilities (you can also use **Test Capture** locally).
4. Ask your AI assistant:
   - *"List my connected Android cameras and show their supported controls."*
   - *"Take a photo with my phone at 2x zoom and inspect what's on the workbench."*
   - *"Turn on the torch, capture a close-up photo, then turn the torch off."*

---

## Available MCP Tools

The MCP server exposes **12 tools** implemented with the official MCP Python SDK (`FastMCP`):

| Category | Tool | Description | Key Parameters |
| :--- | :--- | :--- | :--- |
| **Discovery** | `camera_list` | List connected Android agents, online/stale status, and capabilities | — |
| **Discovery** | `camera_info` | Get detailed hardware capabilities, zoom/EV ranges, and pending commands | `device_id` |
| **Capture** | `camera_capture` | Capture a JPEG still and return MCP `ImageContent` + metadata | `device_id`, `camera_id`, `width`, `height`, `jpeg_quality`, `zoom_ratio`, `torch`, `flash_mode`, `focus_mode`, `exposure_compensation` |
| **Capture** | `camera_preview` | Capture a fast low-resolution snapshot (`640x480` default) | `device_id`, `width`, `height`, `jpeg_quality` |
| **Controls** | `camera_set_zoom` | Adjust zoom ratio (clamped on-device to supported bounds) | `device_id`, `zoom_ratio`, `camera_id` |
| **Controls** | `camera_set_torch` | Toggle continuous flashlight/torch on or off | `device_id`, `enabled` |
| **Controls** | `camera_set_flash` | Set flash mode for the next capture | `device_id`, `mode` (`off` \| `auto` \| `on`) |
| **Controls** | `camera_set_focus` | Configure autofocus or manual focus distance (`0.0–1.0`) | `device_id`, `mode` (`auto` \| `continuous` \| `manual`), `distance` |
| **Controls** | `camera_set_exposure` | Set EV compensation steps or restore auto exposure | `device_id`, `exposure_compensation`, `auto` |
| **Controls** | `camera_select_lens` | Switch active camera / physical lens | `device_id`, `camera_id` |
| **Streaming** | `camera_stream_start` | Start a temporary low-FPS JPEG stream (`1–5 fps`, MVP stub) | `device_id`, `fps`, `width`, `height`, `jpeg_quality` |
| **Streaming** | `camera_stream_stop` | Stop an active stream (idempotent) | `device_id`, `stream_id` |

### Agent Safety & Rate Limiting
- **Capture cooldown**: ~1.5 seconds minimum between captures per device; max 2 in-flight commands.
- **Structured errors**: Returns clear codes (`RATE_LIMITED`, `CAMERA_BUSY`, `DEVICE_OFFLINE`, `REQUEST_TIMEOUT`, `UNSUPPORTED_CONTROL`, `INVALID_ARGUMENT`) so AI agents never hang on an unreachable phone.

---

## Wire Protocol Overview

The Android app and Python Gateway communicate over a single persistent TCP socket using explicit length-prefixed framing:

```text
+-----------------------+------------------+----------------------------+
| Length (4B big-endian)| Kind (1B)        | Payload (Length - 1 bytes) |
+-----------------------+------------------+----------------------------+
  Kind 0x01 = UTF-8 JSON control message (register, heartbeat, command, response)
  Kind 0x02 = Raw binary JPEG image frame
```

See [docs/PROTOCOL.md](docs/PROTOCOL.md) for the complete specification.

---

## Project Structure

```text
android-camera-mcp/
├── .github/workflows/
│   └── android-apk.yml       # CI build, QR code generation & GitHub Release pipeline
├── app/                      # Android Camera Agent (Kotlin, CameraX, Foreground Service)
│   └── src/main/java/com/androidcameramcp/agent/
│       ├── agent/            # Registration, heartbeat & command dispatcher
│       ├── camera/           # CameraX / Camera2 capability & capture controller
│       ├── service/          # Foreground service lifecycle
│       ├── transport/        # Length-prefixed TCP client with exponential backoff
│       └── ui/               # MainActivity connection & status UI
├── server/                   # Python Camera Gateway + MCP Server
│   ├── main.py               # Entrypoint (combined gateway + MCP or --gateway-only)
│   ├── gateway/              # TCP server, device registry, sessions & rate limiter
│   ├── mcp_server/           # FastMCP tool definitions
│   └── protocol/             # Framing codec & message schemas
├── docs/                     # Architecture, protocol, MCP contract & roadmap
├── PROJECT_CONTEXT.md        # Canonical architecture & AI agent context
└── LICENSE                   # MIT License
```

---

## Documentation

- [Architecture Overview](docs/ARCHITECTURE.md) — System components, hybrid lifecycle, and reliability model
- [Wire Protocol Specification](docs/PROTOCOL.md) — TCP framing, registration, heartbeats, and JPEG payloads
- [MCP Tool Contract](docs/MCP_TOOLS.md) — Tool schemas, error codes, and agent guidelines
- [Android App Guide](docs/ANDROID_APP.md) — Permissions, foreground service, and camera controls
- [Server README](server/README.md) — Python server setup and CLI options
- [Engineering Decisions](docs/DECISIONS.md) — Technical trade-offs and constraints
- [Roadmap](docs/ROADMAP.md) — Planned milestones from MVP to pairing security and mDNS

---

## Current Status & Roadmap

**Current Status:** End-to-end MVP vertical slice working (`Android → TCP → Gateway → MCP → AI Image`).

- [x] Android CameraX agent with configurable LAN host/port and auto-reconnect
- [x] Device registration, capability discovery, and JPEG snapshot capture
- [x] Camera controls (`zoom`, `torch`, `flash`, `focus`, `exposure`, `lens selection`)
- [x] Python Gateway + official MCP server with rate limiting & timeouts
- [x] GitHub Actions CI building debug APKs with automatic QR code & Release Notes
- [ ] Full bounded low-FPS preview streaming pipeline (Phase 3)
- [ ] Device pairing tokens / LAN authentication (Phase 4)
- [ ] mDNS / NSD automatic gateway discovery & multi-device presets (Phase 5)

---

## Contributing

Contributions, bug reports, and feature requests are welcome! Feel free to open an [Issue](https://github.com/sinhsac/android-camera-mcp/issues) or submit a Pull Request.

## License

This project is licensed under the **MIT License** — see the [LICENSE](LICENSE) file for details.
