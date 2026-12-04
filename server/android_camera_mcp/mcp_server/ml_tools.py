"""Optional on-device AI tools: model management and object cut-out.

Models run on the phone (MediaPipe, GPU/NPU/CPU) and are off by default.
camera_ml lists, enables (downloads + benchmarks) and disables them;
camera_cutout isolates one object from a cluttered bench.
"""

from __future__ import annotations

import time
from typing import Any, Callable, Dict, List, Optional

from mcp.server.fastmcp import FastMCP
from mcp.types import TextContent

from ..imaging import cell_to_crop, parse_grid

_ACTIONS = ("status", "enable", "disable", "download", "benchmark", "delete", "blur_faces")


def _format_status(d: Dict[str, Any]) -> str:
    dev = d.get("device") or {}
    lines = [
        f"On-device AI: tier {d.get('tier')} — {dev.get('soc')}, {dev.get('ram_mb')} MB RAM, "
        f"GPU {dev.get('gpu')}, GLES {dev.get('gles')}, OpenCL {dev.get('opencl')}, "
        f"Play Services {dev.get('play_services')}; always_blur_faces={d.get('always_blur_faces')}"
    ]
    for m in d.get("models") or []:
        if not isinstance(m, dict):
            continue
        bench = m.get("benchmark") or {}
        speed = f", {bench.get('backend')} {bench.get('p50_ms')} ms" if bench else ""
        lines.append(
            f"- {m.get('id')}: {'ON' if m.get('enabled') else 'off'}, {m.get('state')}, {m.get('size_mb')} MB"
            f"{', recommended' if m.get('recommended') else ''}{speed} — {m.get('title')}"
        )
    return "\n".join(lines)


