# MCP Tool Contract

The MCP server is the AI-facing interface. Tools below match the implemented Python MCP server.

## Resilience (important for agents)

- **Rate limiting**: minimum ~1.5s between captures per device; max 2 in-flight commands.
- **Spam rejection**: excess requests return `RATE_LIMITED` — do not retry in a tight loop.
- **Offline / timeout**: `DEVICE_OFFLINE` or `REQUEST_TIMEOUT` means the phone is unreachable; wait and use `camera_list` again.
- **No auto-retry storm**: gateway does not re-queue failed captures automatically.

## Device tools

### `camera_list`
Returns connected agents, online/stale status and advertised capabilities.

### `camera_info`
Input: `device_id`  
Returns capabilities, zoom/exposure ranges, pending command count, last_seen.

## Capture tools

### `camera_capture`
Inputs:
- `device_id` (required)
- `camera_id`, `width`, `height`, `jpeg_quality` (1–100)
- `zoom_ratio`, `torch`, `flash_mode` (`off|auto|on`)
- `focus_mode` (`auto|continuous|manual`), `exposure_compensation`

Returns image content + metadata. Subject to rate limits.

### `camera_preview`
One low-resolution snapshot (same limits as capture). Not a persistent stream.

## Camera controls

| Tool | Purpose |
|------|---------|
| `camera_set_zoom` | Zoom ratio (clamped on device) |
| `camera_set_torch` | Continuous torch on/off |
| `camera_set_flash` | Flash mode for next capture |
| `camera_set_focus` | AF mode / optional manual distance |
| `camera_set_exposure` | EV compensation or auto |
| `camera_select_lens` | Switch camera_id / facing |

## Streaming tools

### `camera_stream_start` / `camera_stream_stop`
Stubs for temporary low-FPS stream. Prefer capture/preview until full streaming lands.

## Error codes agents should handle

- `RATE_LIMITED` – slow down
- `CAMERA_BUSY` – wait for current op
- `DEVICE_OFFLINE` / `DEVICE_DISCONNECTED` – phone unreachable
- `REQUEST_TIMEOUT` – slow network or stuck camera
- `UNSUPPORTED_CONTROL` / `INVALID_ARGUMENT`
- `CAPTURE_FAILED` / `CAMERA_UNAVAILABLE` / `CAMERA_PERMISSION_DENIED`
