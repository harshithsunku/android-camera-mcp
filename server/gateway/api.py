"""Local control API that lets MCP processes talk to a running gateway.

The gateway runs as a long-lived daemon that owns the phone connections.
Each MCP client (Claude Desktop, Cursor, ...) starts its own lightweight
MCP stdio process, which forwards tool calls here. Restarting an MCP client
therefore never drops the phone connection, and several MCP clients can share
one gateway.

Transport: TCP on 127.0.0.1, same length-prefixed framing as the device
protocol, JSON frames only.

Request:  {"id": 1, "method": "capture", "params": {...}}
Response: {"id": 1, "ok": true, "result": {...}}
          {"id": 1, "ok": false, "error": {"code": "...", "message": "..."}}

Results containing an image carry it as base64 in "image_b64".
"""

from __future__ import annotations

import asyncio
import base64
import json
import logging
from typing import Any, Dict, Optional

from protocol.framing import FrameDecoder, FrameEncoder, FramingError, MessageKind

from .server import GatewayServer

logger = logging.getLogger("gateway.api")

API_MAX_FRAME_SIZE = 64 * 1024 * 1024
MAX_COMMAND_TIMEOUT_S = 120.0

_CAPTURE_KEYS = {
    "device_id",
    "camera_id",
    "width",
    "height",
    "max_dimension",
    "jpeg_quality",
    "zoom_ratio",
    "torch",
    "flash_mode",
    "focus_mode",
    "exposure_compensation",
    "timeout",
}


def encode_result(result: Dict[str, Any]) -> Dict[str, Any]:
    out = dict(result)
    image = out.pop("image", None)
    if image:
        out["image_b64"] = base64.b64encode(image).decode("ascii")
    return out


class ApiServer:
    def __init__(self, gateway: GatewayServer, host: str = "127.0.0.1", port: int = 8766):
        self.gateway = gateway
        self.host = host
        self.port = port
        self._server: Optional[asyncio.AbstractServer] = None

    async def start(self) -> None:
        self._server = await asyncio.start_server(self._handle, self.host, self.port)
        addrs = ", ".join(str(s.getsockname()) for s in self._server.sockets or [])
        logger.info("Gateway API listening on %s", addrs)

    async def stop(self) -> None:
        if self._server:
            self._server.close()
            await self._server.wait_closed()
            self._server = None

    async def _handle(
        self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter
    ) -> None:
        decoder = FrameDecoder(API_MAX_FRAME_SIZE)
        try:
            while True:
                data = await reader.read(65536)
                if not data:
                    break
                decoder.feed(data)
                while True:
                    frame = decoder.decode_one()
                    if frame is None:
                        break
                    kind, content = frame
                    if kind != MessageKind.JSON:
                        raise FramingError("API accepts JSON frames only")
                    response = await self._dispatch(content)
                    writer.write(
                        FrameEncoder.encode_json(
                            json.dumps(response, separators=(",", ":")).encode("utf-8"),
                            max_size=API_MAX_FRAME_SIZE,
                        )
                    )
                    await writer.drain()
        except FramingError as e:
            logger.warning("API framing error: %s", e)
        except (ConnectionError, OSError):
            pass
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.exception("API handler error")
        finally:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass

    async def _dispatch(self, content: bytes) -> Dict[str, Any]:
        req_id = None
        try:
            req = json.loads(content.decode("utf-8"))
            req_id = req.get("id")
            method = req.get("method")
            params = req.get("params") or {}
            if not isinstance(params, dict):
                raise ValueError("params must be an object")
            result = await self._call(method, params)
            return {"id": req_id, "ok": True, "result": result}
        except Exception as e:
            logger.debug("API request failed", exc_info=True)
            return {
                "id": req_id,
                "ok": False,
                "error": {"code": "API_ERROR", "message": f"{type(e).__name__}: {e}"},
            }

    async def _call(self, method: str, params: Dict[str, Any]) -> Any:
        gw = self.gateway
        if method == "list_devices":
            return await gw.list_devices()
        if method == "get_device":
            return await gw.get_device(str(params["device_id"]))
        if method == "capture":
            unknown = set(params) - _CAPTURE_KEYS
            if unknown:
                raise ValueError(f"Unknown capture params: {sorted(unknown)}")
            kwargs = dict(params)
            if "timeout" in kwargs:
                kwargs["timeout"] = min(float(kwargs["timeout"]), MAX_COMMAND_TIMEOUT_S)
            return encode_result(await gw.capture(**kwargs))
        if method == "send_command":
            timeout = min(float(params.get("timeout", 30.0)), MAX_COMMAND_TIMEOUT_S)
            cmd_params = params.get("params") or {}
            if not isinstance(cmd_params, dict):
                raise ValueError("params.params must be an object")
            return encode_result(
                await gw.send_command(
                    str(params["device_id"]),
                    str(params["action"]),
                    params=cmd_params,
                    timeout=timeout,
                )
            )
        raise ValueError(f"Unknown method: {method}")