def register_ml_tools(
    mcp: FastMCP,
    backend: Any,
    *,
    image_contents: Callable[[Dict[str, Any], str], List[Any]],
    persist: Callable[..., str],
    err_text: Callable[[Dict[str, Any]], str],
    timing_text: Callable[[Dict[str, Any]], str],
    gateway_error: Callable[[Exception], str],
    trace: Callable[..., None],
    missing_feature: Callable[[str, str], Any],
) -> None:
    """Add camera_ml and camera_cutout to ``mcp``."""

    async def _send(tool: str, device_id: str, action: str, params: Dict[str, Any], timeout: float) -> Dict[str, Any]:
        t0 = time.monotonic()
        try:
            result = await backend.send_command(device_id, action, params=params, timeout=timeout)
        except Exception as e:
            trace(tool, device_id, t0, error=e)
            return {"success": False, "error": {"code": "GATEWAY_ERROR", "message": gateway_error(e)}}
        trace(tool, device_id, t0, result)
        return result

    @mcp.tool()
    async def camera_ml(
        device_id: str,
        action: str = "status",
        model: Optional[str] = None,
        enabled: Optional[bool] = None,
    ) -> str:
        """Manage the phone's optional on-device AI models (all off by default).

        action:
          status — device tier (basic/standard/high), GPU, and each model's
            state, size, whether it is recommended for this phone and its
            measured speed (backend gpu/npu/cpu, p50 ms).
          enable — download (pinned by SHA-256) if needed, benchmark GPU/NPU/
            CPU, and switch the model on. Can take 10-60 s the first time.
          disable | download | benchmark | delete — as named.
          blur_faces — enabled=true/false: always pixelate faces in every
            image the phone sends (needs the 'faces' model).
        model: gestures (hands, pointing, Thumb_Up...), faces (privacy blur),
          segmenter (camera_cutout), objects (COCO object detection).
        Once enabled: camera_analyze(detect=["hands","faces","objects"]),
        camera_cutout(...), camera_wait(mode="hands_clear"|"gesture"|"pointing"),
        privacy_blur=true on image tools.
        """
        missing = await missing_feature(device_id, "ml")
        if missing:
            return f"Failed: {missing}"
        action = (action or "status").lower().strip()
        if action not in _ACTIONS:
            return f"Failed: [INVALID_ARGUMENT] action must be one of {', '.join(_ACTIONS)}"
        params: Dict[str, Any] = {"op": action}
        if action not in ("status", "blur_faces"):
            if not model:
                return "Failed: [INVALID_ARGUMENT] model is required (gestures | faces | segmenter | objects)"
            params["model"] = model.strip().lower()
        if action == "blur_faces":
            params["enabled"] = True if enabled is None else bool(enabled)
        timeout = 120.0 if action in ("enable", "download", "benchmark") else 20.0
        result = await _send("camera_ml", device_id, "ml", params, timeout=timeout)
        if not result.get("success"):
            return f"Failed: {err_text(result)}{timing_text(result)}"
        return _format_status(result.get("data") or {}) + timing_text(result)

    @mcp.tool()
    async def camera_cutout(
        device_id: str,
        x: Optional[float] = None,
        y: Optional[float] = None,
        cell: Optional[str] = None,
        grid: Optional[str] = None,
        background: str = "white",
        tight: bool = True,
        crop_x: Optional[float] = None,
        crop_y: Optional[float] = None,
        crop_w: Optional[float] = None,
        crop_h: Optional[float] = None,
        max_dimension: int = 1024,
        still: bool = True,
        privacy_blur: Optional[bool] = None,
        save_to: Optional[str] = None,
        overwrite: bool = False,
    ) -> list:
        """Cut one object out of a cluttered scene (on-device segmentation):
        give a point ON the object — x/y (0..1, full upright frame) or a grid
        cell (its centre; grid value as printed on a grid image, default
        8x6) — and get that object with the background removed.

        background: white (default) | black | blur | dim. tight=true crops to
        the object plus a small margin. crop_* captures only that region at
        higher detail (the point must lie inside it). Returns the object's
        box (object_box_frame when cropped) and its area fraction.
        Needs the 'segmenter' model: camera_ml(action="enable",
        model="segmenter"). Good for "what is this module?", clean photos for
        docs, or a part outline before measuring it.
        """
        missing = await missing_feature(device_id, "cutout")
        if missing:
            return [TextContent(type="text", text=f"Cut-out failed: {missing}")]
        if cell:
            try:
                cols, rows = parse_grid(grid or "8x6")
                cx, cy, cw, ch = cell_to_crop(cell, cols, rows)
            except ValueError as e:
                return [TextContent(type="text", text=f"Cut-out failed: [INVALID_ARGUMENT] {e}")]
            x, y = cx + cw / 2, cy + ch / 2
        if x is None or y is None or not (0 <= x <= 1 and 0 <= y <= 1):
            return [TextContent(type="text", text="Cut-out failed: [INVALID_ARGUMENT] give x and y in 0..1, or cell")]
        background = (background or "white").lower().strip()
        if background not in ("white", "black", "blur", "dim"):
            return [TextContent(type="text", text="Cut-out failed: [INVALID_ARGUMENT] background must be white | black | blur | dim")]
        params: Dict[str, Any] = {
            "x": float(x),
            "y": float(y),
            "background": background,
            "tight": bool(tight),
            "max_dimension": max(320, min(2048, int(max_dimension))),
            "still": bool(still),
        }
        crops = (crop_x, crop_y, crop_w, crop_h)
        if any(v is not None for v in crops):
            if any(v is None for v in crops):
                return [TextContent(type="text", text="Cut-out failed: [INVALID_ARGUMENT] crop_x/y/w/h must be set together")]
            params.update({"crop_x": crop_x, "crop_y": crop_y, "crop_w": crop_w, "crop_h": crop_h})
        if privacy_blur:
            params["privacy_blur"] = True
        result = await _send("camera_cutout", device_id, "cutout", params, timeout=60.0)
        if not result.get("success"):
            return [TextContent(type="text", text=f"Cut-out failed: {err_text(result)}{timing_text(result)}")]
        contents = image_contents(result, "Cut-out")
        d = result.get("data") or {}
        box = d.get("object_box_frame") or d.get("object_box") or {}
        note = persist(result, "camera_cutout", device_id, {"save_to": save_to, "overwrite": overwrite, **params})
        extra = (
            f"object box {box.get('x')},{box.get('y')} {box.get('w')}x{box.get('h')} (frame coords), "
            f"area {float(d.get('area_fraction') or 0) * 100:.1f}% of the captured image, "
            f"segmentation {d.get('segment_ms')} ms"
            + (f", faces blurred {d['faces_blurred']}" if d.get("faces_blurred") else "")
        )
        contents[0] = TextContent(type="text", text=contents[0].text + note + "\n" + extra)
        return contents
