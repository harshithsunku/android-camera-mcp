"""MCP tool definitions for the Android Camera system.

Design goals for resilience:
- Every tool returns a clear text/image result; never hangs the AI on a dead phone.
- Capture is rate-limited server-side; spam is rejected with RATE_LIMITED.
- Advanced controls are capability-aware (phone reports what it supports).
"""

from __future__ import annotations

import base64
import json
import logging
from typing import Any, Dict, Optional

from mcp.server.fastmcp import FastMCP
from mcp.types import ImageContent, TextContent

from gateway.server import GatewayServer

logger = logging.getLogger("mcp_camera")


def _err_text(result: Dict[str, Any]) -> str:
    err = result.get("error") or {}
    code = err.get("code", "UNKNOWN")
    msg = err.get("message", "unknown error")
    return f"[{code}] {msg}"


def create_mcp_server(gateway: GatewayServer) -> FastMCP:
    mcp = FastMCP(
        "android-camera",
        instructions=(
            "Control Android phones acting as remote cameras on the local network. "
            "Always call camera_list first. Prefer camera_capture for stills. "
            "Do not spam capture: the server rate-limits (~1.5s between shots) and "
            "rejects excess requests with RATE_LIMITED. If DEVICE_OFFLINE or "
            "REQUEST_TIMEOUT appears, wait and retry later — do not loop rapidly."
        ),
    )

    # ---- Discovery ----

    @mcp.tool()
    async def camera_list() -> str:
        """List connected Android camera agents, online status and capabilities.

        Prefer this before any capture. Devices without recent heartbeat are marked offline.
        """
        devices = await gateway.list_devices()
        if not devices:
            return (
                "No Android camera agents are currently connected. "
                "Open the app on the phone and connect to this gateway."
            )
        lines = []
        for d in devices:
            online = "online" if d.get("online") else "OFFLINE/stale"
            caps = d.get("capabilities") or {}
            lines.append(
                f"- {d['device_id']}: {d.get('device_name')} [{online}] "
                f"state={d.get('state')} cameras={caps.get('camera_ids')} "
                f"controls={caps.get('controls')} "
                f"max={caps.get('max_jpeg_width')}x{caps.get('max_jpeg_height')}"
            )
        return "Connected devices:\n" + "\n".join(lines)

    @mcp.tool()
    async def camera_info(device_id: str) -> str:
        """Return detailed info, capabilities and pending command count for a device."""
        info = await gateway.get_device(device_id)
        if not info:
            return f"Device '{device_id}' is not connected. Use camera_list."
        return json.dumps(info, indent=2, default=str)

    # ---- Capture ----

    @mcp.tool()
    async def camera_capture(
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
    ) -> list:
        """Capture a JPEG still. Rate-limited (~1.5s between captures per device).

        flash_mode: off | auto | on (if supported)
        focus_mode: auto | continuous | manual (if supported)
        exposure_compensation: integer EV steps within device range
        On RATE_LIMITED / DEVICE_OFFLINE / REQUEST_TIMEOUT: wait, do not spam retry.
        """
        result = await gateway.capture(
            device_id=device_id,
            camera_id=camera_id,
            width=width,
            height=height,
            jpeg_quality=jpeg_quality,
            zoom_ratio=zoom_ratio,
            torch=torch,
            flash_mode=flash_mode,
            focus_mode=focus_mode,
            exposure_compensation=exposure_compensation,
        )

        if not result.get("success"):
            return [TextContent(type="text", text=f"Capture failed: {_err_text(result)}")]

        image = result.get("image")
        data = result.get("data") or {}
        meta = (
            f"OK {data.get('width')}x{data.get('height')} JPEG "
            f"(mime={data.get('mime_type')})"
        )
        contents: list = [TextContent(type="text", text=meta)]
        if image:
            b64 = base64.b64encode(image).decode("ascii")
            contents.append(
                ImageContent(type="image", data=b64, mimeType="image/jpeg")
            )
        else:
            contents.append(
                TextContent(
                    type="text",
                    text="(Response OK but no JPEG payload — network may have dropped the binary frame)",
                )
            )
        return contents

    @mcp.tool()
    async def camera_preview(
        device_id: str,
        width: int = 640,
        height: int = 480,
        jpeg_quality: int = 70,
    ) -> list:
        """One low-latency preview frame (still a snapshot, not a stream). Same rate limits as capture."""
        result = await gateway.capture(
            device_id=device_id,
            width=width,
            height=height,
            jpeg_quality=jpeg_quality,
            timeout=20.0,
        )
        if not result.get("success"):
            return [TextContent(type="text", text=f"Preview failed: {_err_text(result)}")]
        image = result.get("image")
        data = result.get("data") or {}
        contents: list = [
            TextContent(
                type="text",
                text=f"Preview {data.get('width')}x{data.get('height')}",
            )
        ]
        if image:
            contents.append(
                ImageContent(
                    type="image",
                    data=base64.b64encode(image).decode("ascii"),
                    mimeType="image/jpeg",
                )
            )
        return contents

    # ---- Controls ----

    @mcp.tool()
    async def camera_set_zoom(
        device_id: str,
        zoom_ratio: float,
        camera_id: Optional[str] = None,
    ) -> str:
        """Set zoom ratio. Clamp is applied on device to supported range."""
        params: Dict[str, Any] = {"zoom_ratio": zoom_ratio}
        if camera_id:
            params["camera_id"] = camera_id
        result = await gateway.send_command(device_id, "set_zoom", params=params, timeout=10.0)
        if result.get("success"):
            data = result.get("data") or {}
            return f"Zoom set to {data.get('zoom_ratio', zoom_ratio)}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_set_torch(device_id: str, enabled: bool) -> str:
        """Enable or disable torch (continuous light)."""
        result = await gateway.send_command(
            device_id, "set_torch", params={"enabled": enabled}, timeout=10.0
        )
        if result.get("success"):
            return f"Torch {'ON' if enabled else 'OFF'}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_set_flash(device_id: str, mode: str) -> str:
        """Set flash mode for the next capture: off | auto | on."""
        mode = mode.lower().strip()
        if mode not in ("off", "auto", "on"):
            return "Invalid mode. Use: off | auto | on"
        result = await gateway.send_command(
            device_id, "set_flash", params={"mode": mode}, timeout=10.0
        )
        if result.get("success"):
            return f"Flash mode set to {mode}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_set_focus(
        device_id: str,
        mode: str = "auto",
        distance: Optional[float] = None,
    ) -> str:
        """Set focus mode: auto | continuous | manual. distance is 0.0–1.0 for manual (if supported)."""
        mode = mode.lower().strip()
        params: Dict[str, Any] = {"mode": mode}
        if distance is not None:
            params["distance"] = max(0.0, min(1.0, distance))
        result = await gateway.send_command(
            device_id, "set_focus", params=params, timeout=10.0
        )
        if result.get("success"):
            return f"Focus mode={mode}" + (f" distance={distance}" if distance is not None else "")
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_set_exposure(
        device_id: str,
        exposure_compensation: Optional[int] = None,
        auto: bool = True,
    ) -> str:
        """Set exposure compensation (EV steps) or return to auto exposure.

        exposure_compensation is device-specific integer steps; use camera_info for range.
        """
        params: Dict[str, Any] = {"auto": auto}
        if exposure_compensation is not None:
            params["exposure_compensation"] = exposure_compensation
            params["auto"] = False
        result = await gateway.send_command(
            device_id, "set_exposure", params=params, timeout=10.0
        )
        if result.get("success"):
            data = result.get("data") or {}
            return f"Exposure updated: {data}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_select_lens(device_id: str, camera_id: str) -> str:
        """Switch active camera/lens. camera_id must be one reported by camera_info."""
        result = await gateway.send_command(
            device_id,
            "select_camera",
            params={"camera_id": camera_id},
            timeout=15.0,
        )
        if result.get("success"):
            return f"Selected camera_id={camera_id}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_stream_start(
        device_id: str,
        fps: int = 3,
        width: Optional[int] = None,
        height: Optional[int] = None,
        jpeg_quality: int = 70,
    ) -> str:
        """Start a temporary low-FPS JPEG stream. Always call camera_stream_stop when done."""
        params: Dict[str, Any] = {
            "fps": max(1, min(fps, 5)),
            "quality": jpeg_quality,
        }
        if width:
            params["width"] = width
        if height:
            params["height"] = height
        result = await gateway.send_command(
            device_id, "stream_start", params=params, timeout=15.0
        )
        if result.get("success"):
            data = result.get("data") or {}
            return f"Stream started: stream_id={data.get('stream_id')} (remember to stop)"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_stream_stop(
        device_id: str, stream_id: Optional[str] = None
    ) -> str:
        """Stop an active stream (idempotent)."""
        params: Dict[str, Any] = {}
        if stream_id:
            params["stream_id"] = stream_id
        result = await gateway.send_command(
            device_id, "stream_stop", params=params, timeout=10.0
        )
        if result.get("success"):
            return "Stream stopped"
        return f"Failed: {_err_text(result)}"

    return mcp
