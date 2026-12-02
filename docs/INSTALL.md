# Install and update

## Android APK

1. Download the latest debug APK from [GitHub Releases](https://github.com/sinhsac/android-camera-mcp/releases) (or scan the QR code in the README).
2. On the phone: allow install from the browser / file manager if prompted.
3. Open **Android Camera Agent**, grant **Camera** (and **Notifications** on Android 13+).
4. Optional: tap **Allow background running** so Android does not kill the agent with the screen off.

### Update APK

Install the newer APK over the existing one (same package id). Settings (gateway host/port) and SQLite logs are kept across updates.

Signed release APKs are not published yet; CI produces a debug-signed APK suitable for personal / LAN use.

---

## Server (gateway + MCP)

Requires **Python 3.10+**. Published on PyPI as [`android-camera-mcp`](https://pypi.org/project/android-camera-mcp/) and listed in the Official MCP Registry as `io.github.sinhsac/android-camera-mcp`.

### Option A — Install from PyPI / `uvx` (Recommended)

```bash
# Run directly with uvx (no manual virtualenv needed)
uvx --from "android-camera-mcp[mdns]" android-camera-mcp gateway

# Or install globally / into your active environment with pip
pip install "android-camera-mcp[mdns]"
android-camera-mcp gateway
```

To omit optional mDNS discovery (`zeroconf`), install `android-camera-mcp` without `[mdns]`.

#### Update PyPI package

```bash
pip install -U "android-camera-mcp[mdns]"
# Or refresh cached uvx version:
uvx --refresh android-camera-mcp --version
```

### Option B — Install from source

```bash
git clone https://github.com/sinhsac/android-camera-mcp.git
cd android-camera-mcp/server
python -m venv .venv
source .venv/bin/activate   # Windows: .venv\Scripts\activate
pip install -e ".[mdns]"    # or: pip install -e .
```

### Run the gateway (long-lived)

```bash
android-camera-mcp gateway
# Source checkout equivalent: python main.py gateway
# Listens 0.0.0.0:8765 for phones, 127.0.0.1:8766 for MCP clients.
# Advertises _android-camera-mcp._tcp via mDNS when zeroconf is installed.
# Disable mDNS with: android-camera-mcp gateway --no-mdns
```

### Point the phone at the PC

- **Automatic discovery:** with `zeroconf` (`[mdns]`) installed on the PC, tap **Discover** on the phone and pick the gateway.
- **Manual:** enter the PC's LAN IP and port `8765`, tap **Connect**.

### Configure your MCP client (Antigravity, Claude Desktop, Cursor, Kiro, …)

Each client starts its own `stdio` process:

**Antigravity CLI:**
```bash
agy mcp add android-camera uvx android-camera-mcp
```

**Claude Desktop / Cursor / Kiro (`mcpServers` JSON using `uvx`):**
```json
{
  "mcpServers": {
    "android-camera": {
      "command": "uvx",
      "args": ["android-camera-mcp"]
    }
  }
}
```

**Or using a `pip`-installed binary:**
```json
{
  "mcpServers": {
    "android-camera": {
      "command": "android-camera-mcp",
      "args": ["mcp"]
    }
  }
}
```

**Or from a source checkout:**
```json
{
  "mcpServers": {
    "android-camera": {
      "command": "/absolute/path/to/android-camera-mcp/server/.venv/bin/python",
      "args": ["/absolute/path/to/android-camera-mcp/server/main.py", "mcp"]
    }
  }
}
```

Optional environment variables supported by the MCP server:
- `ANDROID_CAMERA_API_HOST` (default `127.0.0.1`)
- `ANDROID_CAMERA_API_PORT` (default `8766`)

Restarting the MCP client does **not** drop the phone connection; only the gateway process owns the TCP session.

---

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
