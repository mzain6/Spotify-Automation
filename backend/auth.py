"""JWT auth, password hashing, and optional registration rate limiting."""

from __future__ import annotations

import os
import time
from collections import deque
from typing import Any

from dotenv import load_dotenv
from fastapi import Depends, HTTPException, Request
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
import bcrypt
from jose import JWTError, jwt

load_dotenv()

JWT_SECRET = os.getenv("JWT_SECRET", "change-me-in-production")
JWT_ALGORITHM = "HS256"
ACCESS_TOKEN_EXPIRE_MINUTES = int(os.getenv("ACCESS_TOKEN_EXPIRE_MINUTES", "60"))

http_bearer = HTTPBearer(auto_error=False)


def hash_password(plain: str) -> str:
    data = plain.encode("utf-8")
    if len(data) > 72:
        data = data[:72]
    return bcrypt.hashpw(data, bcrypt.gensalt()).decode("ascii")


def verify_password(plain: str, password_hash: str) -> bool:
    if not password_hash:
        return False
    try:
        data = plain.encode("utf-8")
        if len(data) > 72:
            data = data[:72]
        return bcrypt.checkpw(data, password_hash.encode("ascii"))
    except (ValueError, TypeError):
        return False


def create_access_token(*, user_id: int, username: str) -> str:
    from datetime import datetime, timedelta, timezone

    now = datetime.now(timezone.utc)
    expire = now + timedelta(minutes=ACCESS_TOKEN_EXPIRE_MINUTES)
    payload: dict[str, Any] = {
        "sub": str(user_id),
        "username": username,
        "iat": int(now.timestamp()),
        "exp": int(expire.timestamp()),
    }
    return jwt.encode(payload, JWT_SECRET, algorithm=JWT_ALGORITHM)


def decode_access_token(token: str) -> dict[str, Any]:
    return jwt.decode(token, JWT_SECRET, algorithms=[JWT_ALGORITHM])


class RegistrationRateLimiter:
    """Simple in-memory sliding window: max `limit` hits per `window_sec` per client IP."""

    def __init__(self, limit: int = 5, window_sec: float = 600.0) -> None:
        self._limit = limit
        self._window_sec = window_sec
        self._hits: dict[str, deque[float]] = {}

    def check(self, client_ip: str) -> None:
        now = time.monotonic()
        dq = self._hits.setdefault(client_ip, deque())
        while dq and now - dq[0] > self._window_sec:
            dq.popleft()
        if len(dq) >= self._limit:
            raise HTTPException(
                status_code=429,
                detail={"reason": "RATE_LIMITED"},
            )
        dq.append(now)


registration_rate_limiter = RegistrationRateLimiter()


def client_ip(request: Request) -> str:
    forwarded = request.headers.get("x-forwarded-for")
    if forwarded:
        return forwarded.split(",")[0].strip() or "unknown"
    if request.client:
        return request.client.host or "unknown"
    return "unknown"


async def get_current_user(
    creds: HTTPAuthorizationCredentials | None = Depends(http_bearer),
) -> dict[str, Any]:
    from database import get_user_by_id

    if creds is None or not creds.credentials:
        raise HTTPException(
            status_code=401,
            detail={"reason": "MISSING_TOKEN"},
        )
    token = creds.credentials.strip()
    try:
        payload = decode_access_token(token)
    except JWTError:
        raise HTTPException(
            status_code=401,
            detail={"reason": "INVALID_TOKEN"},
        )
    sub = payload.get("sub")
    if sub is None:
        raise HTTPException(
            status_code=401,
            detail={"reason": "INVALID_TOKEN"},
        )
    try:
        user_id = int(sub)
    except (TypeError, ValueError):
        raise HTTPException(
            status_code=401,
            detail={"reason": "INVALID_TOKEN"},
        )
    user = await get_user_by_id(user_id)
    if user is None:
        raise HTTPException(
            status_code=401,
            detail={"reason": "USER_NOT_FOUND"},
        )
    return user


async def get_user_from_ws_token(token: str | None) -> dict[str, Any]:
    """Validate JWT from WebSocket query param; same rules as HTTP bearer."""
    from database import get_user_by_id

    if not token or not token.strip():
        raise HTTPException(status_code=401, detail={"reason": "MISSING_TOKEN"})
    try:
        payload = decode_access_token(token.strip())
    except JWTError:
        raise HTTPException(status_code=401, detail={"reason": "INVALID_TOKEN"})
    sub = payload.get("sub")
    if sub is None:
        raise HTTPException(status_code=401, detail={"reason": "INVALID_TOKEN"})
    try:
        user_id = int(sub)
    except (TypeError, ValueError):
        raise HTTPException(status_code=401, detail={"reason": "INVALID_TOKEN"})
    user = await get_user_by_id(user_id)
    if user is None:
        raise HTTPException(status_code=401, detail={"reason": "USER_NOT_FOUND"})
    return user
