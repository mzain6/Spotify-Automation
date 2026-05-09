import json
import os
from datetime import datetime, timezone
from typing import Any

import aiosqlite
from dotenv import load_dotenv

load_dotenv()

DATABASE_URL = os.getenv("DATABASE_URL", "./app.db")


async def init_db() -> None:
    async with aiosqlite.connect(DATABASE_URL) as db:
        await db.execute("PRAGMA journal_mode=WAL")
        await db.execute("PRAGMA synchronous=NORMAL")
        await db.execute(
            """
            CREATE TABLE IF NOT EXISTS command_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                device_id TEXT NOT NULL,
                action TEXT NOT NULL,
                success INTEGER NOT NULL,
                output TEXT,
                error TEXT,
                timestamp TEXT NOT NULL
            )
            """
        )
        await db.execute(
            """
            CREATE TABLE IF NOT EXISTS command_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                command_id TEXT NOT NULL,
                event_type TEXT NOT NULL,
                reason_code TEXT,
                payload TEXT,
                timestamp TEXT NOT NULL
            )
            """
        )
        await db.execute(
            """
            CREATE TABLE IF NOT EXISTS dispatched_commands (
                command_id TEXT PRIMARY KEY,
                command_type TEXT NOT NULL,
                device_id TEXT NOT NULL,
                status TEXT NOT NULL,
                last_event TEXT,
                last_payload TEXT,
                timestamp TEXT NOT NULL
            )
            """
        )
        await db.execute(
            """
            CREATE TABLE IF NOT EXISTS device_bindings (
                apk_instance_id TEXT PRIMARY KEY,
                android_id TEXT,
                last_device_id TEXT,
                label TEXT,
                last_seen TEXT NOT NULL
            )
            """
        )
        await db.execute(
            """
            CREATE INDEX IF NOT EXISTS idx_device_bindings_last_device_id
                ON device_bindings(last_device_id)
            """
        )
        await db.execute(
            """
            CREATE INDEX IF NOT EXISTS idx_device_bindings_android_id
                ON device_bindings(android_id)
            """
        )
        # Migration: add label column if table existed without it
        try:
            await db.execute("ALTER TABLE device_bindings ADD COLUMN label TEXT")
        except Exception:
            pass

        await db.execute(
            """
            CREATE TABLE IF NOT EXISTS users (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                username TEXT UNIQUE NOT NULL,
                password_hash TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
            """
        )
        await db.execute(
            """
            CREATE TABLE IF NOT EXISTS devices (
                device_id TEXT PRIMARY KEY,
                label TEXT,
                status TEXT NOT NULL DEFAULT 'offline',
                capabilities_json TEXT,
                last_seen TEXT NOT NULL,
                app_version TEXT
            )
            """
        )
        await db.execute(
            """
            CREATE TABLE IF NOT EXISTS tasks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                action_type TEXT NOT NULL,
                search_query TEXT,
                action_params_json TEXT NOT NULL,
                executed_at TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """
        )
        # Migration: add executed_at column if table existed without it
        try:
            await db.execute("ALTER TABLE tasks ADD COLUMN executed_at TEXT")
        except Exception:
            pass
        await db.execute(
            """
            CREATE TABLE IF NOT EXISTS runs (
                run_id TEXT PRIMARY KEY,
                task_id INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                status TEXT NOT NULL,
                start_time TEXT NOT NULL,
                end_time TEXT,
                command_id TEXT NOT NULL
            )
            """
        )
        await db.execute(
            """
            CREATE TABLE IF NOT EXISTS run_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                run_id TEXT NOT NULL,
                command_id TEXT NOT NULL,
                event_type TEXT NOT NULL,
                reason_code TEXT,
                payload_json TEXT,
                timestamp TEXT NOT NULL
            )
            """
        )
        await db.execute(
            """
            CREATE INDEX IF NOT EXISTS idx_run_events_run_id ON run_events(run_id)
            """
        )
        await db.execute(
            """
            CREATE INDEX IF NOT EXISTS idx_run_events_command_id ON run_events(command_id)
            """
        )
        await db.execute(
            """
            CREATE INDEX IF NOT EXISTS idx_runs_task_id ON runs(task_id)
            """
        )
        await db.execute(
            """
            CREATE TABLE IF NOT EXISTS sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                user_id INTEGER NOT NULL,
                task_id INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                start_time TEXT NOT NULL,
                end_time TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'scheduled',
                last_track TEXT,
                is_liked INTEGER DEFAULT 0,
                created_at TEXT NOT NULL
            )
            """
        )
        # Migration: add last_track and is_liked columns if table existed
        try:
            await db.execute("ALTER TABLE sessions ADD COLUMN last_track TEXT")
        except Exception:
            pass
        try:
            await db.execute("ALTER TABLE sessions ADD COLUMN is_liked INTEGER DEFAULT 0")
        except Exception:
            pass

        await db.execute(
            """
            CREATE INDEX IF NOT EXISTS idx_sessions_status ON sessions(status)
            """
        )
        await db.commit()


