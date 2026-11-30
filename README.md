# Android Camera MCP

**LAN-first camera system** – turn an Android phone into a remotely controllable camera for AI agents via the Model Context Protocol (MCP).

> Status: **MVP vertical slice implemented** (Phase 0 + Phase 1).  
> Snapshot capture path works end-to-end: Android → TCP → Gateway → MCP tool → image.

## Architecture

```
┌──────────────────────────┐
│ Android Camera Agent     │  Kotlin / CameraX
│ Capture + camera controls│
└────────────┬─────────────┘
             │ persistent TCP (length-prefixed frames)
             │ JSON control + binary JPEG
             ▼
┌──────────────────────────┐
│ Camera Gateway           │  Python asyncio
│ Device registry          │
│ Request correlation      │
└────────────┬─────────────┘
             │ internal API
             ▼
┌──────────────────────────┐
│ MCP Server               │  official MCP Python SDK
│ camera_list              │
│ camera_info              │
│ camera_capture           │
│ camera_set_zoom / torch  │
│ camera_stream_start/stop │
└────────────┬─────────────┘
             │ MCP (stdio)
             ▼
┌──────────────────────────┐
│ MCP Client / AI Agent    │
└──────────────────────────┘
```

## Quick start

### 1. Server (Gateway + MCP)

```bash
cd server
python -m venv .venv
source .venv/bin/activate   # Windows: .venv\Scripts\activate
pip install -r requirements.txt

# Run gateway + MCP over stdio (for Claude Desktop, Cursor, etc.)
python main.py --port 8765

# Or gateway only (useful for testing the Android app)
python main.py --gateway-only --port 8765
```

Example MCP client config (Claude Desktop / Cursor):

```json
{
  "mcpServers": {
    "android-camera": {
      "command": "python",
      "args": ["/absolute/path/to/android-camera-mcp/server/main.py", "--port", "8765"]
    }
  }
}
```

### 2. Android app

- Build the debug APK with GitHub Actions (push to `main`/`develop`) or locally:

```bash
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

- Install on a phone (Android 10+).
- Grant **Camera** permission.
- Enter the LAN IP of the machine running the gateway and port `8765`.
- Tap **Connect**. The app registers itself and waits for capture commands.
- Use **Test Capture** to verify the camera works locally.

### 3. Capture from an AI agent

Once the phone is connected:

1. Call `camera_list` → see your device_id.
2. Call `camera_capture` with that device_id → receive a JPEG image.

## Repository layout

```
android-camera-mcp/
├── README.md
├── PROJECT_CONTEXT.md
├── docs/                     # Architecture, protocol, MCP tools, roadmap…
├── .github/workflows/
│   └── android-apk.yml       # Builds & uploads debug APK artifact
├── app/                      # Android Camera Agent (Kotlin)
├── gradle/ / gradlew
├── server/                   # Python Gateway + MCP server
│   ├── main.py
│   ├── gateway/
│   ├── mcp_server/
│   ├── protocol/
│   └── requirements.txt
└── …
```

## Protocol (summary)

- **Transport**: TCP, Android initiates the connection.
- **Framing**: 4-byte big-endian length + 1-byte kind (`0x01` JSON, `0x02` JPEG) + payload.
- **Registration**: Android sends a `register` message with device_id and capabilities.
- **Commands**: Gateway sends `command` with `request_id` + `action` + `params`.
- **Responses**: Android replies with matching `request_id`; for `capture`, a binary JPEG frame follows.

Full details: [docs/PROTOCOL.md](docs/PROTOCOL.md).

## MVP success criteria (current)

- [x] Android app connects to configurable gateway host/port
- [x] Device registers and reports camera capabilities
- [x] Server can request one JPEG snapshot
- [x] Android returns framed JPEG + correlated response
- [x] MCP client can list devices and request a snapshot
- [x] GitHub Actions builds a debug APK and uploads it as an artifact
- [x] App reconnects after transient network interruption (exponential backoff)
- [x] Camera is released cleanly when the service stops

## Out of scope for this MVP

- Cloud relay / internet access
- Multi-user auth / pairing tokens (planned Phase 4)
- Continuous high-FPS streaming (basic start/stop stubs only)
- Play Store / production signing

## License

MIT (or choose your own when you publish the repo).
