"""Request/response correlation with timeouts and stale cleanup."""

from __future__ import annotations

import asyncio
import time
import uuid
from dataclasses import dataclass
from typing import Any, Dict, Optional


@dataclass
class PendingRequest:
    request_id: str
    action: str
    device_id: str
    created_at: float
    future: asyncio.Future
    timeout: float = 30.0
    was_capture: bool = False

    @property
    def expired(self) -> bool:
        return time.time() - self.created_at > self.timeout


class SessionManager:
    """Correlate request_ids with futures waiting for device responses."""

    def __init__(self) -> None:
        self._pending: Dict[str, PendingRequest] = {}
        self._lock = asyncio.Lock()

    def new_request_id(self) -> str:
        return f"req-{uuid.uuid4().hex[:12]}"

    async def create(
        self,
        device_id: str,
        action: str,
        timeout: float = 30.0,
        was_capture: bool = False,
    ) -> PendingRequest:
        request_id = self.new_request_id()
        loop = asyncio.get_running_loop()
        future: asyncio.Future = loop.create_future()
        pending = PendingRequest(
            request_id=request_id,
            action=action,
            device_id=device_id,
            created_at=time.time(),
            future=future,
            timeout=timeout,
            was_capture=was_capture,
        )
        async with self._lock:
            self._pending[request_id] = pending
        return pending

    async def complete(
        self,
        request_id: str,
        success: bool,
        data: Optional[Dict[str, Any]] = None,
        error: Optional[Dict[str, str]] = None,
        image: Optional[bytes] = None,
    ) -> Optional[PendingRequest]:
        async with self._lock:
            pending = self._pending.pop(request_id, None)
        if not pending or pending.future.done():
            return None
        result = {
            "success": success,
            "data": data,
            "error": error,
            "image": image,
        }
        pending.future.set_result(result)
        return pending

    async def wait(
        self,
        pending: PendingRequest,
        timeout: Optional[float] = None,
    ) -> Dict[str, Any]:
        timeout = timeout if timeout is not None else pending.timeout
        try:
            return await asyncio.wait_for(pending.future, timeout=timeout)
        except asyncio.TimeoutError:
            async with self._lock:
                self._pending.pop(pending.request_id, None)
            return {
                "success": False,
                "data": None,
                "error": {
                    "code": "REQUEST_TIMEOUT",
                    "message": (
                        f"No response within {timeout}s. "
                        "Device may be offline, busy, or the network is slow. "
                        "The command was not retried automatically."
                    ),
                },
                "image": None,
            }

    async def cancel_for_device(self, device_id: str) -> None:
        async with self._lock:
            to_cancel = [
                rid
                for rid, p in self._pending.items()
                if p.device_id == device_id and not p.future.done()
            ]
            for rid in to_cancel:
                p = self._pending.pop(rid)
                if not p.future.done():
                    p.future.set_result(
                        {
                            "success": False,
                            "data": None,
                            "error": {
                                "code": "DEVICE_DISCONNECTED",
                                "message": "Device disconnected while command was in flight",
                            },
                            "image": None,
                        }
                    )

    async def purge_expired(self) -> int:
        now = time.time()
        removed = 0
        async with self._lock:
            expired = [
                rid
                for rid, p in self._pending.items()
                if now - p.created_at > p.timeout and not p.future.done()
            ]
            for rid in expired:
                p = self._pending.pop(rid)
                p.future.set_result(
                    {
                        "success": False,
                        "data": None,
                        "error": {
                            "code": "REQUEST_TIMEOUT",
                            "message": "Request expired (stale)",
                        },
                        "image": None,
                    }
                )
                removed += 1
        return removed

    async def pending_count(self, device_id: Optional[str] = None) -> int:
        async with self._lock:
            if device_id is None:
                return len(self._pending)
            return sum(1 for p in self._pending.values() if p.device_id == device_id)
