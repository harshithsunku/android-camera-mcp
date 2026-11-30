# Device Protocol (v1)

## Transport

- TCP, initiated by Android.
- Persistent connection.
- All messages use explicit framing.
- Control messages are UTF-8 JSON.
- Image data is binary JPEG.
- TCP reads may split or combine frames; decoders buffer until a complete frame is available.

## Frame envelope

```text
+----------------------+-----------------------------+
| 4-byte unsigned len  | len bytes payload            |
| network byte order   |                              |
+----------------------+-----------------------------+
```

The payload begins with a 1-byte message kind:

- `0x01`: UTF-8 JSON control message.
- `0x02`: binary JPEG payload.

Maximum frame size is 20 MiB. A length of 0, a length above the maximum, or an
unknown kind byte means the stream is out of sync. The receiver closes the
connection; Android then reconnects with a clean stream.

## Registration

```json
{
  "type": "register",
  "protocol_version": 1,
  "device_id": "android-<ANDROID_ID>",
  "device_name": "Pixel 8",
  "app_version": "0.2.0",
  "platform": "android",
  "capabilities": {
    "camera_ids": ["0", "1"],
    "active_camera_id": "0",
    "image_formats": ["jpeg"],
    "controls": ["zoom", "torch", "flash", "autofocus", "manual_focus", "exposure"],
    "zoom_range": {"min": 0.6, "max": 10.0},
    "exposure_compensation_range": {"min": -12, "max": 12, "step_ev": 0.1667},
    "max_jpeg_width": 4080,
    "max_jpeg_height": 3072,
    "cameras": [
      {
        "id": "0",
        "facing": "back",
        "controls": ["zoom", "torch", "flash", "autofocus", "manual_focus", "exposure"],
        "flash": true,
        "zoom_range": {"min": 0.6, "max": 10.0},
        "exposure_compensation_range": {"min": -12, "max": 12, "step_ev": 0.1667},
        "autofocus": true,
        "manual_focus": true,
        "focal_lengths_mm": [6.9],
        "max_jpeg_width": 4080,
        "max_jpeg_height": 3072
      }
    ]
  }
}
```

- `cameras` lists every camera CameraX can open; each id can be passed to `select_camera`.
- The top-level `controls`, `zoom_range`, `exposure_compensation_range` and
  `max_jpeg_*` describe the **active** camera only.
- Re-registering on the same connection updates the entry. Registering the same
  `device_id` on a new connection replaces and closes the old connection.

The gateway acknowledges with:

```json
{"type": "response", "request_id": "register", "success": true, "data": {"message": "registered"}}
```

## Capabilities update

Sent by Android after the active camera changes (`select_camera`, or `capture` with a different `camera_id`):

```json
{"type": "capabilities", "device_id": "android-…", "camera_id": "1", "capabilities": { … same shape as in register … }}
```

## Heartbeat

Android sends every 10 s:

```json
{"type": "heartbeat", "device_id": "android-…", "timestamp_ms": 1764460800000}
```

The gateway answers each one:

```json
{"type": "heartbeat_ack", "timestamp_ms": 1764460800000}
```

- Android closes and reconnects if it receives nothing for 35 s (except while it
  is still uploading a large frame, up to 120 s).
- The gateway closes a connection that sends nothing for 45 s.

## Command

```json
{
  "type": "command",
  "request_id": "req-3f2a9c1b7d4e",
  "action": "capture",
  "params": {
    "camera_id": "0",
    "quality": 90,
    "max_dimension": 1600
  }
}
```

### Actions

| Action | Params | Response data |
|---|---|---|
| `get_status` | – | `state`, `device_id`, `camera_id` |
| `capture` | `quality` 1–100, `max_dimension`, `width`, `height`, `camera_id`, `zoom_ratio`, `torch`, `flash_mode`, `focus_mode`, `exposure_compensation` (all optional) | `mime_type`, `width`, `height`, `camera_id`, `payload_follows: true` |
| `set_zoom` | `zoom_ratio` (required) | `zoom_ratio` applied after clamping |
| `set_torch` | `enabled` | `enabled` |
| `set_flash` | `mode`: off / auto / on | `mode` |
| `set_focus` | `mode`: continuous / auto / manual, `distance` 0.0 (infinity) – 1.0 (closest) for manual | `mode`, plus `focused` (auto) or `distance`, `diopters` (manual) |
| `set_exposure` | `exposure_compensation` (EV steps, 0 = neutral) | `exposure_compensation` applied after clamping |
| `select_camera` | `camera_id` (required) | `camera_id`, `capabilities` |

Capture sizing: `max_dimension`, `width` and `height` are upper bounds. The
image keeps its aspect ratio and is never upscaled. Pixels are rotated upright
on the phone, so the JPEG does not rely on an EXIF orientation tag. `quality`
applies when the image is re-encoded (resized or rotated); an untouched sensor
JPEG is sent as-is.

A control the active camera does not support returns `UNSUPPORTED_CONTROL`.

## Response

```json
{
  "type": "response",
  "request_id": "req-3f2a9c1b7d4e",
  "success": true,
  "data": {
    "mime_type": "image/jpeg",
    "width": 1600,
    "height": 1200,
    "camera_id": "0",
    "payload_follows": true
  }
}
```

When `payload_follows` is true, the **next frame on the same connection** is
the JPEG. Android writes both frames under one lock, so no other frame can sit
between them. The gateway completes the request only when the JPEG has arrived;
a JPEG that arrives after its request timed out is discarded and never attached
to a later request.

## Error response

```json
{
  "type": "response",
  "request_id": "req-3f2a9c1b7d4e",
  "success": false,
  "error": {"code": "CAMERA_BUSY", "message": "Camera is currently processing another request"}
}
```

Error codes:
- `CAMERA_PERMISSION_DENIED`
- `CAMERA_UNAVAILABLE`
- `CAMERA_BUSY`
- `UNSUPPORTED_CONTROL`
- `INVALID_ARGUMENT`
- `CAPTURE_FAILED`
- `UNKNOWN_ACTION`
- `INTERNAL_ERROR`

Gateway-side codes returned to MCP: `REQUEST_TIMEOUT`, `RATE_LIMITED`,
`DEVICE_OFFLINE`, `DEVICE_DISCONNECTED`.

## Streaming

Not implemented. Planned shape (Phase 3): per-frame JSON metadata with
`stream_id`, `sequence`, timestamp, dimensions and MIME type, followed by a JPEG
frame; bounded queues with frame dropping.

## Protocol requirements

- Every command has a unique request ID; every response echoes it.
- Responses and JPEG payloads are only accepted from the connection the command was sent on.
- Validate action names and parameter ranges on Android and gateway.
- Do not trust device-supplied dimensions or payload lengths without validation.
- No authentication: run only on a trusted LAN.
