"""Optional mDNS / DNS-SD advertisement for the camera gateway.

Service type: _android-camera-mcp._tcp
Requires the optional dependency `zeroconf`. If it is not installed the
gateway still runs; discovery is simply unavailable.
"""

from __future__ import annotations

import logging
import socket
from typing import Optional

logger = logging.getLogger("gateway.mdns")

SERVICE_TYPE = "_android-camera-mcp._tcp.local."


def _primary_ip() -> str:
    """Best-effort LAN address used in the mDNS record."""
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
        finally:
            s.close()
    except OSError:
        return "127.0.0.1"


class MdnsAdvertiser:
    def __init__(self, port: int, name: str = "Android Camera MCP Gateway") -> None:
        self.port = port
        self.name = name
        self._zc = None
        self._info = None

    def start(self) -> bool:
        try:
            from zeroconf import ServiceInfo, Zeroconf
        except ImportError:
            logger.info(
                "zeroconf not installed — mDNS advertisement disabled "
                "(pip install zeroconf to enable LAN discovery)"
            )
            return False
        try:
            ip = _primary_ip()
            self._zc = Zeroconf()
            self._info = ServiceInfo(
                SERVICE_TYPE,
                f"{self.name}.{SERVICE_TYPE}",
                addresses=[socket.inet_aton(ip)],
                port=self.port,
                properties={"proto": "1", "path": "/"},
                server=f"{socket.gethostname()}.local.",
            )
            self._zc.register_service(self._info)
            logger.info("mDNS: advertising %s on %s:%s", SERVICE_TYPE, ip, self.port)
            return True
        except Exception as e:
            logger.warning("mDNS advertise failed: %s", e)
            self.stop()
            return False

    def stop(self) -> None:
        try:
            if self._zc and self._info:
                self._zc.unregister_service(self._info)
        except Exception:
            pass
        try:
            if self._zc:
                self._zc.close()
        except Exception:
            pass
        self._zc = None
        self._info = None
