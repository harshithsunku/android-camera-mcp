"""TCP Gateway that accepts Android Camera Agent connections.

Resilience design:
- Every device connection is tracked as a DeviceConnection. Registry entries,
  pending requests and JPEG payloads are tied to the connection they came from,
  so a reconnect never loses the new registration and a late reply from an old
  socket is discarded.
- A capture completes only when its JPEG frame has arrived (or the request
  times out). No fixed "wait 2s for the image" window.
- A framing error closes the connection; Android reconnects with a clean stream.
- Connections that send nothing for HEARTBEAT_STALE_S are closed by the janitor.
- MCP callers always get a structured result and never wait forever.
"""

from __future__ import annotations

import asyncio
import logging
import time
from typing import Any, Dict, List, Optional, Set

from protocol.framing import FrameDecoder, FramingError, MessageKind
from protocol.messages import CommandMessage, ErrorCodes, parse_control

from .connection import AwaitingPayload, DeviceConnection
from .rate_limit import RateLimiter
from .registry import DeviceInfo, DeviceRegistry
from .session import SessionManager, error_result

logger = logging.getLogger("gateway")

# Android sends a heartbeat every 10s. A connection silent for this long is dead.
HEARTBEAT_STALE_S = 45.0
JANITOR_INTERVAL_S = 5.0

# Actions the Android agent implements. Anything else is rejected here.
ALLOWED_ACTIONS = {
    "get_status",
    "capture",
    "set_zoom",
    "set_focus",
    "set_exposure",
    "set_torch",
    "set_flash",
    "select_camera",
}

