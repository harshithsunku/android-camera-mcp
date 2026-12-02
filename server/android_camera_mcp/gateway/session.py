"""Request/response correlation with timeouts and stale cleanup.

Each pending request remembers the device connection it was sent on.
Responses (and JPEG payloads) are only accepted from that same connection,
so a late reply from a dropped socket can never complete a request that was
issued on a newer connection.
"""

from __future__ import annotations

import asyncio
import time
import uuid
from dataclasses import dataclass
from typing import Any, Dict, Optional


def error_result(code: str, message: str) -> Dict[str, Any]:
    return {
        "success": False,
        "data": None,
        "error": {"code": code, "message": message},
        "image": None,
    }


@dataclass
class PendingRequest:
    request_id: str
    action: str
    device_id: str
    created_at: float
    future: asyncio.Future
    connection: Any = None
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
        connection: Any = None,
        timeout: float = 30.0,
        was_capture: bool = False,
    ) -> PendingRequest:
        loop = asyncio.get_running_loop()
        pending = PendingRequest(
            request_id=self.new_request_id(),
            action=action,
            device_id=device_id,
            created_at=time.time(),
            future=loop.create_future(),
            connection=connection,
            timeout=timeout,
            was_capture=was_capture,
        )
        async with self._lock:
            self._pending[pending.request_id] = pending
        return pending

    async def get(self, request_id: str) -> Optional[PendingRequest]:
        async with self._lock:
            return self._pending.get(request_id)

    async def complete(
        self,
        request_id: str,
        success: bool,
        data: Optional[Dict[str, Any]] = None,
        error: Optional[Dict[str, str]] = None,
        image: Optional[bytes] = None,
        connection: Any = None,
    ) -> Optional[PendingRequest]:
        """Resolve a pending request.

        If ``connection`` is given, the request is only completed when it was
        sent on that connection; otherwise the reply is treated as stale.
        """
        async with self._lock:
            pending = self._pending.get(request_id)
            if not pending:
                return None
            if connection is not None and pending.connection is not connection:
                return None
            del self._pending[request_id]
        if pending.future.done():
            return None
        pending.future.set_result(
            {"success": success, "data": data, "error": error, "image": image}
        )
        return pending

    async def wait(
        self,
        pending: PendingRequest,
        timeout: Optional[float] = None,
    ) -> Dict[str, Any]:
        timeout = timeout if timeout is not None else pending.timeout
        try:
            return await asyncio.wait_for(
                asyncio.shield(pending.future), timeout=timeout
            )
        except asyncio.TimeoutError:
            async with self._lock:
                self._pending.pop(pending.request_id, None)
            return error_result(
                "REQUEST_TIMEOUT",
                f"No response within {timeout:.1f}s. Device may be offline, busy, "
                "or the network is slow. The command was not retried automatically.",
            )

    async def cancel_for_connection(self, connection: Any) -> int:
        """Fail every request that was sent on a connection that has closed."""
        async with self._lock:
            to_cancel = [
                rid for rid, p in self._pending.items() if p.connection is connection
            ]
            cancelled = [self._pending.pop(rid) for rid in to_cancel]
        for p in cancelled:
            if not p.future.done():
                p.future.set_result(
                    error_result(
                        "DEVICE_DISCONNECTED",
                        "Device disconnected while command was in flight",
                    )
                )
        return len(cancelled)

    async def purge_expired(self) -> int:
        now = time.time()
        async with self._lock:
            expired_ids = [
                rid
                for rid, p in self._pending.items()
                if now - p.created_at > p.timeout
            ]
            expired = [self._pending.pop(rid) for rid in expired_ids]
        for p in expired:
            if not p.future.done():
                p.future.set_result(
                    error_result("REQUEST_TIMEOUT", "Request expired (stale)")
                )
        return len(expired)

    async def pending_count(self, device_id: Optional[str] = None) -> int:
        async with self._lock:
            if device_id is None:
                return len(self._pending)
            return sum(1 for p in self._pending.values() if p.device_id == device_id)
