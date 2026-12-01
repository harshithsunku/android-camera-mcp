# Server – Camera Gateway + MCP

Python implementation of the Camera Gateway (TCP) and the MCP server.

## Requirements

- Python 3.10+
- `pip install -r requirements.txt` (MCP Python SDK 1.x, pinned `<2`)

## Run

```bash
# 1. Gateway daemon: phone listener on 0.0.0.0:8765, local API on 127.0.0.1:8766
python main.py gateway
python main.py gateway --port 8765 --api-port 8766 -v
python main.py gateway --log-file logs/gateway.log --min-capture-interval 1.5 --max-queue 4

# 2. MCP over stdio (started by the MCP client, one process per client)
python main.py mcp
python main.py            # same as "mcp"
```

## MCP tools

| Tool | Description |
|------|-------------|
| `camera_list` | List connected Android agents and their cameras |
| `camera_info` | Per-camera capabilities, active camera, stream, queue, pending commands |
| `camera_status` | Live phone state, battery and thermal status |
| `camera_capture` | JPEG still, default 1600 px long edge (`max_dimension=0` for full size) |
| `camera_preview` | Fast 640 px frame from the live feed to check framing |
| `camera_stream_start` | Temporary low-FPS stream (duration + idle auto-stop) |
| `camera_stream_frame` | Newest stream frame, optionally newer than `after_sequence` |
| `camera_stream_stop` | Stop the stream (idempotent) |
| `camera_set_zoom` | Zoom ratio on the active camera |
| `camera_set_torch` | Torch on/off |
| `camera_set_flash` | Flash mode off/auto/on |
| `camera_set_focus` | continuous / auto (one scan) / manual distance |
| `camera_set_exposure` | Exposure compensation in EV steps |
| `camera_select_lens` | Switch active camera by id |

## Tests

```bash
pip install pytest
python -m pytest -q
```

## Development notes

- Device protocol framing lives in `protocol/`.
- `gateway/server.py`: device connections, registry, request/JPEG correlation, preview fallback, streams, per-command timing log.
- `gateway/rate_limit.py`: per-device FIFO queue and capture cooldown (waits instead of rejecting).
- `gateway/stream.py`: stream state, newest-frame buffer, idle/duration expiry.
- `gateway/api.py`: local control API used by MCP processes.
- `mcp_server/gateway_client.py`: client for that API.
- `mcp_server/tools.py`: MCP tool wrappers.
