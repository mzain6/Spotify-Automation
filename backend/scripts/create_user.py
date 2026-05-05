#!/usr/bin/env python3
"""Create a dashboard user (bcrypt password hash stored in SQLite)."""

from __future__ import annotations

import argparse
import asyncio
import os
import sys

# Allow running as `python scripts/create_user.py` from backend/
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


async def main_async() -> None:
    from auth import hash_password
    from database import create_user, get_user_by_username, init_db

    parser = argparse.ArgumentParser(description="Create a user in the local SQLite DB")
    parser.add_argument("username", help="Login username (stored lowercased)")
    parser.add_argument("password", help="Plain password (not logged)")
    args = parser.parse_args()

    await init_db()
    u = args.username.strip().lower()
    existing = await get_user_by_username(u)
    if existing:
        print(f"User already exists: {u}", file=sys.stderr)
        sys.exit(1)
    h = hash_password(args.password)
    row = await create_user(u, h)
    print(f"Created user id={row['id']} username={row['username']}")


def main() -> None:
    asyncio.run(main_async())


if __name__ == "__main__":
    main()
