"""MCP tool definitions for the Android Camera system.

Design goals:
- Every tool returns a clear text/image result; never hangs the AI on a dead phone.
- Capture is rate-limited by the gateway; spam is rejected with RATE_LIMITED.
- Controls are capability-aware: the phone reports what the active camera
  supports and answers UNSUPPORTED_CONTROL for anything else.

The tools talk to a "backend" with the GatewayServer method surface:
list_devices, get_device, capture, send_command. In normal use this is a
GatewayClient that forwards calls to the gateway daemon.
"""

from __future__ import annotations

import base64
import json
import logging
from typing import Any, Dict, List, Optional

from mcp.server.fastmcp import FastMCP
from mcp.types import ImageContent, TextContent

from .gateway_client import GatewayUnavailable

logger = logging.getLogger("mcp_camera")

# Most LLM vision inputs are downscaled to ~1.5K px anyway. Sending full
# 12+ MP images only costs upload time and can exceed client image limits.
DEFAULT_MAX_DIMENSION = 1600
PREVIEW_MAX_DIMENSION = 640


def _err_text(result: Dict[str, Any]) -> str:
    err = result.get("error") or {}
    return f"[{err.get('code', 'UNKNOWN')}] {err.get('message', 'unknown error')}"


def _gateway_error(e: Exception) -> str:
    if isinstance(e, GatewayUnavailable):
        return f"[GATEWAY_UNAVAILABLE] {e}"
    return f"[GATEWAY_ERROR] {e}"


def _describe_cameras(caps: Dict[str, Any]) -> str:
    cams = caps.get("cameras")
    if not isinstance(cams, list) or not cams:
        return str(caps.get("camera_ids"))
    parts = []
    for c in cams:
        if isinstance(c, dict):
            parts.append(f"{c.get('id')}({c.get('facing')})")
    return ", ".join(parts)