async def log_command(
    device_id: str,
    action: str,
    success: bool,
    output: str = "",
    error: str = "",
) -> None:
    timestamp = datetime.now(timezone.utc).isoformat()
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            await db.execute(
                """
                INSERT INTO command_log (device_id, action, success, output, error, timestamp)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                (device_id, action, int(success), output, error, timestamp),
            )
            await db.commit()
    except Exception:
        pass


async def log_command_event(
    command_id: str,
    event_type: str,
    reason_code: str | None = None,
    payload: dict | None = None,
) -> None:
    timestamp = datetime.now(timezone.utc).isoformat()
    payload_str = json.dumps(payload) if payload is not None else ""
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            await db.execute(
                """
                INSERT INTO command_events (command_id, event_type, reason_code, payload, timestamp)
                VALUES (?, ?, ?, ?, ?)
                """,
                (command_id, event_type, reason_code or "", payload_str, timestamp),
            )
            await db.commit()
    except Exception:
        pass


async def record_dispatch(
    command_id: str, command_type: str, device_id: str
) -> tuple[bool, dict | None]:
    """
    Returns (is_new, existing_row_dict_or_none).
    existing_row has keys: command_id, command_type, device_id, status, last_event, last_payload, timestamp
    """
    timestamp = datetime.now(timezone.utc).isoformat()
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            cur = await db.execute(
                "SELECT * FROM dispatched_commands WHERE command_id = ?",
                (command_id,),
            )
            row = await cur.fetchone()
            if row is not None:
                return False, dict(row)

            await db.execute(
                """
                INSERT INTO dispatched_commands
                (command_id, command_type, device_id, status, last_event, last_payload, timestamp)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    command_id,
                    command_type,
                    device_id,
                    "DISPATCHED",
                    "",
                    "",
                    timestamp,
                ),
            )
            await db.commit()
            return True, None
    except Exception:
        return True, None


async def update_dispatch_status(
    command_id: str,
    status: str,
    last_event: str,
    last_payload: dict | None = None,
) -> None:
    payload_str = json.dumps(last_payload) if last_payload is not None else ""
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            await db.execute(
                """
                UPDATE dispatched_commands
                SET status = ?, last_event = ?, last_payload = ?
                WHERE command_id = ?
                """,
                (status, last_event, payload_str, command_id),
            )
            await db.commit()
    except Exception:
        pass


async def fetch_command_events(command_id: str) -> list[dict]:
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            cur = await db.execute(
                """
                SELECT command_id, event_type, reason_code, payload, timestamp
                FROM command_events
                WHERE command_id = ?
                ORDER BY id ASC
                """,
                (command_id,),
            )
            rows = await cur.fetchall()
            return [dict(r) for r in rows]
    except Exception:
        return []


async def upsert_device_binding(
    apk_instance_id: str,
    android_id: str,
    last_device_id: str,
) -> None:
    if not apk_instance_id or not last_device_id:
        return
    timestamp = datetime.now(timezone.utc).isoformat()
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            await db.execute(
                """
                INSERT INTO device_bindings (apk_instance_id, android_id, last_device_id, label, last_seen)
                VALUES (?, ?, ?, NULL, ?)
                ON CONFLICT(apk_instance_id) DO UPDATE SET
                    android_id = excluded.android_id,
                    last_device_id = excluded.last_device_id,
                    last_seen = excluded.last_seen
                """,
                (apk_instance_id, android_id or "", last_device_id, timestamp),
            )
            await db.commit()
    except Exception:
        pass


async def fetch_binding_by_apk(apk_instance_id: str) -> dict | None:
    if not apk_instance_id:
        return None
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            cur = await db.execute(
                "SELECT apk_instance_id, android_id, last_device_id, label, last_seen "
                "FROM device_bindings WHERE apk_instance_id = ?",
                (apk_instance_id,),
            )
            row = await cur.fetchone()
            return dict(row) if row else None
    except Exception:
        return None


async def list_device_bindings() -> list[dict]:
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            cur = await db.execute(
                "SELECT apk_instance_id, android_id, last_device_id, label, last_seen "
                "FROM device_bindings ORDER BY last_seen DESC"
            )
            rows = await cur.fetchall()
            return [dict(r) for r in rows]
    except Exception:
        return []


