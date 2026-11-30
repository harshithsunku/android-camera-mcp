"""Gateway behaviour with a fake Android agent over real TCP sockets."""

import asyncio
import json

from gateway.rate_limit import RateLimiter
from gateway.server import GatewayServer
from protocol.framing import FrameDecoder, FrameEncoder, MessageKind


class FakeDevice:
    def __init__(self, port: int, device_id: str = "android-test"):
        self.port = port
        self.device_id = device_id
        self.decoder = FrameDecoder()

    async def connect(self):
        self.reader, self.writer = await asyncio.open_connection("127.0.0.1", self.port)
        await self.send({"type": "register", "device_id": self.device_id, "capabilities": {}})
        ack = await self.recv()
        assert ack["request_id"] == "register"

    async def send(self, obj):
        self.writer.write(FrameEncoder.encode_json(json.dumps(obj).encode()))
        await self.writer.drain()

    async def send_jpeg(self, data: bytes):
        self.writer.write(FrameEncoder.encode_jpeg(data))
        await self.writer.drain()

    async def recv(self):
        while True:
            frame = self.decoder.decode_one()
            if frame:
                return json.loads(frame[1])
            data = await self.reader.read(65536)
            if not data:
                raise EOFError
            self.decoder.feed(data)

    async def reply_capture(self, cmd, jpeg: bytes, delay_before_jpeg: float = 0.0):
        await self.send(
            {
                "type": "response",
                "request_id": cmd["request_id"],
                "success": True,
                "data": {"width": 1, "height": 1, "payload_follows": True},
            }
        )
        await asyncio.sleep(delay_before_jpeg)
        await self.send_jpeg(jpeg)


async def _start_gateway():
    gw = GatewayServer(
        host="127.0.0.1",
        port=0,
        rate_limiter=RateLimiter(min_capture_interval_s=0.0),
    )
    await gw.start()
    gw.port = gw._server.sockets[0].getsockname()[1]
    return gw


def test_reconnect_keeps_new_registration():
    async def scenario():
        gw = await _start_gateway()
        try:
            old = FakeDevice(gw.port)
            await old.connect()
            new = FakeDevice(gw.port)
            await new.connect()
            await asyncio.sleep(0.2)  # let the old handler run its cleanup

            devices = await gw.list_devices()
            assert [d["device_id"] for d in devices] == ["android-test"]
            assert devices[0]["online"] is True

            task = asyncio.create_task(gw.capture("android-test", timeout=5))
            cmd = await new.recv()
            assert cmd["action"] == "capture"
            await new.reply_capture(cmd, b"\xff\xd8new")
            result = await task
            assert result["success"] and result["image"] == b"\xff\xd8new"
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_slow_jpeg_is_waited_for():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()
            task = asyncio.create_task(gw.capture("android-test", timeout=10))
            cmd = await dev.recv()
            await dev.reply_capture(cmd, b"\xff\xd8slow", delay_before_jpeg=2.5)
            result = await task
            assert result["success"] and result["image"] == b"\xff\xd8slow"
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_late_jpeg_is_not_attached_to_next_capture():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()

            first = await gw.capture("android-test", timeout=0.3)
            assert first["error"]["code"] == "REQUEST_TIMEOUT"
            stale_cmd = await dev.recv()
            await dev.reply_capture(stale_cmd, b"\xff\xd8stale")

            await asyncio.sleep(2.1)  # error cooldown
            task = asyncio.create_task(gw.capture("android-test", timeout=5))
            cmd = await dev.recv()
            await dev.reply_capture(cmd, b"\xff\xd8fresh")
            result = await task
            assert result["success"] and result["image"] == b"\xff\xd8fresh"
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_framing_error_closes_connection():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()
            dev.writer.write(b"\xff\xff\xff\xff garbage")
            await dev.writer.drain()
            data = await asyncio.wait_for(dev.reader.read(100), timeout=2)
            assert data == b""
            await asyncio.sleep(0.1)
            assert await gw.list_devices() == []
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_local_api_roundtrip():
    from gateway.api import ApiServer
    from mcp_server.gateway_client import GatewayClient, GatewayUnavailable

    async def scenario():
        gw = await _start_gateway()
        api = ApiServer(gw, host="127.0.0.1", port=0)
        await api.start()
        api_port = api._server.sockets[0].getsockname()[1]
        client = GatewayClient(port=api_port)
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()
            devices = await client.list_devices()
            assert devices[0]["device_id"] == "android-test"

            task = asyncio.create_task(
                client.capture("android-test", max_dimension=1600, timeout=5)
            )
            cmd = await dev.recv()
            assert cmd["params"]["max_dimension"] == 1600
            await dev.reply_capture(cmd, b"\xff\xd8api")
            result = await task
            assert result["success"] and result["image"] == b"\xff\xd8api"

            bad = await client.send_command("android-test", "stream_start", timeout=1)
            assert bad["error"]["code"] == "UNKNOWN_ACTION"
        finally:
            await api.stop()
            await gw.stop()

        try:
            await GatewayClient(port=api_port, connect_timeout=1).list_devices()
        except GatewayUnavailable:
            pass
        else:
            raise AssertionError("expected GatewayUnavailable")

    asyncio.run(scenario())
