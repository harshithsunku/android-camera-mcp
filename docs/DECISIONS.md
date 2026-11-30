# Architecture Decision Records

## ADR-001: Android is the camera device

**Decision:** The camera hardware is an Android phone running a native app.

**Reason:** Reuse existing phone camera quality, zoom/lens options and camera controls rather than buying a specialized USB camera.

## ADR-002: Hybrid image acquisition

**Decision:** Use on-demand snapshots by default and optional temporary streaming.

**Reason:** Lower bandwidth, battery and thermal load while retaining the ability to observe motion or changing scenes when required.

## ADR-003: Android initiates TCP

**Decision:** Android runs as a TCP client and connects to a gateway listener.

**Reason:** Easier reconnection and avoids requiring inbound connectivity to the phone.

**Trade-off:** Gateway must be reachable on the LAN and the protocol needs robust framing/reconnect handling.

## ADR-004: MCP is server-side

**Decision:** Android implements only the device protocol. MCP is implemented by the gateway/server.

**Reason:** Keeps Android simpler and allows MCP SDK changes without changing the camera agent.

## ADR-005: GitHub Actions builds APK

**Decision:** APK build is a required CI deliverable.

**Reason:** Repeatable builds and downloadable APK artifacts without requiring a local Android development environment for every build.
