# Architecture

## Components

### 1. Android Camera Agent

A Kotlin Android app. The app owns the physical camera session and maintains an outbound TCP connection to the gateway.

Suggested internal layers:

- `ui`: connection settings, device status, camera permission and manual test capture.
- `camera`: camera enumeration, capability model, capture session and controls.
- `transport`: TCP connection, framing, JSON codec, reconnect policy.
- `agent`: command dispatcher and registration/heartbeat.
- `service`: foreground service for sustained operation when needed.

Keep camera API calls on a controlled executor/thread. Do not let socket callbacks directly mutate camera state.

### 2. Camera Gateway

A server process that accepts agent connections and presents a stable device abstraction.

Suggested modules:

- `transport`: TCP listener and frame decoder.
- `registry`: connected devices, capabilities, last-seen and status.
- `session`: request correlation, timeout and cancellation.
- `media`: JPEG frame storage/forwarding and optional stream queue.
- `api`: internal interface consumed by MCP tools.

### 3. MCP Server

Expose a narrow, predictable set of tools. The MCP server calls the gateway API; it should not know the details of TCP framing.

## Hybrid acquisition lifecycle

```text
IDLE
  │ AI requests snapshot
  ▼
CAPTURE_REQUESTED -> CAPTURING -> IMAGE_RETURNED -> IDLE

IDLE
  │ AI requests preview
  ▼
STREAM_STARTING -> STREAMING -> STREAM_STOPPING -> IDLE
```

The gateway should reject or queue conflicting operations according to a documented per-device policy.

## Snapshot path

1. MCP client calls `camera_capture(device_id, options)`.
2. MCP server validates the device and arguments.
3. Gateway creates a unique request ID and sends a capture command.
4. Android checks camera availability and applies supported options.
5. Android captures JPEG.
6. Android sends a response followed by a binary image frame (or a single typed response envelope with binary payload).
7. Gateway validates payload length and image type.
8. MCP server returns the image as MCP image content.

## Streaming path

- `camera_stream_start` sets target frame rate and quality limits.
- Android emits frames only while stream state is active.
- Gateway uses a bounded queue; if the consumer is slow, drop stale frames rather than allowing unbounded memory growth.
- `camera_stream_stop` is idempotent.
- Add maximum stream duration and frame-rate limits in the gateway.

## Reliability

- Heartbeat/ping interval and timeout should be configurable.
- Reconnect with exponential backoff and jitter.
- On reconnect, re-register capabilities and current status.
- Use a per-device command queue and command timeout.
- Treat late responses as stale and discard safely.
- Limit maximum payload size before allocating buffers.
- Close camera and socket resources deterministically.

## Deployment

For initial development, gateway and MCP server can run on the same LAN machine. The Android app connects to a manually configured host/port. Later options include mDNS discovery and a small pairing UI.
