"""One TCP connection from an Android agent."""

from __future__ import annotations

import asyncio
import itertools
from dataclasses import dataclass, field
from typing import Any, Dict, Optional

from protocol.framing import FrameEncoder
from protocol.messages import to_json_bytes

_ids = itertools.count(1)


@dataclass
class AwaitingPayload:
    """A successful response whose JPEG frame has not arrived yet."""

    request_id: str
    data: Dict[str, Any]


@dataclass(eq=False)
class DeviceConnection:
    reader: asyncio.StreamReader
    writer: asyncio.StreamWriter
    peer: Any = None
    conn_id: int = field(default_factory=lambda: next(_ids))
    device_id: Optional[str] = None
    # TCP keeps order on one connection, so the next JPEG frame after a
    # response with payload_follows=true belongs to that response.
    awaiting_payload: Optional[AwaitingPayload] = None

    @property
    def closing(self) -> bool:
        return self.writer.is_closing()

    async def send_json(self, obj: Any) -> None:
        self.writer.write(FrameEncoder.encode_json(to_json_bytes(obj)))
        await self.writer.drain()

    async def close(self) -> None:
        try:
            self.writer.close()
            await self.writer.wait_closed()
        except Exception:
            pass

    def __repr__(self) -> str:
        return f"<conn#{self.conn_id} {self.peer} device={self.device_id}>"