async def set_device_label(apk_instance_id: str, label: str) -> bool:
    if not apk_instance_id:
        return False
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            cur = await db.execute(
                "UPDATE device_bindings SET label = ? WHERE apk_instance_id = ?",
                (label, apk_instance_id),
            )
            await db.commit()
            return cur.rowcount > 0
    except Exception:
        return False


# --- Users ---


async def get_user_by_username(username: str) -> dict | None:
    u = (username or "").strip().lower()
    if not u:
        return None
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            cur = await db.execute(
                "SELECT id, username, password_hash, created_at FROM users WHERE username = ?",
                (u,),
            )
            row = await cur.fetchone()
            return dict(row) if row else None
    except Exception:
        return None


async def get_user_by_id(user_id: int) -> dict | None:
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            cur = await db.execute(
                "SELECT id, username, password_hash, created_at FROM users WHERE id = ?",
                (user_id,),
            )
            row = await cur.fetchone()
            return dict(row) if row else None
    except Exception:
        return None


async def create_user(username: str, password_hash: str) -> dict:
    timestamp = datetime.now(timezone.utc).isoformat()
    u = (username or "").strip().lower()
    async with aiosqlite.connect(DATABASE_URL) as db:
        db.row_factory = aiosqlite.Row
        cur = await db.execute(
            """
            INSERT INTO users (username, password_hash, created_at)
            VALUES (?, ?, ?)
            """,
            (u, password_hash, timestamp),
        )
        await db.commit()
        uid = cur.lastrowid
        cur2 = await db.execute(
            "SELECT id, username, password_hash, created_at FROM users WHERE id = ?",
            (uid,),
        )
        row = await cur2.fetchone()
        return dict(row) if row else {"id": uid, "username": u, "password_hash": password_hash, "created_at": timestamp}


# --- Devices (DB registry) ---


async def upsert_device_row(
    device_id: str,
    *,
    label: str | None = None,
    status: str,
    capabilities: list | None = None,
    last_seen: str | None = None,
    app_version: str | None = None,
) -> None:
    if not device_id:
        return
    ts = last_seen or datetime.now(timezone.utc).isoformat()
    cap_json = json.dumps(capabilities or [])
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            await db.execute(
                """
                INSERT INTO devices (device_id, label, status, capabilities_json, last_seen, app_version)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(device_id) DO UPDATE SET
                    label = COALESCE(excluded.label, devices.label),
                    status = excluded.status,
                    capabilities_json = excluded.capabilities_json,
                    last_seen = excluded.last_seen,
                    app_version = COALESCE(NULLIF(excluded.app_version, ''), devices.app_version)
                """,
                (device_id, label, status, cap_json, ts, app_version or ""),
            )
            await db.commit()
    except Exception:
        pass


async def set_device_status_db(device_id: str, status: str) -> None:
    if not device_id:
        return
    ts = datetime.now(timezone.utc).isoformat()
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            await db.execute(
                """
                INSERT INTO devices (device_id, label, status, capabilities_json, last_seen, app_version)
                VALUES (?, NULL, ?, '[]', ?, NULL)
                ON CONFLICT(device_id) DO UPDATE SET
                    status = excluded.status,
                    last_seen = excluded.last_seen
                """,
                (device_id, status, ts),
            )
            await db.commit()
    except Exception:
        pass


async def list_devices_db() -> list[dict]:
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            cur = await db.execute(
                "SELECT device_id, label, status, capabilities_json, last_seen, app_version FROM devices ORDER BY last_seen DESC"
            )
            rows = await cur.fetchall()
            return [dict(r) for r in rows]
    except Exception:
        return []


async def get_device_db(device_id: str) -> dict | None:
    if not device_id:
        return None
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            cur = await db.execute(
                "SELECT device_id, label, status, capabilities_json, last_seen, app_version FROM devices WHERE device_id = ?",
                (device_id,),
            )
            row = await cur.fetchone()
            return dict(row) if row else None
    except Exception:
        return None


# --- Tasks ---


def _task_row_to_api(row: Any) -> dict:
    d = dict(row)
    params_raw = d.get("action_params_json") or "{}"
    try:
        d["action_params"] = json.loads(params_raw) if params_raw else {}
    except json.JSONDecodeError:
        d["action_params"] = {}
    d["task_name"] = d.pop("name", "")
    d.pop("action_params_json", None)
    return d


