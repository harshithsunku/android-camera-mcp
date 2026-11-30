"""TCP Gateway that accepts Android Camera Agent connections.

Resilience design:
- MCP tools never block on a dead socket forever (hard timeouts).
- Per-device rate limiting prevents AI spam from crashing the phone.
- Devices without recent heartbeat are marked offline; commands fail fast.
- Capture and control share a per-device in-flight budget.
"""

from __future__ import annotations

import asyncio
import logging
import time
from typing import Any, Dict, Optional

from protocol.framing import FrameDecoder, FrameEncoder, MessageKind
from protocol.messages import (
    CommandMessage,
    ErrorCodes,
    parse_control,
    to_json_bytes,
)

from .rate_limit import RateLimiter
from .registry import DeviceInfo, DeviceRegistry
from .session import SessionManager

logger = logging.getLogger("gateway")

# If no heartbeat / any message for this long, treat as offline for new commands
HEARTBEAT_STALE_S = 45.0


class GatewayServer:
    """Accepts outbound TCP connections from Android agents and brokers commands."""

    def __init__(
        self,
        host: str = "0.0.0.0",
        port: int = 8765,
        registry: Optional[DeviceRegistry] = None,
        sessions: Optional[SessionManager] = None,
        rate_limiter: Optional[RateLimiter] = None,
        min_capture_interval_s: float = 1.5,
        max_pending_per_device: int = 2,
    ):
        self.host = host
        self.port = port
        self.registry = registry or DeviceRegistry()
        self.sessions = sessions or SessionManager()
        self.rate_limiter = rate_limiter or RateLimiter(
            min_capture_interval_s=min_capture_interval_s,
            max_pending=max_pending_per_device,
        )
        self._server: Optional[asyncio.AbstractServer] = None
        self._pending_images: Dict[str, bytes] = {}
        self._janitor_task: Optional[asyncio.Task] = None

    async def start(self) -> None:
        self._server = await asyncio.start_server(
            self._handle_client,
            self.host,
            self.port,
        )
        addrs = ", ".join(str(s.getsockname()) for s in self._server.sockets or [])
        logger.info("Camera Gateway listening on %s", addrs)
        self._janitor_task = asyncio.create_task(self._janitor())

    async def stop(self) -> None:
        if self._janitor_task:
            self._janitor_task.cancel()
            try:
                await self._janitor_task
            except asyncio.CancelledError:
                pass
            self._janitor_task = None
        if self._server:
            self._server.close()
            await self._server.wait_closed()
            self._server = None
        logger.info("Camera Gateway stopped")

    async def _janitor(self) -> None:
        """Periodic cleanup of expired requests."""
        while True:
            try:
                await asyncio.sleep(10)
                n = await self.sessions.purge_expired()
                if n:
                    logger.debug("Purged %d expired pending requests", n)
            except asyncio.CancelledError:
                raise
            except Exception:
                logger.exception("Janitor error")

    async def _handle_client(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        peer = writer.get_extra_info("peername")
        logger.info("New connection from %s", peer)
        decoder = FrameDecoder()
        device_id: Optional[str] = None

        try:
            while True:
                data = await reader.read(65536)
                if not data:
                    break
                decoder.feed(data)

                while True:
                    try:
                        frame = decoder.decode_one()
                    except ValueError as e:
                        logger.warning("Frame error from %s: %s", peer, e)
                        break
                    if frame is None:
                        break

                    kind, content = frame
                    if kind == MessageKind.JSON:
                        new_id = await self._on_control(content, reader, writer)
                        if new_id and not device_id:
                            device_id = new_id
                    elif kind == MessageKind.JPEG:
                        if device_id:
                            self._pending_images[device_id] = content
                            logger.debug(
                                "Received JPEG %d bytes from %s",
                                len(content),
                                device_id,
                            )
        except asyncio.CancelledError:
            raise
        except Exception as e:
            logger.exception("Client handler error for %s: %s", peer, e)
        finally:
            if device_id:
                await self.sessions.cancel_for_device(device_id)
                await self.registry.unregister(device_id)
                await self.rate_limiter.reset(device_id)
                self._pending_images.pop(device_id, None)
                logger.info("Device %s disconnected", device_id)
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass

    async def _on_control(
        self,
        content: bytes,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> Optional[str]:
        try:
            msg = parse_control(content)
        except Exception as e:
            logger.warning("Invalid JSON control: %s", e)
            return None

        msg_type = msg.get("type")
        if msg_type == "register":
            return await self._handle_register(msg, reader, writer)
        elif msg_type == "response":
            await self._handle_response(msg)
        elif msg_type == "heartbeat":
            did = msg.get("device_id")
            if did:
                await self.registry.touch(did)
        elif msg_type == "status":
            did = msg.get("device_id")
            if did:
                await self.registry.update_state(
                    did,
                    state=msg.get("state"),
                    camera_id=msg.get("camera_id"),
                    stream_id=msg.get("stream_id"),
                )
        else:
            logger.debug("Unhandled control type: %s", msg_type)
        return None

    async def _handle_register(
        self,
        msg: Dict[str, Any],
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> Optional[str]:
        device_id = msg.get("device_id")
        if not device_id:
            logger.warning("Register without device_id")
            return None

        info = DeviceInfo(
            device_id=device_id,
            device_name=msg.get("device_name", "Android Camera"),
            app_version=msg.get("app_version", "0.0.0"),
            platform=msg.get("platform", "android"),
            capabilities=msg.get("capabilities") or {},
            protocol_version=int(msg.get("protocol_version", 1)),
            connected_at=time.time(),
            last_seen=time.time(),
            writer=writer,
            reader=reader,
        )
        await self.registry.register(info)
        logger.info(
            "Registered device %s (%s) caps=%s",
            device_id,
            info.device_name,
            list((info.capabilities or {}).keys()),
        )

        ack = {
            "type": "response",
            "request_id": "register",
            "success": True,
            "data": {"message": "registered"},
        }
        try:
            frame = FrameEncoder.encode_json(to_json_bytes(ack))
            writer.write(frame)
            await writer.drain()
        except Exception as e:
            logger.warning("Failed to send register ack: %s", e)
        return device_id

    async def _handle_response(self, msg: Dict[str, Any]) -> None:
        request_id = msg.get("request_id")
        if not request_id:
            return
        success = bool(msg.get("success"))
        data = msg.get("data")
        error = msg.get("error")
        await self.sessions.complete(
            request_id=request_id,
            success=success,
            data=data,
            error=error,
            image=None,
        )

    # ---- Public API used by MCP tools ----

    async def list_devices(self) -> list:
        devices = await self.registry.list_devices()
        now = time.time()
        for d in devices:
            last = d.get("last_seen") or 0
            d["online"] = (now - last) < HEARTBEAT_STALE_S
            d["stale_seconds"] = round(now - last, 1) if last else None
        return devices

    async def get_device(self, device_id: str) -> Optional[Dict[str, Any]]:
        dev = await self.registry.get(device_id)
        if not dev:
            return None
        pub = dev.to_public()
        now = time.time()
        pub["online"] = (now - dev.last_seen) < HEARTBEAT_STALE_S
        pub["stale_seconds"] = round(now - dev.last_seen, 1)
        pub["pending_commands"] = await self.sessions.pending_count(device_id)
        return pub

    def _device_reachable(self, dev: DeviceInfo) -> tuple[bool, str]:
        if not dev.writer or dev.writer.is_closing():
            return False, "TCP connection is closed"
        age = time.time() - dev.last_seen
        if age > HEARTBEAT_STALE_S:
            return (
                False,
                f"No heartbeat for {age:.0f}s (stale threshold {HEARTBEAT_STALE_S:.0f}s). "
                "Phone may be offline or network is down.",
            )
        return True, ""

    async def send_command(
        self,
        device_id: str,
        action: str,
        params: Optional[Dict[str, Any]] = None,
        timeout: float = 30.0,
        was_capture: bool = False,
    ) -> Dict[str, Any]:
        """Send a command with rate limiting and fail-fast offline checks.

        MCP layer always gets a structured result; it never hangs indefinitely.
        """
        dev = await self.registry.get(device_id)
        if not dev:
            return {
                "success": False,
                "data": None,
                "error": {
                    "code": ErrorCodes.CAMERA_UNAVAILABLE,
                    "message": f"Device '{device_id}' is not registered. Call camera_list.",
                },
                "image": None,
            }

        ok, reason = self._device_reachable(dev)
        if not ok:
            return {
                "success": False,
                "data": None,
                "error": {
                    "code": "DEVICE_OFFLINE",
                    "message": reason,
                },
                "image": None,
            }

        # Rate limit
        if was_capture:
            allowed, reason = await self.rate_limiter.acquire_capture(device_id)
        else:
            allowed, reason = await self.rate_limiter.acquire_control(device_id)
        if not allowed:
            return {
                "success": False,
                "data": None,
                "error": {
                    "code": "RATE_LIMITED",
                    "message": reason,
                },
                "image": None,
            }

        pending = await self.sessions.create(
            device_id, action, timeout=timeout, was_capture=was_capture
        )
        cmd = CommandMessage(
            request_id=pending.request_id,
            action=action,
            params=params or {},
        )
        success = False
        try:
            frame = FrameEncoder.encode_json(to_json_bytes(cmd))
            dev.writer.write(frame)
            await dev.writer.drain()
        except Exception as e:
            await self.sessions.complete(
                pending.request_id,
                success=False,
                error={
                    "code": ErrorCodes.INTERNAL_ERROR,
                    "message": f"Write failed: {e}",
                },
            )
            await self.rate_limiter.release(
                device_id, was_capture=was_capture, success=False
            )
            return {
                "success": False,
                "data": None,
                "error": {
                    "code": ErrorCodes.INTERNAL_ERROR,
                    "message": str(e),
                },
                "image": None,
            }

        try:
            result = await self.sessions.wait(pending, timeout=timeout)
            success = bool(result.get("success"))

            if success and result.get("data", {}).get("payload_follows"):
                for _ in range(40):  # up to ~2s for slow links
                    img = self._pending_images.pop(device_id, None)
                    if img:
                        result["image"] = img
                        break
                    await asyncio.sleep(0.05)
            return result
        finally:
            await self.rate_limiter.release(
                device_id, was_capture=was_capture, success=success
            )

    async def capture(
        self,
        device_id: str,
        camera_id: Optional[str] = None,
        width: Optional[int] = None,
        height: Optional[int] = None,
        jpeg_quality: int = 90,
        zoom_ratio: Optional[float] = None,
        torch: Optional[bool] = None,
        flash_mode: Optional[str] = None,
        focus_mode: Optional[str] = None,
        exposure_compensation: Optional[int] = None,
        timeout: float = 45.0,
    ) -> Dict[str, Any]:
        params: Dict[str, Any] = {"quality": max(1, min(100, jpeg_quality))}
        if camera_id is not None:
            params["camera_id"] = camera_id
        if width is not None:
            params["width"] = width
        if height is not None:
            params["height"] = height
        if zoom_ratio is not None:
            params["zoom_ratio"] = zoom_ratio
        if torch is not None:
            params["torch"] = torch
        if flash_mode is not None:
            params["flash_mode"] = flash_mode
        if focus_mode is not None:
            params["focus_mode"] = focus_mode
        if exposure_compensation is not None:
            params["exposure_compensation"] = exposure_compensation

        return await self.send_command(
            device_id,
            "capture",
            params=params,
            timeout=timeout,
            was_capture=True,
        )
