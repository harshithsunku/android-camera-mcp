#!/usr/bin/env python3
"""Backwards-compatible CLI entry point when running from a source checkout.

Prefer the installed console script (`android-camera-mcp`) or
`python -m android_camera_mcp` when installed via pip / uvx.
"""

from __future__ import annotations

import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from android_camera_mcp.cli import build_parser, main, run_gateway, run_mcp, setup_logging

__all__ = ["build_parser", "main", "run_gateway", "run_mcp", "setup_logging"]

if __name__ == "__main__":
    main()