async def create_task(
    name: str,
    action_type: str,
    search_query: str,
    action_params: dict,
) -> dict:
    now = datetime.now(timezone.utc).isoformat()
    params_json = json.dumps(action_params or {})
    async with aiosqlite.connect(DATABASE_URL) as db:
        db.row_factory = aiosqlite.Row
        cur = await db.execute(
            """
            INSERT INTO tasks (name, action_type, search_query, action_params_json, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """,
            (name, action_type, search_query or "", params_json, now, now),
        )
        await db.commit()
        tid = cur.lastrowid
        cur2 = await db.execute("SELECT * FROM tasks WHERE id = ?", (tid,))
        row = await cur2.fetchone()
        return _task_row_to_api(row) if row else {}


async def update_task(
    task_id: int,
    *,
    name: str | None = None,
    action_type: str | None = None,
    search_query: str | None = None,
    action_params: dict | None = None,
) -> dict | None:
    row = await get_task(task_id)
    if row is None:
        return None
    now = datetime.now(timezone.utc).isoformat()
    new_name = name if name is not None else row["task_name"]
    new_action = action_type if action_type is not None else row["action_type"]
    new_sq = search_query if search_query is not None else row["search_query"]
    new_params = action_params if action_params is not None else row["action_params"]
    params_json = json.dumps(new_params or {})
    async with aiosqlite.connect(DATABASE_URL) as db:
        db.row_factory = aiosqlite.Row
        await db.execute(
            """
            UPDATE tasks SET name = ?, action_type = ?, search_query = ?, action_params_json = ?, updated_at = ?
            WHERE id = ?
            """,
            (new_name, new_action, new_sq, params_json, now, task_id),
        )
        await db.commit()
        cur2 = await db.execute("SELECT * FROM tasks WHERE id = ?", (task_id,))
        r = await cur2.fetchone()
        return _task_row_to_api(r) if r else None


async def delete_task(task_id: int) -> bool:
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            cur = await db.execute("DELETE FROM tasks WHERE id = ?", (task_id,))
            await db.commit()
            return cur.rowcount > 0
    except Exception:
        return False


async def list_tasks() -> list[dict]:
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            cur = await db.execute(
                "SELECT * FROM tasks WHERE executed_at IS NULL ORDER BY id DESC"
            )
            rows = await cur.fetchall()
            return [_task_row_to_api(r) for r in rows]
    except Exception:
        return []


async def get_task(task_id: int) -> dict | None:
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            cur = await db.execute("SELECT * FROM tasks WHERE id = ?", (task_id,))
            row = await cur.fetchone()
            return _task_row_to_api(row) if row else None
    except Exception:
        return None


async def mark_task_executed(task_id: int) -> None:
    now = datetime.now(timezone.utc).isoformat()
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            await db.execute(
                """
                UPDATE tasks
                SET executed_at = COALESCE(executed_at, ?), updated_at = ?
                WHERE id = ?
                """,
                (now, now, task_id),
            )
            await db.commit()
    except Exception:
        pass


# --- Runs ---


async def create_run(
    run_id: str,
    task_id: int,
    device_id: str,
    command_id: str,
    status: str = "dispatched",
) -> dict:
    start = datetime.now(timezone.utc).isoformat()
    async with aiosqlite.connect(DATABASE_URL) as db:
        db.row_factory = aiosqlite.Row
        await db.execute(
            """
            INSERT INTO runs (run_id, task_id, device_id, status, start_time, end_time, command_id)
            VALUES (?, ?, ?, ?, ?, NULL, ?)
            """,
            (run_id, task_id, device_id, status, start, command_id),
        )
        await db.commit()
        cur2 = await db.execute("SELECT * FROM runs WHERE run_id = ?", (run_id,))
        row = await cur2.fetchone()
        return dict(row) if row else {}


async def update_run_status(
    run_id: str,
    status: str,
    end_time: str | None = None,
) -> None:
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            if end_time:
                await db.execute(
                    "UPDATE runs SET status = ?, end_time = ? WHERE run_id = ?",
                    (status, end_time, run_id),
                )
            else:
                await db.execute(
                    "UPDATE runs SET status = ? WHERE run_id = ?",
                    (status, run_id),
                )
            await db.commit()
    except Exception:
        pass


async def list_runs(
    *,
    task_id: int | None = None,
    device_id: str | None = None,
    limit: int = 100,
) -> list[dict]:
    limit = max(1, min(limit, 500))
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            clauses: list[str] = []
            params: list[Any] = []
            if task_id is not None:
                clauses.append("task_id = ?")
                params.append(task_id)
            if device_id:
                clauses.append("device_id = ?")
                params.append(device_id)
            where = (" WHERE " + " AND ".join(clauses)) if clauses else ""
            sql = f"SELECT * FROM runs{where} ORDER BY start_time DESC LIMIT ?"
            params.append(limit)
            cur = await db.execute(sql, tuple(params))
            rows = await cur.fetchall()
            return [dict(r) for r in rows]
    except Exception:
        return []


