"""Packaging, CLI, and MCP Registry metadata consistency tests."""

from __future__ import annotations

import json
import sys
from pathlib import Path

import android_camera_mcp
from android_camera_mcp.cli import build_parser

SERVER_DIR = Path(__file__).resolve().parent.parent
REPO_DIR = SERVER_DIR.parent


def _read_pyproject_version() -> str:
    if sys.version_info >= (3, 11):
        import tomllib

        with (SERVER_DIR / "pyproject.toml").open("rb") as f:
            return tomllib.load(f)["project"]["version"]
    for line in (SERVER_DIR / "pyproject.toml").read_text(encoding="utf-8").splitlines():
        if line.strip().startswith("version"):
            return line.split("=", 1)[1].strip().strip('"')
    raise AssertionError("version not found in pyproject.toml")


def test_version_consistency():
    py_ver = _read_pyproject_version()
    assert android_camera_mcp.__version__ == py_ver

    server_json_path = REPO_DIR / "server.json"
    if server_json_path.exists():
        srv = json.loads(server_json_path.read_text(encoding="utf-8"))
        assert srv["version"] == py_ver
        assert srv["packages"][0]["version"] == py_ver
        readme = (SERVER_DIR / "README.md").read_text(encoding="utf-8")
        assert f"mcp-name: {srv['name']}" in readme


def test_cli_parser_defaults_and_subcommands():
    parser = build_parser()

    gw = parser.parse_args(["gateway", "--port", "9000", "--no-mdns"])
    assert gw.command == "gateway"
    assert gw.port == 9000
    assert gw.no_mdns is True

    mc = parser.parse_args(["mcp", "--api-host", "127.0.0.1", "--api-port", "8766"])
    assert mc.command == "mcp"
    assert mc.api_host == "127.0.0.1"
    assert mc.api_port == 8766


def test_legacy_main_module_imports():
    import main as legacy_main

    assert callable(legacy_main.main)
    assert callable(legacy_main.build_parser)
