"""One TCP connection from an Android agent."""

from __future__ import annotations

import asyncio
import itertools
import time
from dataclasses import dataclass, field
from typing import Any, Dict, Optional

from ..protocol.framing import FrameEncoder
from ..protocol.messages import to_json_bytes

_ids = itertools.count(1)

# A phone that stops reading (frozen app, dead Wi-Fi) must not block the
# gateway forever. After this long without the socket buffer draining, the
# connection is aborted and the phone reconnects.
WRITE_TIMEOUT_S = 10.0


@dataclass
class AwaitingPayload:
    """A JSON header whose JPEG frame has not arrived yet.

    kind is "response" (capture / preview reply) or "stream" (stream frame).
    """

    request_id: str
    data: Dict[str, Any]
    kind: str = "response"
    started_at: float = field(default_factory=time.monotonic)


@dataclass(eq=False)
class DeviceConnection:
    reader: asyncio.StreamReader
    writer: asyncio.StreamWriter
    peer: Any = None
    conn_id: int = field(default_factory=lambda: next(_ids))
    device_id: Optional[str] = None
    # TCP keeps order on one connection, so the next JPEG frame after a
    # header with payload_follows=true belongs to that header.
    awaiting_payload: Optional[AwaitingPayload] = None
    _write_lock: asyncio.Lock = field(default_factory=asyncio.Lock, repr=False)

    @property
    def closing(self) -> bool:
        return self.writer.is_closing()

    async def send_json(self, obj: Any, timeout: float = WRITE_TIMEOUT_S) -> None:
        frame = FrameEncoder.encode_json(to_json_bytes(obj))
        async with self._write_lock:
            if self.writer.is_closing():
                raise ConnectionError(f"{self!r} is closed")
            self.writer.write(frame)
            try:
                await asyncio.wait_for(self.writer.drain(), timeout=timeout)
            except asyncio.TimeoutError:
                self.abort()
                raise ConnectionError(
                    f"write to {self!r} did not drain within {timeout:.0f}s"
                ) from None

    def abort(self) -> None:
        try:
            self.writer.transport.abort()
        except Exception:
            pass

    async def close(self) -> None:
        try:
            self.writer.close()
            await asyncio.wait_for(self.writer.wait_closed(), timeout=5.0)
        except Exception:
            self.abort()

    def __repr__(self) -> str:
        return f"<conn#{self.conn_id} {self.peer} device={self.device_id}>"