def _image_contents(result: Dict[str, Any], label: str) -> List[Any]:
    data = result.get("data") or {}
    image = result.get("image")
    contents: List[Any] = [
        TextContent(
            type="text",
            text=(
                f"{label} {data.get('width')}x{data.get('height')} JPEG, "
                f"camera_id={data.get('camera_id')}, "
                f"{len(image) if image else 0} bytes"
            ),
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
    else:
        contents.append(TextContent(type="text", text="(No JPEG payload received)"))
    return contents


def create_mcp_server(backend: Any) -> FastMCP:
    mcp = FastMCP(
        "android-camera",
        instructions=(
            "Control Android phones acting as remote cameras on the local network. "
            "Always call camera_list first. Prefer camera_capture for stills. "
            "Do not spam capture: the server rate-limits (~1.5s between shots) and "
            "rejects excess requests with RATE_LIMITED. If DEVICE_OFFLINE, "
            "REQUEST_TIMEOUT or GATEWAY_UNAVAILABLE appears, wait and retry later; "
            "do not loop rapidly. Controls not listed for the active camera return "
            "UNSUPPORTED_CONTROL."
        ),
    )

    async def _command(
        device_id: str, action: str, params: Dict[str, Any], timeout: float
    ) -> Dict[str, Any]:
        return await backend.send_command(device_id, action, params=params, timeout=timeout)

    # ---- Discovery ----

    @mcp.tool()
    async def camera_list() -> str:
        """List connected Android camera agents, online status and capabilities.

        Call this before any capture. Devices without a recent heartbeat are marked offline.
        """
        try:
            devices = await backend.list_devices()
        except Exception as e:
            return _gateway_error(e)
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
                f"state={d.get('state')} active_camera={d.get('camera_id')} "
                f"cameras=[{_describe_cameras(caps)}] "
                f"controls={caps.get('controls')}"
            )
        return "Connected devices:\n" + "\n".join(lines)

    @mcp.tool()
    async def camera_info(device_id: str) -> str:
        """Detailed info for a device: per-camera capabilities (zoom range,
        exposure range, flash, manual focus), active camera and pending commands."""
        try:
            info = await backend.get_device(device_id)
        except Exception as e:
            return _gateway_error(e)
        if not info:
            return f"Device '{device_id}' is not connected. Use camera_list."
        return json.dumps(info, indent=2, default=str)

    # ---- Capture ----

    @mcp.tool()
    async def camera_capture(
        device_id: str,
        camera_id: Optional[str] = None,
        max_dimension: int = DEFAULT_MAX_DIMENSION,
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

        Size: the image is downscaled to fit within max_dimension on its long
        edge (default 1600) and within width x height if given. Aspect ratio is
        kept and the image is never upscaled. Use max_dimension=0 for the full
        sensor resolution (large and slow).
        camera_id: switch to this camera before capturing (see camera_info).
        flash_mode: off | auto | on (if the camera has a flash)
        focus_mode: auto (one AF scan) | continuous
        exposure_compensation: integer EV steps within the camera's range
        On RATE_LIMITED / DEVICE_OFFLINE / REQUEST_TIMEOUT: wait, do not spam retry.
        """
        try:
            result = await backend.capture(
                device_id=device_id,
                camera_id=camera_id,
                width=width,
                height=height,
                max_dimension=max_dimension if max_dimension and max_dimension > 0 else None,
                jpeg_quality=jpeg_quality,
                zoom_ratio=zoom_ratio,
                torch=torch,
                flash_mode=flash_mode,
                focus_mode=focus_mode,
                exposure_compensation=exposure_compensation,
            )
        except Exception as e:
            return [TextContent(type="text", text=f"Capture failed: {_gateway_error(e)}")]
        if not result.get("success"):
            return [TextContent(type="text", text=f"Capture failed: {_err_text(result)}")]
        return _image_contents(result, "OK")

    @mcp.tool()
    async def camera_preview(device_id: str, jpeg_quality: int = 70) -> list:
        """One small, quick frame (640 px long edge) to check framing before a
        full capture. It is a snapshot, not a stream, and shares the capture rate limit."""
        try:
            result = await backend.capture(
                device_id=device_id,
                max_dimension=PREVIEW_MAX_DIMENSION,
                jpeg_quality=jpeg_quality,
                timeout=20.0,
            )
        except Exception as e:
            return [TextContent(type="text", text=f"Preview failed: {_gateway_error(e)}")]
        if not result.get("success"):
            return [TextContent(type="text", text=f"Preview failed: {_err_text(result)}")]
        return _image_contents(result, "Preview")

    # ---- Controls ----

    async def _control(
        device_id: str, action: str, params: Dict[str, Any], timeout: float = 10.0
    ) -> Dict[str, Any]:
        try:
            return await _command(device_id, action, params, timeout)
        except Exception as e:
            return {
                "success": False,
                "error": {"code": "GATEWAY_UNAVAILABLE", "message": str(e)},
            }

    @mcp.tool()
    async def camera_set_zoom(device_id: str, zoom_ratio: float) -> str:
        """Set the zoom ratio on the active camera. The phone clamps it to the
        supported range (see zoom_range in camera_info; values below 1.0 are
        possible on cameras with an ultra-wide range)."""
        result = await _control(device_id, "set_zoom", {"zoom_ratio": zoom_ratio})
        if result.get("success"):
            data = result.get("data") or {}
            return f"Zoom set to {data.get('zoom_ratio', zoom_ratio)}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_set_torch(device_id: str, enabled: bool) -> str:
        """Enable or disable the torch (continuous light) on the active camera."""
        result = await _control(device_id, "set_torch", {"enabled": enabled})
        if result.get("success"):
            return f"Torch {'ON' if enabled else 'OFF'}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_set_flash(device_id: str, mode: str) -> str:
        """Set flash mode for later captures: off | auto | on."""
        mode = mode.lower().strip()
        if mode not in ("off", "auto", "on"):
            return "Invalid mode. Use: off | auto | on"
        result = await _control(device_id, "set_flash", {"mode": mode})
        if result.get("success"):
            return f"Flash mode set to {mode}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_set_focus(
        device_id: str,
        mode: str = "continuous",
        distance: Optional[float] = None,
    ) -> str:
        """Set focus mode.

        continuous: camera keeps focusing on its own (default).
        auto: run one autofocus scan at the image center now.
        manual: fixed focus; distance 0.0 = infinity (far) ... 1.0 = closest
        focus distance. Only works if camera_info shows manual_focus=true for
        the active camera; otherwise UNSUPPORTED_CONTROL is returned.
        """
        mode = mode.lower().strip()
        if mode not in ("continuous", "auto", "manual"):
            return "Invalid mode. Use: continuous | auto | manual"
        params: Dict[str, Any] = {"mode": mode}
        if mode == "manual":
            if distance is None:
                return "Manual focus needs distance (0.0 = infinity ... 1.0 = closest)"
            params["distance"] = max(0.0, min(1.0, distance))
        result = await _control(device_id, "set_focus", params)
        if result.get("success"):
            data = result.get("data") or {}
            return f"Focus updated: {data}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_set_exposure(
        device_id: str,
        exposure_compensation: Optional[int] = None,
    ) -> str:
        """Set exposure compensation in EV steps (range in camera_info), or omit
        the value to return to 0 (plain auto exposure)."""
        params: Dict[str, Any] = {}
        if exposure_compensation is not None:
            params["exposure_compensation"] = exposure_compensation
        result = await _control(device_id, "set_exposure", params)
        if result.get("success"):
            data = result.get("data") or {}
            return f"Exposure updated: {data}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_select_lens(device_id: str, camera_id: str) -> str:
        """Switch the active camera/lens. camera_id must be one listed in
        camera_info (cameras[].id). Capabilities are refreshed after the switch."""
        result = await _control(
            device_id, "select_camera", {"camera_id": camera_id}, timeout=15.0
        )
        if result.get("success"):
            data = result.get("data") or {}
            return f"Selected camera_id={data.get('camera_id', camera_id)}"
        return f"Failed: {_err_text(result)}"

    return mcp
