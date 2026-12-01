"""Temporary low-FPS preview streams (Phase 3).

The phone pushes small JPEG frames while a stream is active. The gateway
keeps only the newest frame per device (older ones are dropped, so memory is
bounded no matter how slow the consumer is). The AI pulls frames with
camera_stream_frame.

A stream stops on its own when:
- its duration ends (enforced by the phone and by the gateway janitor),
- nobody fetched a frame for idle_timeout_s (the AI moved on or is busy
  thinking), or
- the device disconnects.
So a forgotten stream never keeps the camera and Wi-Fi busy.
"""

from __future__ import annotations

import asyncio
import time
from dataclasses import dataclass, field
from typing import Any, Dict, Optional

# Limits enforced by the gateway (the phone clamps again on its side).
MIN_FPS, MAX_FPS = 0.2, 5.0
MIN_DIMENSION, MAX_DIMENSION = 160, 1280
MIN_DURATION_S, MAX_DURATION_S = 5.0, 300.0
MIN_IDLE_S, MAX_IDLE_S = 5.0, 120.0
# Grace on top of duration_s before the gateway stops a stream itself.
DURATION_GRACE_S = 5.0


def clamp(value: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, value))


@dataclass
class StreamFrame:
    sequence: int
    image: bytes
    meta: Dict[str, Any]
    received_at: float  # time.monotonic()


@dataclass(eq=False)
class StreamState:
    device_id: str
    stream_id: str
    connection: Any
    fps: float
    max_dimension: int
    duration_s: float
    idle_timeout_s: float
    started_at: float = field(default_factory=time.monotonic)
    last_fetch_at: float = field(default_factory=time.monotonic)
    latest: Optional[StreamFrame] = None
    frames_received: int = 0
    stopped_reason: Optional[str] = None
    _new_frame: asyncio.Event = field(default_factory=asyncio.Event, repr=False)

    def add_frame(self, image: bytes, meta: Dict[str, Any]) -> None:
        self.frames_received += 1
        seq = meta.get("sequence")
        if not isinstance(seq, int):
            seq = self.frames_received
        self.latest = StreamFrame(
            sequence=seq, image=image, meta=meta, received_at=time.monotonic()
        )
        self._wake()

    def stop(self, reason: str) -> None:
        if self.stopped_reason is None:
            self.stopped_reason = reason
        self._wake()

    def _wake(self) -> None:
        self._new_frame.set()
        self._new_frame = asyncio.Event()

    async def wait_change(self, timeout: float) -> None:
        """Wait until a new frame arrives or the stream stops."""
        event = self._new_frame
        try:
            await asyncio.wait_for(event.wait(), timeout=timeout)
        except asyncio.TimeoutError:
            pass

    def expired_reason(self, now: float) -> Optional[str]:
        if now - self.started_at > self.duration_s + DURATION_GRACE_S:
            return "duration_elapsed"
        if now - self.last_fetch_at > self.idle_timeout_s:
            return f"idle: no frame requested for {self.idle_timeout_s:.0f}s"
        return None

    def public(self) -> Dict[str, Any]:
        now = time.monotonic()
        latest = self.latest
        return {
            "stream_id": self.stream_id,
            "fps": self.fps,
            "max_dimension": self.max_dimension,
            "duration_s": self.duration_s,
            "idle_timeout_s": self.idle_timeout_s,
            "running_s": round(now - self.started_at, 1),
            "frames_received": self.frames_received,
            "latest_sequence": latest.sequence if latest else None,
            "latest_age_ms": int((now - latest.received_at) * 1000) if latest else None,
        }

    def frame_result(self, frame: StreamFrame) -> Dict[str, Any]:
        data = dict(frame.meta)
        data.pop("type", None)
        data.pop("payload_follows", None)
        data["stream_id"] = self.stream_id
        data["sequence"] = frame.sequence
        data["age_ms"] = int((time.monotonic() - frame.received_at) * 1000)
        data["frames_received"] = self.frames_received
        data["mime_type"] = "image/jpeg"
        return {"success": True, "data": data, "error": None, "image": frame.image}
