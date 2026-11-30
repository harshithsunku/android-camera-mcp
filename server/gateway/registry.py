"""In-memory device registry for connected Android camera agents."""

from __future__ import annotations

import asyncio
import time
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional


@dataclass
class DeviceInfo:
    device_id: str
    device_name: str
    app_version: str
    platform: str
    capabilities: Dict[str, Any]
    protocol_version: int
    connected_at: float
    last_seen: float
    state: str = "idle"
    camera_id: Optional[str] = None
    stream_id: Optional[str] = None
    writer: Optional[asyncio.StreamWriter] = field(default=None, repr=False)
    reader: Optional[asyncio.StreamReader] = field(default=None, repr=False)

    def touch(self) -> None:
        self.last_seen = time.time()

    def to_public(self) -> Dict[str, Any]:
        return {
            "device_id": self.device_id,
            "device_name": self.device_name,
            "app_version": self.app_version,
            "platform": self.platform,
            "capabilities": self.capabilities,
            "protocol_version": self.protocol_version,
            "state": self.state,
            "camera_id": self.camera_id,
            "stream_id": self.stream_id,
            "connected_at": self.connected_at,
            "last_seen": self.last_seen,
            "online": True,
        }


class DeviceRegistry:
    """Thread-safe (asyncio) registry of connected devices."""

    def __init__(self) -> None:
        self._devices: Dict[str, DeviceInfo] = {}
        self._lock = asyncio.Lock()

    async def register(self, info: DeviceInfo) -> None:
        async with self._lock:
            # Close previous connection for same device_id if any
            old = self._devices.get(info.device_id)
            if old and old.writer and not old.writer.is_closing():
                try:
                    old.writer.close()
                    await old.writer.wait_closed()
                except Exception:
                    pass
            self._devices[info.device_id] = info

    async def unregister(self, device_id: str) -> None:
        async with self._lock:
            self._devices.pop(device_id, None)

    async def get(self, device_id: str) -> Optional[DeviceInfo]:
        async with self._lock:
            return self._devices.get(device_id)

    async def list_devices(self) -> List[Dict[str, Any]]:
        async with self._lock:
            return [d.to_public() for d in self._devices.values()]

    async def update_state(
        self,
        device_id: str,
        state: Optional[str] = None,
        camera_id: Optional[str] = None,
        stream_id: Optional[str] = None,
    ) -> None:
        async with self._lock:
            dev = self._devices.get(device_id)
            if not dev:
                return
            if state is not None:
                dev.state = state
            if camera_id is not None:
                dev.camera_id = camera_id
            if stream_id is not None:
                dev.stream_id = stream_id
            dev.touch()

    async def touch(self, device_id: str) -> None:
        async with self._lock:
            dev = self._devices.get(device_id)
            if dev:
                dev.touch()