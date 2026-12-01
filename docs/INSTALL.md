# Install and update

## Android APK

1. Download the latest debug APK from [GitHub Releases](https://github.com/sinhsac/android-camera-mcp/releases) (or the Actions artifact).
2. On the phone: allow install from the browser / file manager if prompted.
3. Open **Camera Agent**, grant **Camera** (and notifications on Android 13+).
4. Optional: tap **Allow background running** so Android does not kill the agent with the screen off.

### Update

Install the newer APK over the existing one (same package id). Settings (gateway host/port) are kept. Logs in SQLite are kept across updates.

Signed release APKs are not published yet; the CI produces a debug-signed APK suitable for personal / LAN use.

## Server (gateway + MCP)

Requires **Python 3.10+**.

```bash
cd server
python -m venv .venv
source .venv/bin/activate   # Windows: .venv\Scripts\activate
pip install -e .
# Optional LAN discovery:
pip install '.[mdns]'       # or: pip install zeroconf
```

### Run the gateway (long-lived)

```bash
python main.py gateway
# Listens 0.0.0.0:8765 for phones, 127.0.0.1:8766 for MCP clients.
# Advertises _android-camera-mcp._tcp via mDNS when zeroconf is installed.
# Disable with: python main.py gateway --no-mdns
```

### Point the phone at the PC

- Manual: enter the PC’s LAN IP and port `8765`, tap **Connect**.
- Discovery: with `zeroconf` installed on the PC, tap **Discover** on the phone, pick the gateway.

### MCP client (Claude Desktop, Cursor, …)

Each client starts its own stdio process:

```json
{
  "mcpServers": {
    "android-camera": {
      "command": "python",
      "args": ["/absolute/path/to/server/main.py", "mcp"]
    }
  }
}
```

Restarting the MCP client does **not** drop the phone connection; only the gateway process owns the TCP session.

## Multiple phones

The gateway registry supports several devices at once. Each phone needs a unique `device_id` (derived from `ANDROID_ID`). Call `camera_list` and pass the desired `device_id` to capture tools. Concurrent captures on different phones are independent; commands for one phone are still FIFO-queued.

## Device logs on the server

When a phone is online it periodically uploads unsynced log rows. On the gateway host they are stored under:

```text
~/.android-camera-mcp/device-logs/<device_id>/logs.jsonl
```

## Firewall

- PC: allow inbound TCP **8765** from the LAN (phones).
- Keep **8766** bound to `127.0.0.1` (default) so only local MCP clients can talk to the control API.
- This system is intended for a **trusted home LAN** (no pairing token; see ADR-008).
