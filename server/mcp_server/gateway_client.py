"""Client for the gateway's local control API (see gateway/api.py).

Exposes the same async methods as GatewayServer, so the MCP tools do not
care whether they talk to a gateway in another process.
"""

from __future__ import annotations

import asyncio
import base64
import itertools
import json
from typing import Any, Dict, List, Optional

from protocol.framing import FrameDecoder, FrameEncoder, MessageKind

API_MAX_FRAME_SIZE = 64 * 1024 * 1024
# Extra time on top of the device command timeout for local hops.
_TIMEOUT_MARGIN_S = 10.0


class GatewayUnavailable(Exception):
    """The gateway daemon is not running or not reachable."""


class GatewayClient:
    def __init__(self, host: str = "127.0.0.1", port: int = 8766, connect_timeout: float = 3.0):
        self.host = host
        self.port = port
        self.connect_timeout = connect_timeout
        self._ids = itertools.count(1)

    async def _call(self, method: str, params: Dict[str, Any], timeout: float) -> Any:
        try:
            reader, writer = await asyncio.wait_for(
                asyncio.open_connection(self.host, self.port),
                timeout=self.connect_timeout,
            )
        except (OSError, asyncio.TimeoutError) as e:
            raise GatewayUnavailable(
                f"Cannot reach the camera gateway at {self.host}:{self.port} ({e}). "
                "Start it with: python main.py gateway"
            ) from e

        req = {"id": next(self._ids), "method": method, "params": params}
        try:
            writer.write(
                FrameEncoder.encode_json(
                    json.dumps(req, separators=(",", ":")).encode("utf-8"),
                    max_size=API_MAX_FRAME_SIZE,
                )
            )
            await writer.drain()
            resp = await asyncio.wait_for(self._read_one(reader), timeout=timeout)
        except asyncio.TimeoutError as e:
            raise GatewayUnavailable(
                f"Gateway did not answer '{method}' within {timeout:.0f}s"
            ) from e
        except (OSError, EOFError) as e:
            raise GatewayUnavailable(f"Gateway connection failed: {e}") from e
        finally:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass

        if not resp.get("ok"):
            err = resp.get("error") or {}
            raise RuntimeError(err.get("message", "gateway API error"))
        return resp.get("result")

    @staticmethod
    async def _read_one(reader: asyncio.StreamReader) -> Dict[str, Any]:
        decoder = FrameDecoder(API_MAX_FRAME_SIZE)
        while True:
            data = await reader.read(65536)
            if not data:
                raise EOFError("gateway closed the connection")
            decoder.feed(data)
            frame = decoder.decode_one()
            if frame is not None:
                kind, content = frame
                if kind != MessageKind.JSON:
                    raise EOFError("unexpected frame kind from gateway")
                return json.loads(content.decode("utf-8"))

    @staticmethod
    def _decode_result(result: Dict[str, Any]) -> Dict[str, Any]:
        b64 = result.pop("image_b64", None)
        result["image"] = base64.b64decode(b64) if b64 else None
        return result

    # ---- Same surface as GatewayServer ----

    async def list_devices(self) -> List[Dict[str, Any]]:
        return await self._call("list_devices", {}, timeout=_TIMEOUT_MARGIN_S)

    async def get_device(self, device_id: str) -> Optional[Dict[str, Any]]:
        return await self._call(
            "get_device", {"device_id": device_id}, timeout=_TIMEOUT_MARGIN_S
        )

    async def capture(self, device_id: str, timeout: float = 45.0, **kwargs: Any) -> Dict[str, Any]:
        params = {k: v for k, v in kwargs.items() if v is not None}
        params["device_id"] = device_id
        params["timeout"] = timeout
        result = await self._call("capture", params, timeout=timeout + _TIMEOUT_MARGIN_S)
        return self._decode_result(result)

    async def send_command(
        self,
        device_id: str,
        action: str,
        params: Optional[Dict[str, Any]] = None,
        timeout: float = 30.0,
    ) -> Dict[str, Any]:
        result = await self._call(
            "send_command",
            {
                "device_id": device_id,
                "action": action,
                "params": params or {},
                "timeout": timeout,
            },
            timeout=timeout + _TIMEOUT_MARGIN_S,
        )
        return self._decode_result(result)
