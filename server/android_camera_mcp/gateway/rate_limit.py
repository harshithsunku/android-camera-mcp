"""Per-device command queue and capture pacing.

An AI agent often fires a control and a capture back to back, or two calls
in parallel. Rejecting the second one (the old behaviour) made the agent
retry in a loop. Instead:

- Commands for one device run one at a time, in arrival order (FIFO).
- A capture that comes too soon after the previous one waits for the
  remaining interval instead of failing.
- After a failed command, the next capture waits a short cooldown.
- Only a real flood is rejected: more than ``max_queue`` commands waiting,
  or a wait longer than the caller's budget, returns RATE_LIMITED.
"""

from __future__ import annotations

import asyncio
import time
from contextlib import asynccontextmanager
from dataclasses import dataclass, field
from typing import AsyncIterator, Dict


class RateLimited(Exception):
    """The command was not started: queue full or wait budget exceeded."""


@dataclass
class Ticket:
    """One admitted command. Set ``success`` before the slot is released."""

    queue_wait_ms: int = 0
    cooldown_ms: int = 0
    success: bool = False


@dataclass
class DeviceLimiter:
    min_capture_interval_s: float = 1.5
    max_queue: int = 4
    error_cooldown_s: float = 1.0

    last_capture_at: float = 0.0
    last_error_at: float = 0.0
    waiting: int = 0
    running: int = 0
    turn: asyncio.Lock = field(default_factory=asyncio.Lock)

    def cooldown_remaining(self, now: float) -> float:
        return max(
            0.0,
            self.min_capture_interval_s - (now - self.last_capture_at),
            self.error_cooldown_s - (now - self.last_error_at),
        )


class RateLimiter:
    """Registry of per-device queues."""

    def __init__(
        self,
        min_capture_interval_s: float = 1.5,
        max_queue: int = 4,
        error_cooldown_s: float = 1.0,
        # Kept for backward compatibility with older callers; unused.
        max_pending: int | None = None,
    ):
        self._min_interval = min_capture_interval_s
        self._max_queue = max_queue
        self._error_cooldown = error_cooldown_s
        self._devices: Dict[str, DeviceLimiter] = {}

    def get(self, device_id: str) -> DeviceLimiter:
        lim = self._devices.get(device_id)
        if lim is None:
            lim = DeviceLimiter(
                min_capture_interval_s=self._min_interval,
                max_queue=self._max_queue,
                error_cooldown_s=self._error_cooldown,
            )
            self._devices[device_id] = lim
        return lim

    def snapshot(self, device_id: str) -> Dict[str, int]:
        lim = self._devices.get(device_id)
        if lim is None:
            return {"running": 0, "waiting": 0}
        return {"running": lim.running, "waiting": lim.waiting}

    @asynccontextmanager
    async def slot(
        self, device_id: str, *, was_capture: bool, max_wait_s: float
    ) -> AsyncIterator[Ticket]:
        """Wait for this device's turn (and the capture cooldown), then run.

        Raises RateLimited if the queue is full or the wait would exceed
        ``max_wait_s``.
        """
        lim = self.get(device_id)
        if lim.waiting >= lim.max_queue:
            raise RateLimited(
                f"{lim.waiting} commands are already queued for this device. "
                "Wait for the earlier results before sending more."
            )
        t0 = time.monotonic()
        lim.waiting += 1
        try:
            await asyncio.wait_for(lim.turn.acquire(), timeout=max_wait_s)
        except asyncio.TimeoutError:
            raise RateLimited(
                f"Device stayed busy for {max_wait_s:.0f}s; command not started."
            ) from None
        finally:
            lim.waiting -= 1

        ticket = Ticket()
        started = False
        lim.running += 1
        try:
            if was_capture:
                now = time.monotonic()
                remaining = lim.cooldown_remaining(now)
                budget = max_wait_s - (now - t0)
                if remaining > budget:
                    raise RateLimited(
                        f"Capture cooldown {remaining:.1f}s exceeds the remaining wait budget."
                    )
                if remaining > 0:
                    ticket.cooldown_ms = int(remaining * 1000)
                    await asyncio.sleep(remaining)
            ticket.queue_wait_ms = int((time.monotonic() - t0) * 1000)
            started = True
            yield ticket
        finally:
            lim.running -= 1
            if started:
                now = time.monotonic()
                if was_capture:
                    lim.last_capture_at = now
                if not ticket.success:
                    lim.last_error_at = now
            lim.turn.release()

    async def reset(self, device_id: str) -> None:
        self._devices.pop(device_id, None)
