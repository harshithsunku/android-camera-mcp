# MCP Tool Contract

The MCP server is the AI-facing interface. Tools below match the implemented Python MCP server.

## Resilience (important for agents)

- **Rate limiting**: minimum ~1.5s between captures per device; max 2 in-flight commands.
- **Spam rejection**: excess requests return `RATE_LIMITED`; do not retry in a tight loop.
- **Offline / timeout**: `DEVICE_OFFLINE` or `REQUEST_TIMEOUT` means the phone is unreachable; wait and use `camera_list` again.
- **Gateway down**: `GATEWAY_UNAVAILABLE` means the gateway daemon (`python main.py gateway`) is not running.
- **No auto-retry storm**: the gateway does not re-queue failed captures.

## Device tools

### `camera_list`
Connected agents, online/stale status, active camera, camera ids with facing, and controls of the active camera.

### `camera_info`
Input: `device_id`
Full capabilities: per-camera zoom range, exposure range, flash, autofocus,
manual focus, focal lengths, max JPEG size; plus pending command count and last_seen.

## Capture tools

### `camera_capture`
Inputs:
- `device_id` (required)
- `camera_id`: switch to this camera first
- `max_dimension` (default 1600, long edge; `0` = full sensor size)
- `width`, `height`: extra upper bounds; aspect ratio is kept, never upscaled
- `jpeg_quality` (1–100)
- `zoom_ratio`, `torch`, `flash_mode` (`off|auto|on`)
- `focus_mode` (`auto|continuous`), `exposure_compensation`

Returns a text line with size and camera id, plus the image. Subject to rate limits.

### `camera_preview`
One 640 px snapshot (same rate limit as capture). Not a stream.

## Camera controls

All controls apply to the active camera. Unsupported ones return `UNSUPPORTED_CONTROL`.

| Tool | Purpose |
|------|---------|
| `camera_set_zoom` | Zoom ratio, clamped to `zoom_range` (may be < 1.0 on ultra-wide capable cameras) |
| `camera_set_torch` | Continuous torch on/off |
| `camera_set_flash` | Flash mode for later captures |
| `camera_set_focus` | `continuous`, `auto` (one scan), or `manual` with `distance` 0.0 (infinity) – 1.0 (closest) |
| `camera_set_exposure` | EV compensation steps; omit to reset to 0 |
| `camera_select_lens` | Switch active camera by id from `camera_info` |

## Streaming

Not available yet. Use `camera_preview` / `camera_capture`.

## Error codes agents should handle

- `RATE_LIMITED` – slow down
- `CAMERA_BUSY` – wait for current op
- `DEVICE_OFFLINE` / `DEVICE_DISCONNECTED` – phone unreachable
- `REQUEST_TIMEOUT` – slow network or stuck camera
- `GATEWAY_UNAVAILABLE` – gateway daemon not running
- `UNSUPPORTED_CONTROL` / `INVALID_ARGUMENT`
- `CAPTURE_FAILED` / `CAMERA_UNAVAILABLE` / `CAMERA_PERMISSION_DENIED`
