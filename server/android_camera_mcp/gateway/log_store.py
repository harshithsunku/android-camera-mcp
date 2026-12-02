"""Persistent store for device logs uploaded from Android agents.

Each device writes into its own JSONL file under the configured directory:
  <log_dir>/<device_id>/logs.jsonl

Rows are append-only. The phone marks rows as synced after receiving an ack
with the uploaded ids, so re-uploads of the same id are possible but rare.
"""

from __future__ import annotations

import json
import logging
import time
from pathlib import Path
from typing import Any, Dict, List, Optional

logger = logging.getLogger("gateway.log_store")

DEFAULT_LOG_DIR = Path.home() / ".android-camera-mcp" / "device-logs"
MAX_ENTRY_BYTES = 64 * 1024
MAX_BATCH = 500


class DeviceLogStore:
    def __init__(self, root: Optional[Path] = None) -> None:
        self.root = Path(root) if root else DEFAULT_LOG_DIR
        self.root.mkdir(parents=True, exist_ok=True)

    def _path(self, device_id: str) -> Path:
        safe = "".join(c if c.isalnum() or c in "-_" else "_" for c in device_id)[:120]
        d = self.root / safe
        d.mkdir(parents=True, exist_ok=True)
        return d / "logs.jsonl"

    def ingest(self, device_id: str, entries: List[Dict[str, Any]]) -> List[int]:
        """Append entries and return the list of accepted log ids."""
        if not entries:
            return []
        accepted: List[int] = []
        path = self._path(device_id)
        try:
            with path.open("a", encoding="utf-8") as f:
                for raw in entries[:MAX_BATCH]:
                    if not isinstance(raw, dict):
                        continue
                    lid = raw.get("id")
                    if lid is None:
                        continue
                    try:
                        lid_int = int(lid)
                    except (TypeError, ValueError):
                        continue
                    row = {
                        "id": lid_int,
                        "ts": raw.get("ts"),
                        "level": raw.get("level"),
                        "tag": str(raw.get("tag") or "")[:200],
                        "message": str(raw.get("message") or "")[:4000],
                        "stack": (str(raw["stack"])[:8000] if raw.get("stack") else None),
                        "request_id": raw.get("request_id"),
                        "session": raw.get("session"),
                        "thread": raw.get("thread"),
                        "received_at": int(time.time() * 1000),
                    }
                    line = json.dumps(row, ensure_ascii=False, separators=(",", ":"))
                    if len(line.encode("utf-8")) > MAX_ENTRY_BYTES:
                        continue
                    f.write(line + "\n")
                    accepted.append(lid_int)
        except OSError as e:
            logger.warning("Failed to write device logs for %s: %s", device_id, e)
            return []
        if accepted:
            logger.info("Ingested %d log rows from %s", len(accepted), device_id)
        return accepted
