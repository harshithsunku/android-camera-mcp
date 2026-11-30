# Device Protocol (Draft v0.1)

## Transport

- TCP, initiated by Android.
- Persistent connection.
- All messages use explicit framing.
- Control messages are UTF-8 JSON.
- Image data is binary JPEG.
- TCP reads may split or combine frames; decoder must buffer until a complete frame is available.

## Frame envelope

Proposed wire format:

```text
+----------------------+-----------------------------+
| 4-byte unsigned len  | len bytes payload            |
| network byte order   |                              |
+----------------------+-----------------------------+
```

The payload begins with a 1-byte message kind:

- `0x01`: UTF-8 JSON control message.
- `0x02`: binary JPEG payload.

For JPEG payloads, correlate the image with a preceding JSON response containing the `request_id`. A future protocol revision may use a binary envelope with request ID and metadata.

Set a conservative maximum frame size (for example 20 MiB for still images) and reject larger frames before allocating memory. Tune based on target devices and resolution.

## Registration

```json
{
  "type": "register",
  "protocol_version": 1,
  "device_id": "stable-installation-id",
  "device_name": "Android Camera",
  "app_version": "0.1.0",
  "platform": "android",
  "capabilities": {
    "camera_ids": ["0", "1"],
    "controls": ["zoom", "autofocus", "torch"],
    "image_formats": ["jpeg"],
    "max_jpeg_width": 4000,
    "max_jpeg_height": 3000
  }
}
```

Only advertise controls that the selected camera actually supports.

## Command

```json
{
  "type": "command",
  "request_id": "req-000042",
  "action": "capture",
  "params": {
    "camera_id": "0",
    "quality": 92,
    "width": 1920,
    "height": 1080
  }
}
```

## Response

```json
{
  "type": "response",
  "request_id": "req-000042",
  "success": true,
  "data": {
    "mime_type": "image/jpeg",
    "width": 1920,
    "height": 1080,
    "payload_follows": true
  }
}
```

The next binary frame carries the JPEG payload. The gateway associates it with the pending request.

## Error response

```json
{
  "type": "response",
  "request_id": "req-000042",
  "success": false,
  "error": {
    "code": "CAMERA_BUSY",
    "message": "Camera is currently processing another request"
  }
}
```

Suggested error codes:
- `CAMERA_PERMISSION_DENIED`
- `CAMERA_UNAVAILABLE`
- `CAMERA_BUSY`
- `UNSUPPORTED_CONTROL`
- `INVALID_ARGUMENT`
- `CAPTURE_FAILED`
- `REQUEST_TIMEOUT`
- `PAYLOAD_TOO_LARGE`
- `INTERNAL_ERROR`

## Initial actions

- `get_status`
- `capture`
- `set_zoom`
- `set_focus`
- `set_exposure`
- `set_torch`
- `select_camera`
- `stream_start`
- `stream_stop`

## Streaming frame metadata

For each stream frame, send a JSON metadata message containing `stream_id`, `sequence`, timestamp, dimensions and MIME type, followed by a JPEG binary frame. Keep queues bounded and allow frame dropping.

## Protocol requirements

- Every command has a unique request ID.
- Every response echoes the request ID.
- Validate action names and parameter ranges on Android and gateway.
- Unknown protocol versions must fail gracefully.
- Do not trust device-supplied dimensions or payload lengths without validation.
- Authentication/pairing should be added before exposing the listener beyond a trusted isolated LAN.
