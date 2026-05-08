"""Pydantic request/response models for auth, tasks, devices, and runs."""

from __future__ import annotations

import re
from typing import Any

from pydantic import BaseModel, Field, field_validator


class LoginRequest(BaseModel):
    username: str = Field(..., min_length=1, max_length=64)
    password: str = Field(..., min_length=1, max_length=256)


class RegisterRequest(BaseModel):
    username: str = Field(..., min_length=3, max_length=32)
    password: str = Field(..., min_length=8, max_length=128)

    @field_validator("username")
    @classmethod
    def username_chars(cls, v: str) -> str:
        s = v.strip().lower()
        if not re.match(r"^[a-z0-9_.-]+$", s):
            raise ValueError("username must match ^[A-Za-z0-9_.-]+$")
        return s

    @field_validator("password")
    @classmethod
    def password_strength(cls, v: str) -> str:
        if not re.search(r"[A-Za-z]", v):
            raise ValueError("password must contain at least one letter")
        if not re.search(r"\d", v):
            raise ValueError("password must contain at least one digit")
        return v


class TokenResponse(BaseModel):
    access_token: str
    token_type: str = "bearer"


class UserOut(BaseModel):
    id: int
    username: str


class LoginResponse(TokenResponse):
    pass


class RegisterResponse(TokenResponse):
    user: UserOut


class TaskCreate(BaseModel):
    task_name: str = Field(..., min_length=1, max_length=200)
    action_type: str = Field(..., min_length=1, max_length=100)
    search_query: str = ""
    action_params: dict[str, Any] = Field(default_factory=dict)


class TaskUpdate(BaseModel):
    task_name: str | None = Field(None, min_length=1, max_length=200)
    action_type: str | None = Field(None, min_length=1, max_length=100)
    search_query: str | None = None
    action_params: dict[str, Any] | None = None


class TaskOut(BaseModel):
    id: int
    task_name: str
    action_type: str
    search_query: str
    action_params: dict[str, Any]
    created_at: str
    updated_at: str


class DeviceOut(BaseModel):
    device_id: str
    label: str | None = None
    status: str
    capabilities: list[str] = Field(default_factory=list)
    last_seen: str
    app_version: str | None = None


class RunOut(BaseModel):
    run_id: str
    task_id: int
    device_id: str
    status: str
    start_time: str
    end_time: str | None = None
    command_id: str


class RunEventOut(BaseModel):
    id: int
    run_id: str
    command_id: str
    event_type: str
    reason_code: str | None = None
    payload: dict[str, Any] | None = None
    timestamp: str


class SendCommandRequest(BaseModel):
    task_id: int
    device_id: str = Field(..., min_length=1)


class SendCommandResponse(BaseModel):
    command_id: str
    run_id: str
    status: str = "dispatched"
class SessionCreate(BaseModel):
    task_id: int
    device_id: str
    start_time: str # ISO format or HH:MM
    end_time: str   # ISO format or HH:MM


class SessionOut(BaseModel):
    id: int
    task_id: int
    device_id: str
    start_time: str
    end_time: str
    status: str
    created_at: str
