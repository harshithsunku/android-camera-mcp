"""--toolsets: every tool belongs to exactly one toolset; core keeps the original 15."""

import asyncio

import pytest

from android_camera_mcp.mcp_server.tools import TOOLSETS, build_instructions, create_mcp_server, parse_toolsets


def _names(toolsets=None):
    m = create_mcp_server(object(), toolsets=toolsets)
    return {t.name for t in asyncio.run(m.list_tools())}


def test_every_tool_is_in_exactly_one_toolset():
    all_tools = _names()
    grouped = [t for tools in TOOLSETS.values() for t in tools]
    assert len(grouped) == len(set(grouped)), "a tool is listed in two toolsets"
    assert set(grouped) == all_tools, f"unclassified: {all_tools - set(grouped)}; stale: {set(grouped) - all_tools}"


def test_core_is_the_original_fifteen():
    core = _names({"core"})
    assert len(core) == 15
    assert core == set(TOOLSETS["core"])


def test_subsets_and_instructions():
    names = _names(parse_toolsets("bench,target"))
    assert "camera_probe" in names and "camera_target_set" in names
    assert "camera_clip" not in names and "camera_view_save" not in names
    text = build_instructions({"core"})
    assert "camera_probe" not in text and "camera_target_set" not in text
    full = build_instructions()
    assert "camera_clip" in full and "camera_view_save" in full
    # Steps are numbered 1..N without gaps.
    nums = [int(line.split(".")[0]) for line in full.splitlines() if line[:1].isdigit()]
    assert nums == list(range(1, len(nums) + 1))


def test_parse_toolsets():
    assert parse_toolsets(None) == set(TOOLSETS)
    assert parse_toolsets("all") == set(TOOLSETS)
    assert parse_toolsets("bench") == {"core", "bench"}
    with pytest.raises(ValueError):
        parse_toolsets("bench,teleport")