async def get_run(run_id: str) -> dict | None:
    if not run_id:
        return None
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            cur = await db.execute("SELECT * FROM runs WHERE run_id = ?", (run_id,))
            row = await cur.fetchone()
            return dict(row) if row else None
    except Exception:
        return None


async def get_run_by_command_id(command_id: str) -> dict | None:
    if not command_id:
        return None
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            cur = await db.execute(
                "SELECT * FROM runs WHERE command_id = ? ORDER BY start_time DESC LIMIT 1",
                (command_id,),
            )
            row = await cur.fetchone()
            return dict(row) if row else None
    except Exception:
        return None


# --- Run events ---


async def add_run_event(
    run_id: str,
    command_id: str,
    event_type: str,
    reason_code: str | None = None,
    payload: dict | None = None,
) -> None:
    ts = datetime.now(timezone.utc).isoformat()
    payload_str = json.dumps(payload) if payload is not None else ""
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            await db.execute(
                """
                INSERT INTO run_events (run_id, command_id, event_type, reason_code, payload_json, timestamp)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                (run_id, command_id, event_type, reason_code or "", payload_str, ts),
            )
            await db.commit()
    except Exception:
        pass


async def list_run_events(run_id: str) -> list[dict]:
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            cur = await db.execute(
                """
                SELECT id, run_id, command_id, event_type, reason_code, payload_json, timestamp
                FROM run_events WHERE run_id = ? ORDER BY id ASC
                """,
                (run_id,),
            )
            rows = await cur.fetchall()
            out: list[dict] = []
            for r in rows:
                d = dict(r)
                raw = d.pop("payload_json", "") or ""
                try:
                    d["payload"] = json.loads(raw) if raw else None
                except json.JSONDecodeError:
                    d["payload"] = {"raw": raw}
                out.append(d)
            return out
    except Exception:
        return []
async def create_session(
    user_id: int,
    task_id: int,
    device_id: str,
    start_time: str,
    end_time: str,
) -> dict:
    now = datetime.now(timezone.utc).isoformat()
    async with aiosqlite.connect(DATABASE_URL) as db:
        db.row_factory = aiosqlite.Row
        cur = await db.execute(
            """
            INSERT INTO sessions (user_id, task_id, device_id, start_time, end_time, status, created_at)
            VALUES (?, ?, ?, ?, ?, 'scheduled', ?)
            """,
            (user_id, task_id, device_id, start_time, end_time, now),
        )
        await db.commit()
        sid = cur.lastrowid
        cur2 = await db.execute("SELECT * FROM sessions WHERE id = ?", (sid,))
        row = await cur2.fetchone()
        return dict(row) if row else {}


async def update_session_status(session_id: int, status: str) -> None:
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            await db.execute(
                "UPDATE sessions SET status = ? WHERE id = ?",
                (status, session_id),
            )
            await db.commit()
    except Exception:
        pass


async def update_session_track(device_id: str, track_name: str, is_liked: bool) -> None:
    """Updates the last_track for the currently running session on this device."""
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            # We target the most recently started 'running' session for this device
            await db.execute(
                """
                UPDATE sessions 
                SET last_track = ?, is_liked = ? 
                WHERE device_id = ? AND status = 'running'
                """,
                (track_name, 1 if is_liked else 0, device_id),
            )
            await db.commit()
    except Exception as e:
        print(f"Failed to update session track: {e}")


async def list_sessions(user_id: int | None = None, status: str | None = None) -> list[dict]:
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            db.row_factory = aiosqlite.Row
            query = "SELECT * FROM sessions WHERE 1=1"
            params = []
            if user_id:
                query += " AND user_id = ?"
                params.append(user_id)
            if status:
                query += " AND status = ?"
                params.append(status)
            query += " ORDER BY start_time ASC"
            
            cur = await db.execute(query, tuple(params))
            rows = await cur.fetchall()
            return [dict(r) for r in rows]
    except Exception:
        return []


async def delete_session(session_id: int) -> bool:
    try:
        async with aiosqlite.connect(DATABASE_URL) as db:
            cur = await db.execute("DELETE FROM sessions WHERE id = ?", (session_id,))
            await db.commit()
            return cur.rowcount > 0
    except Exception:
        return False
