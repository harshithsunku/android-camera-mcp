"""Length-prefixed frame codec for the Android Camera device protocol.

Wire format:
  4-byte big-endian unsigned length + payload

Payload:
  1-byte kind (0x01 = JSON control, 0x02 = binary JPEG)
  remaining bytes = content
"""

from __future__ import annotations

import struct
from enum import IntEnum
from typing import Optional, Tuple


class MessageKind(IntEnum):
    JSON = 0x01
    JPEG = 0x02


# Conservative limit for still images (20 MiB)
MAX_FRAME_SIZE = 20 * 1024 * 1024


class FrameEncoder:
    """Encode control or binary messages into wire frames."""

    @staticmethod
    def encode_json(data: bytes) -> bytes:
        if not isinstance(data, (bytes, bytearray)):
            raise TypeError("JSON payload must be bytes")
        payload = bytes([MessageKind.JSON]) + data
        if len(payload) > MAX_FRAME_SIZE:
            raise ValueError(f"Frame too large: {len(payload)} > {MAX_FRAME_SIZE}")
        return struct.pack(">I", len(payload)) + payload

    @staticmethod
    def encode_jpeg(data: bytes) -> bytes:
        if not isinstance(data, (bytes, bytearray)):
            raise TypeError("JPEG payload must be bytes")
        payload = bytes([MessageKind.JPEG]) + data
        if len(payload) > MAX_FRAME_SIZE:
            raise ValueError(f"Frame too large: {len(payload)} > {MAX_FRAME_SIZE}")
        return struct.pack(">I", len(payload)) + payload


class FrameDecoder:
    """Incremental decoder that handles partial TCP reads."""

    def __init__(self, max_size: int = MAX_FRAME_SIZE):
        self._buffer = bytearray()
        self._max_size = max_size

    def feed(self, data: bytes) -> None:
        if not data:
            return
        self._buffer.extend(data)
        # Prevent unbounded growth on malformed input
        if len(self._buffer) > self._max_size + 4:
            # Keep only the last potential header + max payload
            excess = len(self._buffer) - (self._max_size + 4)
            del self._buffer[:excess]

    def decode_one(self) -> Optional[Tuple[MessageKind, bytes]]:
        """Return (kind, payload) or None if a full frame is not yet available."""
        if len(self._buffer) < 4:
            return None

        length = struct.unpack(">I", self._buffer[:4])[0]
        if length == 0 or length > self._max_size:
            # Invalid length – discard header and let caller decide
            del self._buffer[:4]
            raise ValueError(f"Invalid frame length: {length}")

        total = 4 + length
        if len(self._buffer) < total:
            return None

        frame = bytes(self._buffer[4:total])
        del self._buffer[:total]

        if not frame:
            raise ValueError("Empty frame payload")

        kind = MessageKind(frame[0])
        content = frame[1:]
        return kind, content

    def reset(self) -> None:
        self._buffer.clear()

    @property
    def buffered(self) -> int:
        return len(self._buffer)