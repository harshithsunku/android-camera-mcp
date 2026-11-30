# Server – Camera Gateway + MCP

Python implementation of the Camera Gateway (TCP) and MCP server.

## Requirements

- Python 3.10+
- Dependencies in `requirements.txt` / `pyproject.toml`

## Run

```bash
pip install -r requirements.txt

# Combined: TCP gateway + MCP over stdio
python main.py --host 0.0.0.0 --port 8765

# Gateway only (no MCP)
python main.py --gateway-only --port 8765 -v
```

## MCP tools

| Tool | Description |
|------|-------------|
| `camera_list` | List connected Android agents |
| `camera_info` | Detailed capabilities of one device |
| `camera_capture` | Take a JPEG still (returns image content) |
| `camera_set_zoom` | Set zoom ratio |
| `camera_set_torch` | Enable/disable torch |
| `camera_stream_start` / `camera_stream_stop` | Temporary stream (stub in MVP) |

## Development notes

- Device protocol framing lives in `protocol/`.
- Registry + request correlation in `gateway/`.
- MCP tool wrappers in `mcp_server/tools.py`.
- The gateway and MCP share the same process and `GatewayServer` instance.