JPEG_MAGIC = b"\xff\xd8"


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
        self._janitor_task: Optional[asyncio.Task] = None
        self._connections: Set[DeviceConnection] = set()
        self._last_rx: Dict[DeviceConnection, float] = {}

    # ---- Lifecycle ----

    async def start(self) -> None:
        self._server = await asyncio.start_server(
            self._handle_client, self.host, self.port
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
            for conn in list(self._connections):
                await conn.close()
            await self._server.wait_closed()
            self._server = None
        logger.info("Camera Gateway stopped")

    async def _janitor(self) -> None:
        """Expire stale requests and close silent connections."""
        while True:
            try:
                await asyncio.sleep(JANITOR_INTERVAL_S)
                n = await self.sessions.purge_expired()
                if n:
                    logger.debug("Purged %d expired pending requests", n)
                now = time.time()
                for conn, last in list(self._last_rx.items()):
                    if now - last > HEARTBEAT_STALE_S and not conn.closing:
                        logger.info(
                            "Closing %s: nothing received for %.0fs", conn, now - last
                        )
                        await conn.close()
            except asyncio.CancelledError:
                raise
            except Exception:
                logger.exception("Janitor error")

    # ---- Device connection handling ----

    async def _handle_client(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        conn = DeviceConnection(
            reader=reader, writer=writer, peer=writer.get_extra_info("peername")
        )
        self._connections.add(conn)
        self._last_rx[conn] = time.time()
        logger.info("New connection %s", conn)
        decoder = FrameDecoder()

        try:
            while True:
                data = await reader.read(65536)
                if not data:
                    break
                self._last_rx[conn] = time.time()
                decoder.feed(data)
                while True:
                    frame = decoder.decode_one()
                    if frame is None:
                        break
                    kind, content = frame
                    if conn.device_id:
                        await self.registry.touch(conn.device_id, conn)
                    if kind == MessageKind.JSON:
                        await self._on_control(conn, content)
                    elif kind == MessageKind.JPEG:
                        await self._on_jpeg(conn, content)
        except FramingError as e:
            logger.warning("Framing error from %s, closing: %s", conn, e)
        except (ConnectionError, OSError) as e:
            logger.info("Connection %s lost: %s", conn, e)
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.exception("Client handler error for %s", conn)
        finally:
            await self._cleanup(conn)

    async def _cleanup(self, conn: DeviceConnection) -> None:
        self._connections.discard(conn)
        self._last_rx.pop(conn, None)
        await self.sessions.cancel_for_connection(conn)
        if conn.device_id:
            removed = await self.registry.unregister_if_current(conn.device_id, conn)
            if removed:
                await self.rate_limiter.reset(conn.device_id)
                logger.info("Device %s disconnected", conn.device_id)
            else:
                logger.info(
                    "Old connection %s closed; device is on a newer connection", conn
                )
        await conn.close()

    async def _on_control(self, conn: DeviceConnection, content: bytes) -> None:
        try:
            msg = parse_control(content)
        except Exception as e:
            logger.warning("Invalid JSON control from %s: %s", conn, e)
            return
        if not isinstance(msg, dict):
            logger.warning("JSON control from %s is not an object", conn)
            return

        msg_type = msg.get("type")
        if msg_type == "register":
            await self._handle_register(conn, msg)
            return
        if not conn.device_id:
            logger.debug("Ignoring %s from unregistered %s", msg_type, conn)
            return

        if msg_type == "response":
            await self._handle_response(conn, msg)
        elif msg_type == "heartbeat":
            try:
                await conn.send_json(
                    {"type": "heartbeat_ack", "timestamp_ms": msg.get("timestamp_ms")}
                )
            except Exception as e:
                logger.debug("Heartbeat ack to %s failed: %s", conn, e)
        elif msg_type == "status":
            await self.registry.update_state(
                conn.device_id,
                connection=conn,
                state=msg.get("state"),
                camera_id=msg.get("camera_id"),
                stream_id=msg.get("stream_id"),
            )
        elif msg_type == "capabilities":
            caps = msg.get("capabilities")
            await self.registry.update_state(
                conn.device_id,
                connection=conn,
                camera_id=msg.get("camera_id"),
                capabilities=caps if isinstance(caps, dict) else None,
            )
            logger.info(
                "Capabilities updated for %s (camera_id=%s)",
                conn.device_id,
                msg.get("camera_id"),
            )
        else:
            logger.debug("Unhandled control type from %s: %s", conn, msg_type)

    async def _handle_register(
        self, conn: DeviceConnection, msg: Dict[str, Any]
    ) -> None:
        device_id = msg.get("device_id")
        if not device_id or not isinstance(device_id, str):
            logger.warning("Register without device_id from %s", conn)
            return

        if conn.device_id and conn.device_id != device_id:
            await self.registry.unregister_if_current(conn.device_id, conn)

        caps = msg.get("capabilities")
        try:
            protocol_version = int(msg.get("protocol_version", 1))
        except (TypeError, ValueError):
            protocol_version = 1
        now = time.time()
        info = DeviceInfo(
            device_id=device_id,
            device_name=str(msg.get("device_name", "Android Camera")),
            app_version=str(msg.get("app_version", "0.0.0")),
            platform=str(msg.get("platform", "android")),
            capabilities=caps if isinstance(caps, dict) else {},
            protocol_version=protocol_version,
            connected_at=now,
            last_seen=now,
            camera_id=(caps or {}).get("active_camera_id") if isinstance(caps, dict) else None,
            connection=conn,
        )
        conn.device_id = device_id
        replaced = await self.registry.register(info)
        if replaced is not None:
            logger.info("Device %s reconnected; closing old %s", device_id, replaced)
            await replaced.close()

        logger.info(
            "Registered device %s (%s) on %s cameras=%s",
            device_id,
            info.device_name,
            conn,
            info.capabilities.get("camera_ids"),
        )
        try:
            await conn.send_json(
                {
                    "type": "response",
                    "request_id": "register",
                    "success": True,
                    "data": {"message": "registered"},
                }
            )
        except Exception as e:
            logger.warning("Failed to send register ack to %s: %s", conn, e)

    async def _handle_response(
        self, conn: DeviceConnection, msg: Dict[str, Any]
    ) -> None:
        request_id = msg.get("request_id")
        if not request_id:
            return
        success = bool(msg.get("success"))
        data = msg.get("data") if isinstance(msg.get("data"), dict) else {}
        error = msg.get("error") if isinstance(msg.get("error"), dict) else None

        if success and data.get("payload_follows"):
            prev = conn.awaiting_payload
            if prev is not None:
                await self.sessions.complete(
                    prev.request_id,
                    success=False,
                    error={
                        "code": ErrorCodes.CAPTURE_FAILED,
                        "message": "JPEG payload missing (protocol error)",
                    },
                    connection=conn,
                )
            # Even if the request already timed out, remember it so the
            # following JPEG frame is consumed and discarded.
            conn.awaiting_payload = AwaitingPayload(request_id=request_id, data=data)
            return

        done = await self.sessions.complete(
            request_id=request_id,
            success=success,
            data=data,
            error=error,
            connection=conn,
        )
        if done is None:
            logger.debug("Stale response %s from %s discarded", request_id, conn)

    async def _on_jpeg(self, conn: DeviceConnection, content: bytes) -> None:
        awaiting = conn.awaiting_payload
        conn.awaiting_payload = None
        if awaiting is None:
            logger.debug("Unexpected JPEG (%d bytes) from %s discarded", len(content), conn)
            return

        if not content.startswith(JPEG_MAGIC):
            done = await self.sessions.complete(
                awaiting.request_id,
                success=False,
                error={
                    "code": ErrorCodes.CAPTURE_FAILED,
                    "message": "Device payload is not a JPEG image",
                },
                connection=conn,
            )
        else:
            done = await self.sessions.complete(
                awaiting.request_id,
                success=True,
                data=awaiting.data,
                image=content,
                connection=conn,
            )
        if done is None:
            logger.info(
                "Late JPEG for %s (%d bytes) discarded; request already finished",
                awaiting.request_id,
                len(content),
            )
        else:
            logger.debug(
                "JPEG %d bytes for %s from %s", len(content), awaiting.request_id, conn
            )

    # ---- Public API (used by the internal API server / MCP tools) ----

    def _public(self, dev: DeviceInfo) -> Dict[str, Any]:
        pub = dev.to_public()
        age = time.time() - dev.last_seen
        pub["online"] = (
            dev.connection is not None
            and not dev.connection.closing
            and age < HEARTBEAT_STALE_S
        )
        pub["stale_seconds"] = round(age, 1)
        return pub

    async def list_devices(self) -> List[Dict[str, Any]]:
        return [self._public(d) for d in await self.registry.list_devices()]

    async def get_device(self, device_id: str) -> Optional[Dict[str, Any]]:
        dev = await self.registry.get(device_id)
        if not dev:
            return None
        pub = self._public(dev)
        pub["pending_commands"] = await self.sessions.pending_count(device_id)
        return pub

    def _device_reachable(self, dev: DeviceInfo) -> tuple[bool, str]:
        if dev.connection is None or dev.connection.closing:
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
        """Send a command with rate limiting and fail-fast offline checks."""
        if action not in ALLOWED_ACTIONS:
            return error_result(ErrorCodes.UNKNOWN_ACTION, f"Unknown action: {action}")

        dev = await self.registry.get(device_id)
        if not dev:
            return error_result(
                ErrorCodes.CAMERA_UNAVAILABLE,
                f"Device '{device_id}' is not registered. Call camera_list.",
            )

        ok, reason = self._device_reachable(dev)
        if not ok:
            return error_result(ErrorCodes.DEVICE_OFFLINE, reason)

        if was_capture:
            allowed, reason = await self.rate_limiter.acquire_capture(device_id)
        else:
            allowed, reason = await self.rate_limiter.acquire_control(device_id)
        if not allowed:
            return error_result(ErrorCodes.RATE_LIMITED, reason)

        conn = dev.connection
        success = False
        try:
            pending = await self.sessions.create(
                device_id,
                action,
                connection=conn,
                timeout=timeout,
                was_capture=was_capture,
            )
            cmd = CommandMessage(
                request_id=pending.request_id, action=action, params=params or {}
            )
            try:
                await conn.send_json(cmd)
            except Exception as e:
                await self.sessions.complete(pending.request_id, success=False)
                return error_result(ErrorCodes.INTERNAL_ERROR, f"Write failed: {e}")

            result = await self.sessions.wait(pending, timeout=timeout)
            success = bool(result.get("success"))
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
        max_dimension: Optional[int] = None,
        jpeg_quality: int = 90,
        zoom_ratio: Optional[float] = None,
        torch: Optional[bool] = None,
        flash_mode: Optional[str] = None,
        focus_mode: Optional[str] = None,
        exposure_compensation: Optional[int] = None,
        timeout: float = 45.0,
    ) -> Dict[str, Any]:
        """Capture a still. width/height/max_dimension are an upper bound; the
        phone downsizes while keeping the aspect ratio and never upscales."""
        params: Dict[str, Any] = {"quality": max(1, min(100, int(jpeg_quality)))}
        for name, value in (("width", width), ("height", height)):
            if value is not None:
                if int(value) <= 0:
                    return error_result(
                        ErrorCodes.INVALID_ARGUMENT, f"{name} must be positive"
                    )
                params[name] = int(value)
        if max_dimension is not None:
            if int(max_dimension) <= 0:
                return error_result(
                    ErrorCodes.INVALID_ARGUMENT, "max_dimension must be positive"
                )
            params["max_dimension"] = int(max_dimension)
        if camera_id is not None:
            params["camera_id"] = str(camera_id)
        if zoom_ratio is not None:
            params["zoom_ratio"] = float(zoom_ratio)
        if torch is not None:
            params["torch"] = bool(torch)
        if flash_mode is not None:
            params["flash_mode"] = flash_mode
        if focus_mode is not None:
            params["focus_mode"] = focus_mode
        if exposure_compensation is not None:
            params["exposure_compensation"] = int(exposure_compensation)

        return await self.send_command(
            device_id, "capture", params=params, timeout=timeout, was_capture=True
        )
