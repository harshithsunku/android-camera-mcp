#!/usr/bin/env python3
"""Drive the Android Emulator + real Camera Gateway to capture UI screenshots."""

from __future__ import annotations

import asyncio
import glob
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

from android_camera_mcp.mcp_server.gateway_client import GatewayClient

PKG = "com.androidcameramcp.agent.debug"
OUT_DIR = Path("screenshots")


def run(cmd: list[str], *, check: bool = True, binary: bool = False):
    res = subprocess.run(cmd, check=check, capture_output=True)
    return res.stdout if binary else res.stdout.decode("utf-8", errors="replace")


def adb(*args: str, check: bool = True, binary: bool = False):
    return run(["adb", *args], check=check, binary=binary)


def dump_ui() -> ET.Element:
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    xml_txt = adb("shell", "cat", "/sdcard/ui.xml")
    return ET.fromstring(xml_txt)


def find_center(root: ET.Element, res_id: str) -> tuple[int, int] | None:
    for node in root.iter("node"):
        rid = node.attrib.get("resource-id", "")
        if rid == res_id or rid.endswith(f":id/{res_id}"):
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.attrib.get("bounds", ""))
            if m:
                x1, y1, x2, y2 = map(int, m.groups())
                return (x1 + x2) // 2, (y1 + y2) // 2
    return None


def tap_id(res_id: str, wait: float = 1.5) -> None:
    root = dump_ui()
    pt = find_center(root, res_id)
    if pt is None:
        raise RuntimeError(f"Could not find resource-id={res_id}")
    adb("shell", "input", "tap", str(pt[0]), str(pt[1]))
    time.sleep(wait)


def screencap(name: str) -> None:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    data = adb("exec-out", "screencap", "-p", binary=True)
    path = OUT_DIR / name
    path.write_bytes(data)
    print(f"Saved {path} ({len(data)} bytes)")


async def run_ai_commands() -> None:
    client = GatewayClient(host="127.0.0.1", port=8766)
    dev_id = None
    for attempt in range(40):
        try:
            devs = await client.list_devices()
            if devs and devs[0].get("online"):
                dev_id = devs[0]["device_id"]
                print(f"Emulator registered as {dev_id} (attempt {attempt + 1})")
                break
        except Exception as e:
            print(f"Waiting for gateway/device ({attempt + 1}): {e}")
        await asyncio.sleep(1.0)
    if not dev_id:
        raise RuntimeError("Emulator device did not register with gateway")

    # Run real MCP commands against the emulator camera so all tabs have rich live data
    for label, coro in [
        ("status", client.status(dev_id)),
        ("set_zoom", client.send_command(dev_id, "set_zoom", {"zoom_ratio": 1.2})),
        ("preview", client.preview(dev_id, max_dimension=640)),
        ("analyze", client.analyze(dev_id, max_dimension=1024)),
        ("capture", client.capture(dev_id, max_dimension=1280, preset="general")),
        ("set_zoom_reset", client.send_command(dev_id, "set_zoom", {"zoom_ratio": 1.0})),
    ]:
        try:
            r = await coro
            print(f"Command {label}: success={r.get('success')} err={r.get('error')}")
        except Exception as e:
            print(f"Command {label} exception: {e}")
        await asyncio.sleep(1.5)


def main() -> None:
    apks = sorted(glob.glob("app/build/outputs/apk/debug/*.apk"))
    if not apks:
        raise SystemExit("No debug APK found under app/build/outputs/apk/debug/")
    apk = apks[0]
    print(f"Installing {apk}")
    adb("install", "-r", "-g", apk)
    adb("shell", "pm", "grant", PKG, "android.permission.CAMERA", check=False)
    adb("shell", "pm", "grant", PKG, "android.permission.POST_NOTIFICATIONS", check=False)
    adb("shell", "dumpsys", "deviceidle", "whitelist", f"+{PKG}", check=False)

    # Pre-seed gateway host=10.0.2.2 (emulator -> host runner) and history_max_entries=200
    prefs_xml = (
        '<?xml version="1.0" encoding="utf-8" standalone="yes" ?>\n'
        "<map>\n"
        '    <string name="host">10.0.2.2</string>\n'
        '    <int name="port" value="8765" />\n'
        '    <boolean name="history_enabled" value="true" />\n'
        '    <int name="history_max_entries" value="200" />\n'
        '    <boolean name="history_save_preview_images" value="true" />\n'
        "</map>\n"
    )
    proc = subprocess.run(
        ["adb", "shell", f"run-as {PKG} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/agent.xml'"],
        input=prefs_xml.encode("utf-8"),
        check=True,
    )
    assert proc.returncode == 0

    # Start real Python Camera Gateway on host runner
    gw_log = open("gateway.log", "wb")
    gw = subprocess.Popen(
        [sys.executable, "server/main.py", "gateway", "--host", "0.0.0.0", "--port", "8765", "--api-port", "8766", "--no-mdns", "-v"],
        stdout=gw_log,
        stderr=gw_log,
    )
    try:
        time.sleep(2.0)
        adb("shell", "am", "start", "-n", f"{PKG}/com.androidcameramcp.agent.ui.MainActivity")
        time.sleep(3.5)

        # Tap Connect on Home tab
        tap_id("btnConnect", wait=2.5)

        asyncio.run(run_ai_commands())
        time.sleep(2.0)

        # 1. Camera (Home) tab
        screencap("01-camera.png")

        # 2. History tab (All)
        tap_id("nav_history", wait=2.0)
        screencap("02-history.png")

        # 3. Filter to Images & tap first image item -> Operation Detail
        tap_id("chipImages", wait=1.5)
        root = dump_ui()
        card_pt = None
        for node in root.iter("node"):
            if node.attrib.get("resource-id", "").endswith(":id/recyclerHistory"):
                for child in node:
                    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", child.attrib.get("bounds", ""))
                    if m:
                        x1, y1, x2, y2 = map(int, m.groups())
                        card_pt = ((x1 + x2) // 2, (y1 + y2) // 2)
                        break
                break
        if card_pt:
            adb("shell", "input", "tap", str(card_pt[0]), str(card_pt[1]))
            time.sleep(2.0)
            screencap("03-history-detail.png")
            adb("shell", "input", "keyevent", "4")
            time.sleep(1.2)
        else:
            print("WARNING: No image card found in recyclerHistory")

        # 4. Logs tab
        tap_id("nav_logs", wait=2.0)
        screencap("04-logs.png")

        # 5. Settings tab
        tap_id("nav_settings", wait=2.0)
        screencap("05-settings.png")
    finally:
        gw.terminate()
        try:
            gw.wait(timeout=5)
        except subprocess.TimeoutExpired:
            gw.kill()
        gw_log.close()


if __name__ == "__main__":
    main()
