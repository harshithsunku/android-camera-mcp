"""Per-device rate limiting and command serialization.

Protects the Android agent from AI spam:
- At most one in-flight camera operation per device
- Minimum interval between captures
- Hard cap on pending requests (reject instead of queue forever)
- Soft cooldown after errors
"""

from __future__ import annotations

import asyncio
import time
from dataclasses import dataclass, field
from typing import Dict, Optional


@dataclass
class DeviceLimiter:
    """Limits for a single device_id."""

    # Capture / heavy ops
    min_capture_interval_s: float = 1.5
    max_pending: int = 2
    # After a failure, short cooldown
    error_cooldown_s: float = 2.0

    last_capture_at: float = 0.0
    last_error_at: float = 0.0
    in_flight: int = 0
    lock: asyncio.Lock = field(default_factory=asyncio.Lock)

    def can_accept_capture(self) -> tuple[bool, str]:
        now = time.time()
        if self.in_flight >= self.max_pending:
            return False, (
                f"Device is busy ({self.in_flight} in-flight). "
                "Wait for the current capture to finish."
            )
        elapsed = now - self.last_capture_at
        if elapsed < self.min_capture_interval_s:
            wait = self.min_capture_interval_s - elapsed
            return False, (
                f"Rate limited: wait {wait:.1f}s before next capture "
                f"(min interval {self.min_capture_interval_s}s)."
            )
        if now - self.last_error_at < self.error_cooldown_s:
            wait = self.error_cooldown_s - (now - self.last_error_at)
            return False, f"Device recovering from error; retry in {wait:.1f}s."
        return True, ""

    def can_accept_control(self) -> tuple[bool, str]:
        """Lighter controls (zoom, torch) share the same in-flight budget."""
        if self.in_flight >= self.max_pending:
            return False, "Device is busy with another command."
        return True, ""


class RateLimiter:
    """Registry of per-device limiters."""

    def __init__(
        self,
        min_capture_interval_s: float = 1.5,
        max_pending: int = 2,
    ):
        self._min_interval = min_capture_interval_s
        self._max_pending = max_pending
        self._devices: Dict[str, DeviceLimiter] = {}
        self._global_lock = asyncio.Lock()

    async def get(self, device_id: str) -> DeviceLimiter:
        async with self._global_lock:
            if device_id not in self._devices:
                self._devices[device_id] = DeviceLimiter(
                    min_capture_interval_s=self._min_interval,
                    max_pending=self._max_pending,
                )
            return self._devices[device_id]

    async def acquire_capture(self, device_id: str) -> tuple[bool, str]:
        lim = await self.get(device_id)
        async with lim.lock:
            ok, reason = lim.can_accept_capture()
            if ok:
                lim.in_flight += 1
            return ok, reason

    async def acquire_control(self, device_id: str) -> tuple[bool, str]:
        lim = await self.get(device_id)
        async with lim.lock:
            ok, reason = lim.can_accept_control()
            if ok:
                lim.in_flight += 1
            return ok, reason

    async def release(
        self,
        device_id: str,
        *,
        was_capture: bool = False,
        success: bool = True,
    ) -> None:
        lim = await self.get(device_id)
        async with lim.lock:
            lim.in_flight = max(0, lim.in_flight - 1)
            now = time.time()
            if was_capture:
                lim.last_capture_at = now
            if not success:
                lim.last_error_at = now

    async def reset(self, device_id: str) -> None:
        async with self._global_lock:
            self._devices.pop(device_id, None)