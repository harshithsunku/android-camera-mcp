#!/usr/bin/env python3
"""Android Camera MCP – Gateway + MCP Server entry point.

Usage:
  python -m main                 # stdio MCP (for Claude Desktop / Cursor etc.)
  python -m main --tcp 8765      # also start TCP gateway on port 8765
  python -m main --host 0.0.0.0 --port 8765

The TCP gateway accepts connections from the Android Camera Agent.
The MCP server runs over stdio by default (compatible with most MCP clients).
"""

from __future__ import annotations

import argparse
import asyncio
import logging
import sys
from pathlib import Path

# Ensure the server package root is on sys.path when run as script
ROOT = Path(__file__).resolve().parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from gateway.server import GatewayServer
from mcp_server.tools import create_mcp_server


def setup_logging(verbose: bool = False) -> None:
    level = logging.DEBUG if verbose else logging.INFO
    logging.basicConfig(
        level=level,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
        datefmt="%H:%M:%S",
    )


async def run_gateway_only(host: str, port: int) -> None:
    gateway = GatewayServer(host=host, port=port)
    await gateway.start()
    logging.getLogger("main").info("Gateway running – press Ctrl+C to stop")
    try:
        while True:
            await asyncio.sleep(3600)
    except asyncio.CancelledError:
        pass
    finally:
        await gateway.stop()


def main() -> None:
    parser = argparse.ArgumentParser(description="Android Camera MCP Server")
    parser.add_argument(
        "--host",
        default="0.0.0.0",
        help="Gateway bind host (default 0.0.0.0)",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=8765,
        help="Gateway TCP port (default 8765)",
    )
    parser.add_argument(
        "--gateway-only",
        action="store_true",
        help="Run only the TCP gateway (no MCP stdio)",
    )
    parser.add_argument(
        "-v",
        "--verbose",
        action="store_true",
        help="Debug logging",
    )
    args = parser.parse_args()
    setup_logging(args.verbose)

    if args.gateway_only:
        asyncio.run(run_gateway_only(args.host, args.port))
        return

    # Combined mode: start gateway in background, then run MCP over stdio
    gateway = GatewayServer(host=args.host, port=args.port)
    mcp = create_mcp_server(gateway)

    async def _start_gateway() -> None:
        await gateway.start()

    # FastMCP / official MCP SDK uses its own event loop for stdio.
    # We start the gateway on the same loop before handing control to MCP.
    async def _combined() -> None:
        await gateway.start()
        # Run MCP stdio transport
        await mcp.run_stdio_async()

    try:
        asyncio.run(_combined())
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()