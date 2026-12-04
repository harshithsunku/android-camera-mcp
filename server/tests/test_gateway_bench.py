"""Gateway support for bench actions (probe / burst / wait_change) and host-clock times."""

import asyncio
import time
from datetime import datetime

from test_gateway import FakeDevice, _start_gateway


def test_bench_actions_pass_through_with_image():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()

            task = asyncio.create_task(
                gw.send_command("android-test", "probe", {"rois": [{"x": 0.1, "y": 0.1, "w": 0.1, "h": 0.1}]}, timeout=5)
            )
            cmd = await dev.recv()
            assert cmd["action"] == "probe"
            assert cmd["params"]["rois"][0]["w"] == 0.1
            await dev.send({"type": "response", "request_id": cmd["request_id"], "success": True,
                            "data": {"frames": 150, "rois": [{"id": "roi1", "state": "blinking"}]}})
            result = await task
            assert result["success"] and result["data"]["rois"][0]["state"] == "blinking"

            task = asyncio.create_task(gw.send_command("android-test", "burst", {"frames": 4}, timeout=5))
            cmd = await dev.recv()
            assert cmd["action"] == "burst"
            await dev.reply_capture(cmd, b"\xff\xd8sheet")
            result = await task
            assert result["success"] and result["image"] == b"\xff\xd8sheet"

            task = asyncio.create_task(gw.send_command("android-test", "wait_change", {"mode": "change"}, timeout=5))
            cmd = await dev.recv()
            assert cmd["action"] == "wait_change"
            await dev.send({"type": "response", "request_id": cmd["request_id"], "success": True,
                            "data": {"triggered": False, "reason": "timeout"}})
            result = await task
            assert result["success"] and result["data"]["reason"] == "timeout"
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_phone_times_are_converted_to_host_clock():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()
            skew_ms = 5_000  # phone clock runs 5 s behind the host
            now_ms = time.time() * 1000
            await dev.send({"type": "heartbeat", "device_id": dev.device_id, "timestamp_ms": now_ms - skew_ms})
            ack = await dev.recv()
            assert ack["type"] == "heartbeat_ack"

            info = await gw.get_device("android-test")
            assert abs(info["clock_offset_ms"] - skew_ms) < 500

            task = asyncio.create_task(gw.capture("android-test", timeout=5))
            cmd = await dev.recv()
            phone_capture_ms = time.time() * 1000 - skew_ms
            await dev.send({"type": "response", "request_id": cmd["request_id"], "success": True,
                            "data": {"width": 1, "height": 1, "payload_follows": True,
                                     "captured_at_ms": phone_capture_ms}})
            await dev.send_jpeg(b"\xff\xd8x")
            result = await task
            data = result["data"]
            assert abs(data["clock_offset_ms"] - skew_ms) < 500
            host = datetime.fromisoformat(data["host_captured_at"]).timestamp() * 1000
            assert abs(host - time.time() * 1000) < 1500
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_results_without_phone_times_are_left_alone():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()
            await dev.send({"type": "heartbeat", "device_id": dev.device_id, "timestamp_ms": time.time() * 1000})
            await dev.recv()
            task = asyncio.create_task(gw.send_command("android-test", "set_zoom", {"zoom_ratio": 2.0}, timeout=5))
            cmd = await dev.recv()
            await dev.send({"type": "response", "request_id": cmd["request_id"], "success": True,
                            "data": {"zoom_ratio": 2.0}})
            result = await task
            assert "host_captured_at" not in result["data"]
            assert "clock_offset_ms" not in result["data"]
        finally:
            await gw.stop()

    asyncio.run(scenario())
