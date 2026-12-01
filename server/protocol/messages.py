"""JSON message models for the device protocol."""

from __future__ import annotations

from typing import Any, Dict, List, Optional

from pydantic import BaseModel, Field


class ErrorCodes:
    CAMERA_PERMISSION_DENIED = "CAMERA_PERMISSION_DENIED"
    CAMERA_UNAVAILABLE = "CAMERA_UNAVAILABLE"
    CAMERA_BUSY = "CAMERA_BUSY"
    UNSUPPORTED_CONTROL = "UNSUPPORTED_CONTROL"
    INVALID_ARGUMENT = "INVALID_ARGUMENT"
    CAPTURE_FAILED = "CAPTURE_FAILED"
    REQUEST_TIMEOUT = "REQUEST_TIMEOUT"
    PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE"
    INTERNAL_ERROR = "INTERNAL_ERROR"
    RATE_LIMITED = "RATE_LIMITED"
    DEVICE_OFFLINE = "DEVICE_OFFLINE"
    DEVICE_DISCONNECTED = "DEVICE_DISCONNECTED"
    UNKNOWN_ACTION = "UNKNOWN_ACTION"
    NOT_REGISTERED = "NOT_REGISTERED"
    STREAM_NOT_ACTIVE = "STREAM_NOT_ACTIVE"
    THERMAL_LIMIT = "THERMAL_LIMIT"


class RegisterMessage(BaseModel):
    type: str = "register"
    protocol_version: int = 1
    device_id: str
    device_name: str = "Android Camera"
    app_version: str = "0.1.0"
    platform: str = "android"
    capabilities: Dict[str, Any] = Field(default_factory=dict)


class CommandMessage(BaseModel):
    type: str = "command"
    request_id: str
    action: str
    params: Dict[str, Any] = Field(default_factory=dict)
    # How long the gateway waits for the reply. The phone abandons the
    # command after this, so a stuck camera call never blocks later commands.
    timeout_ms: Optional[int] = None


class ResponseMessage(BaseModel):
    type: str = "response"
    request_id: str
    success: bool
    data: Optional[Dict[str, Any]] = None
    error: Optional[Dict[str, str]] = None


class StatusMessage(BaseModel):
    type: str = "status"
    device_id: str
    state: str  # idle | capturing | streaming | error
    camera_id: Optional[str] = None
    stream_id: Optional[str] = None
    last_error: Optional[str] = None


class HeartbeatMessage(BaseModel):
    type: str = "heartbeat"
    device_id: str
    timestamp_ms: int


def parse_control(data: bytes) -> Dict[str, Any]:
    import json

    return json.loads(data.decode("utf-8"))


def to_json_bytes(obj: BaseModel | Dict[str, Any]) -> bytes:
    import json

    if isinstance(obj, BaseModel):
        return obj.model_dump_json().encode("utf-8")
    return json.dumps(obj, separators=(",", ":")).encode("utf-8")