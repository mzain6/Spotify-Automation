import asyncio
import ipaddress
import json
import os
import sys
import uuid
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from typing import Literal

from fastapi import Depends, FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel

from adb_bridge import list_device_ids, list_devices, relaunch_bot_app, run_adb_command
from auth import (
    client_ip,
    create_access_token,
    get_current_user,
    get_user_from_ws_token,
    hash_password,
    registration_rate_limiter,
    verify_password,
)
from database import (
    add_run_event,
    create_run,
    create_task,
    create_user,
    delete_task,
    fetch_binding_by_apk,
    fetch_command_events,
    get_run,
    get_run_by_command_id,
    get_task,
    get_user_by_username,
    init_db,
    list_device_bindings,
    list_devices_db,
    list_run_events,
    list_runs,
    list_tasks,
    mark_task_executed,
    log_command_event,
    record_dispatch,
    set_device_label,
    set_device_status_db,
    update_dispatch_status,
    update_run_status,
    update_task,
    upsert_device_binding,
    upsert_device_row,
    create_session,
    update_session_status,
    update_session_track,
    list_sessions,
    delete_session,
)
from dispatcher import (
    cancel_command_wait,
    enqueue_device_job,
    register_command_wait,
    signal_command_done,
)
from schemas import (
    DeviceOut,
    LoginRequest,
    LoginResponse,
    RegisterRequest,
    RegisterResponse,
    RunEventOut,
    RunOut,
    SendCommandRequest,
    SendCommandResponse,
    TaskCreate,
    TaskOut,
    TaskUpdate,
    UserOut,
    SessionCreate,
    SessionOut,
)

if sys.platform == "win32":
    asyncio.set_event_loop_policy(asyncio.WindowsProactorEventLoopPolicy())

connected_apks: dict[str, WebSocket] = {}
frontend_clients: set[WebSocket] = set()
apk_instance_to_device: dict[str, str] = {}
device_to_apk_instance: dict[str, str] = {}
websocket_bindings: dict[WebSocket, tuple[str, str]] = {}
# Last known human-readable labels remembered from ADB-visible snapshots.
_last_known_device_labels: dict[str, str] = {}
_last_known_apk_labels: dict[str, str] = {}

# command_id -> run_id for persisting run_events from device WebSocket
_command_run_index: dict[str, str] = {}
_command_seen_failure: set[str] = set()

_registry_broadcast_task: asyncio.Task | None = None
_adb_watcher_task: asyncio.Task | None = None
_session_monitor_task: asyncio.Task | None = None


def _adb_autolaunch_enabled() -> bool:
    """Force-stop + relaunch APK on new ADB device. Off by default (prevents reconnect storms)."""
    v = os.getenv("ADB_AUTOLAUNCH", "0").strip().lower()
    return v in ("1", "true", "yes", "on")
# Last built registry for fast /ws/frontend accept (avoids blocking on list_devices during storms)
_latest_registry_snapshot: list[dict] = []


def _command_ttl_ms() -> int:
    return int(os.getenv("COMMAND_TTL_MS_DEFAULT", "180000"))


def _action_type_to_command_type(action_type: str) -> str:
    mapping = {
        "spotify_like": "LIKE_CURRENT_SONG",
        "like_current_song": "LIKE_CURRENT_SONG",
        "create_playlist": "CREATE_PLAYLIST",
        "add_playlist_to_library": "ADD_PLAYLIST_TO_LIBRARY"
    }
    at = (action_type or "").strip()
    if at in mapping:
        return mapping[at]
    return at if at else "LIKE_CURRENT_SONG"


def _get_refined_command_type(task: dict) -> str:
    """Translates generic action types into specific bot commands based on search_type."""
    action_type = task.get("action_type", "")
    command_type = _action_type_to_command_type(action_type)
    
    if action_type == "SEARCH_AND_PLAY":
        params = task.get("action_params") or {}
        search_type = params.get("search_type")
        if search_type == "PLAYLIST":
            return "PLAY_PLAYLIST"
        elif search_type == "ALBUM":
            return "PLAY_ALBUM"
        elif search_type == "ARTIST":
            return "PLAY_ARTIST"
    
    return command_type


async def broadcast_frontends(message: dict) -> None:
    text = json.dumps(message)
    dead: list[WebSocket] = []
    for ws in list(frontend_clients):
        try:
            await ws.send_text(text)
        except Exception:
            dead.append(ws)
    for ws in dead:
        frontend_clients.discard(ws)


async def schedule_registry_broadcast() -> None:
    """Debounce DEVICE_REGISTRY fan-out (~500 ms)."""
    global _registry_broadcast_task

    async def _debounced() -> None:
        global _latest_registry_snapshot
        try:
            await asyncio.sleep(0.5)
            _latest_registry_snapshot = await build_device_registry()
            await broadcast_frontends(
                {"type": "DEVICE_REGISTRY", "devices": list(_latest_registry_snapshot)}
            )
        except asyncio.CancelledError:
            raise

    if _registry_broadcast_task and not _registry_broadcast_task.done():
        _registry_broadcast_task.cancel()
    _registry_broadcast_task = asyncio.create_task(_debounced())


async def _label_for_apk_instance(apk_instance_id: str, fallback_device_id: str) -> str:
    """Best-effort label for WS-only registry rows (ADB list empty for this transport)."""
    if apk_instance_id:
        cached_apk = _normalize_field(_last_known_apk_labels.get(apk_instance_id, ""))
        if cached_apk:
            return cached_apk

        row = await fetch_binding_by_apk(apk_instance_id)
        if row:
            db_label = _normalize_field(row.get("label"))
            if db_label:
                return db_label
            last = _normalize_field(row.get("last_device_id"))
            if last:
                cached_last = _normalize_field(_last_known_device_labels.get(last, ""))
                if cached_last:
                    return cached_last
                return last
    cached_device = _normalize_field(_last_known_device_labels.get(fallback_device_id, ""))
    if cached_device:
        return cached_device
    return fallback_device_id


async def build_device_registry() -> list[dict]:
    devices = await list_devices()
    _, online_serials = _serial_maps_from_device_list(devices)
    id_to_serial = {d["id"]: _normalize_field(d.get("hardware_serial")) for d in devices}
    registry: list[dict] = []
    seen_ids: set[str] = set()
    for device in devices:
        device_id = device["id"]
        # Hide legacy mDNS/tls alias entries from UI registry; they are often stale
        # and can appear as confusing duplicates of the same physical phone.
        if _is_mdns_tls_alias(device_id):
            # We used to skip these to avoid duplicates, but if it's the only way 
            # to reach the device, we must show it. The UI can handle duplicates better than being invisible.
            pass
        serial = id_to_serial.get(device_id, "")
        status = (
            "online"
            if device_id in connected_apks or (serial and serial in online_serials)
            else "offline"
        )
        label = device.get("label") or device_id
        _last_known_device_labels[device_id] = label
        apk_instance_id = device_to_apk_instance.get(device_id, "")
        if apk_instance_id:
            _last_known_apk_labels[apk_instance_id] = label
        registry.append({"device_id": device_id, "label": label, "status": status})
        seen_ids.add(device_id)

    # WS-only: APK socket still alive but device no longer in adb devices (e.g. USB unplug).
    for ws_device_id in list(connected_apks.keys()):
        if ws_device_id in seen_ids:
            continue
        if _is_mdns_tls_alias(ws_device_id):
            pass
        apk_instance_id = device_to_apk_instance.get(ws_device_id, "")
        label = await _label_for_apk_instance(apk_instance_id, ws_device_id)
        registry.append({"device_id": ws_device_id, "label": label, "status": "online"})

    print(f"[DEBUG] Building registry. connected_apks keys: {list(connected_apks.keys())}")
    return registry


def _normalize_field(value: object) -> str:
    if isinstance(value, str):
        return value.strip()
    return ""


def _compose_phone_label(manufacturer: str, model: str) -> str:
    mfg = _normalize_field(manufacturer)
    mdl = _normalize_field(model)
    if mfg and mdl:
        if mdl.lower().startswith(mfg.lower()):
            return mdl
        return f"{mfg} {mdl}"
    return mdl or mfg


def _extract_host(device_id: str) -> str:
    value = _normalize_field(device_id)
    if ":" not in value:
        return ""
    host, _sep, _port = value.rpartition(":")
    return host


def normalize_host(value: object) -> str:
    """Strip ports; unwrap IPv6-mapped IPv4 (::ffff:x.x.x.x); lowercase non-IP hosts."""
    s = _normalize_field(value)
    if not s:
        return ""
    host = s
    if s.startswith("[") and "]" in s:
        end = s.index("]")
        inner = s[1:end]
        rest = s[end + 1 :]
        if rest.startswith(":") and rest[1:].isdigit():
            host = inner
        else:
            host = inner
    else:
        if ":" in s:
            before, _sep, tail = s.rpartition(":")
            if tail.isdigit() and before.count(":") <= 1:
                host = before
    host = host.strip()
    try:
        ip = ipaddress.ip_address(host)
        if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
            return str(ip.ipv4_mapped)
        return str(ip)
    except ValueError:
        return host.lower()


def _is_mdns_tls_alias(device_id: str) -> bool:
    return device_id.startswith("adb-") and "._adb-tls-connect._tcp" in device_id


def _is_usb_style_transport(device_id: str) -> bool:
    """Wired USB serial (not TCP ip:port, not wireless TLS discovery alias)."""
    return ":" not in device_id and not _is_mdns_tls_alias(device_id)


def _serial_maps_from_device_list(devices: list[dict]) -> tuple[dict[str, str], set[str]]:
    id_to_serial = {d["id"]: _normalize_field(d.get("hardware_serial")) for d in devices}
    online_serials: set[str] = set()
    for did in connected_apks:
        s = id_to_serial.get(did, "")
        # Some live APK bindings may use a stable hardware-serial key (for example after
        # transport changes USB <-> tcp). Treat that key itself as the serial so registry
        # status still marks sibling transports online.
        if not s and _is_usb_style_transport(did):
            s = did
        if s:
            online_serials.add(s)
    return id_to_serial, online_serials


def _prefer_usb_sibling(
    candidate: str, ids_list: list[str], id_to_serial: dict[str, str]
) -> str:
    ids_set = set(ids_list)
    if candidate not in ids_set:
        return candidate
    serial = id_to_serial.get(candidate, "")
    if not serial:
        return candidate
    siblings = [d for d in ids_list if id_to_serial.get(d, "") == serial]
    for transport_id in siblings:
        if _is_usb_style_transport(transport_id):
            return transport_id
    return candidate


async def _pick_active_transport(requested_id: str) -> str:
    """Prefer USB ADB id for the same phone (same ro.serialno) when dispatching ADB commands."""
    devices = await list_devices()
    id_to_serial, _ = _serial_maps_from_device_list(devices)
    serial = id_to_serial.get(requested_id, "")
    if not serial:
        return requested_id
    siblings = [d for d in id_to_serial if id_to_serial[d] == serial]
    usb = [d for d in siblings if _is_usb_style_transport(d)]
    if usb:
        return usb[0]
    if requested_id in siblings:
        return requested_id
    return siblings[0] if siblings else requested_id


async def _apk_ws_for_dispatch(target_device: str) -> tuple[WebSocket | None, str]:
    """Resolve WebSocket for APK: direct id, or any sibling transport with same hardware serial."""
    devices = await list_devices()
    id_to_serial, _ = _serial_maps_from_device_list(devices)
    if target_device in connected_apks:
        return connected_apks[target_device], target_device
    serial = id_to_serial.get(target_device, "")
    if not serial:
        return None, target_device
    for bound_id, ws in connected_apks.items():
        if id_to_serial.get(bound_id, "") == serial:
            return ws, bound_id
    return None, target_device


async def _device_has_connected_apk(device_id: str) -> bool:
    devices = await list_devices()
    _, online_serials = _serial_maps_from_device_list(devices)
    id_to_serial = {d["id"]: _normalize_field(d.get("hardware_serial")) for d in devices}
    if device_id in connected_apks:
        return True
    s = id_to_serial.get(device_id, "")
    if not s and _is_usb_style_transport(device_id):
        s = device_id
    return bool(s and s in online_serials)


def _unbind_device(device_id: str) -> None:
    connected_apks.pop(device_id, None)
    apk_instance = device_to_apk_instance.pop(device_id, None)
    if apk_instance and apk_instance_to_device.get(apk_instance) == device_id:
        apk_instance_to_device.pop(apk_instance, None)


async def resolve_adb_device_id(
    path_device_id: str,
    hello_device_id: str,
    hello_adb_device_id: str,
    hello_android_id: str,
    apk_instance_id: str,
    source_host: str = "",
) -> str:
    devices = await list_devices()
    ids_list = [d["id"] for d in devices]
    if not ids_list:
        print("[ADB_LIST] empty=true")
        return ""

    ids = set(ids_list)
    id_to_serial = {d["id"]: _normalize_field(d.get("hardware_serial")) for d in devices}
    by_host: dict[str, list[str]] = {}
    for device_id in ids_list:
        raw_host = _extract_host(device_id)
        if raw_host:
            nh = normalize_host(raw_host)
            if nh:
                by_host.setdefault(nh, []).append(device_id)

    normalized_source = normalize_host(source_host)

    # Plan order:
    # (1) unique android_id from HELLO (strongest physical-device identity)
    # (2) source_host unique
    # (3) DB binding
    # (4) single USB
    # (5) single device
    candidate = ""
    hello_android = _normalize_field(hello_android_id)

    if hello_android:
        android_matches = [
            d["id"] for d in devices if _normalize_field(d.get("android_id")) == hello_android
        ]
        if len(android_matches) == 1:
            candidate = android_matches[0]
            print("[DEVICE_BIND] resolved_by=hello_android_id")
        elif len(android_matches) > 1:
            # Same phone may expose multiple transports; prefer wired sibling.
            chosen = _prefer_usb_sibling(android_matches[0], ids_list, id_to_serial)
            candidate = chosen
            print("[DEVICE_BIND] resolved_by=hello_android_id_multi_transport")

    if not candidate and normalized_source:
        source_matches = by_host.get(normalized_source, [])
        if len(source_matches) == 1:
            candidate = source_matches[0]
            print(f"[DEVICE_BIND] resolved_by=source_host host={normalized_source}")

    binding = await fetch_binding_by_apk(apk_instance_id)
    if not candidate and binding:
        last = _normalize_field(binding.get("last_device_id"))
        if last and last in ids:
            candidate = last
            print("[DEVICE_BIND] resolved_by=db_binding")

    if not candidate:
        # USB/wired ADB serials have no host/IP part; if there is exactly one wired
        # candidate connected, bind to it when host-based matching is impossible.
        usb_candidates = [device_id for device_id in ids_list if ":" not in device_id]
        if len(usb_candidates) == 1:
            candidate = usb_candidates[0]
            print("[DEVICE_BIND] resolved_by=single_usb_fallback")

    if not candidate and len(ids_list) == 1:
        candidate = ids_list[0]
        print("[DEVICE_BIND] resolved_by=single_device_fallback")

    if not candidate:
        print(
            "[DEVICE_BIND] resolved_by=none "
            f"source_host={source_host!r} normalized_host={normalized_source!r} "
            f"path_device_id={path_device_id!r} hello_device_id={hello_device_id!r} "
            f"hello_adb_device_id={hello_adb_device_id!r} hello_android_id={hello_android_id!r} "
            f"apk_instance_id={apk_instance_id!r} known_adb_devices={sorted(ids)}"
        )
        return ""

    preferred = _prefer_usb_sibling(candidate, ids_list, id_to_serial)
    if preferred != candidate:
        print(f"[DEVICE_BIND] resolved_by=prefer_usb_transport {candidate!r} -> {preferred!r}")
    return preferred


async def replay_command_events(frontend_ws: WebSocket, command_id: str) -> None:
    events = await fetch_command_events(command_id)
    for event in events:
        msg: dict = {
            "type": event["event_type"],
            "command_id": event["command_id"],
        }
        if event.get("reason_code"):
            msg["reason_code"] = event["reason_code"]
        if event.get("payload"):
            try:
                payload = json.loads(event["payload"])
                if isinstance(payload, dict):
                    for key, value in payload.items():
                        if key not in msg:
                            msg[key] = value
            except json.JSONDecodeError:
                msg["payload"] = event["payload"]
        await frontend_ws.send_text(json.dumps(msg))


async def print_structured_log(message: dict) -> None:
    """Print a clean, formatted log line to the server terminal."""
    event_type = message.get("type", "LOG")
    cmd_id = message.get("command_id", "GLOBAL")
    dev_id = message.get("device_id", "UNKNOWN")
    step = message.get("step_name", "")
    msg = message.get("message", "")
    outcome = message.get("outcome", "")
    reason = message.get("reason_code", "")

    # Resolve friendly label
    label = _last_known_apk_labels.get(dev_id) or _last_known_device_labels.get(dev_id) or dev_id
    if len(label) > 15:
        label = label[:12] + "..."

    timestamp = datetime.now().strftime("%H:%M:%S")
    
    if event_type == "STEP_LOG":
        print(f"[{timestamp}] [STEP] Dev: {label} | Cmd: {cmd_id[:8]} | {step}: {msg}")
    elif event_type == "COMMAND_DONE":
        status_tag = f"[{outcome}]" if outcome else "[DONE]"
        reason_tag = f" (Reason: {reason})" if reason else ""
        print(f"[{timestamp}] {status_tag} Dev: {label} | Cmd: {cmd_id[:8]}{reason_tag}")
    elif event_type == "STEP_FAILED":
        print(f"[{timestamp}] [FAIL] Dev: {label} | Cmd: {cmd_id[:8]} | Reason: {reason}")


async def persist_and_broadcast_apk_event(message: dict) -> None:
    command_id = message.get("command_id")
    event_type = message.get("type")
    if not command_id or not event_type:
        return
    reason_code = message.get("reason_code")
    payload = {k: v for k, v in message.items() if k not in ("type", "command_id", "reason_code")}
    await log_command_event(command_id, event_type, reason_code, payload or None)
    await update_dispatch_status(
        command_id,
        status=event_type,
        last_event=event_type,
        last_payload=message,
    )

    run_id = _command_run_index.get(command_id)
    if run_id:
        await add_run_event(
            run_id,
            command_id,
            event_type,
            reason_code=str(reason_code) if reason_code else None,
            payload=payload or None,
        )
        if event_type == "STEP_FAILED":
            _command_seen_failure.add(command_id)
        if event_type == "STEP_OK":
            run_row = await get_run_by_command_id(command_id)
            if run_row and run_row.get("task_id") is not None:
                await mark_task_executed(int(run_row["task_id"]))
        if event_type == "COMMAND_DONE":
            end = datetime.now(timezone.utc).isoformat()
            final_status = "failed" if command_id in _command_seen_failure else "succeeded"
            _command_seen_failure.discard(command_id)
            _command_run_index.pop(command_id, None)
            await update_run_status(run_id, final_status, end_time=end)
            if final_status == "succeeded":
                run_row = await get_run(run_id)
                if run_row and run_row.get("task_id") is not None:
                    await mark_task_executed(int(run_row["task_id"]))

    if event_type == "COMMAND_DONE":
        signal_command_done(command_id)

    # Print structured logs to terminal
    await print_structured_log(message)

    # Do NOT broadcast technical STEP_LOGs to frontends unless they contain track/like info
    if event_type == "STEP_LOG":
        step_name = message.get("step_name", "")
        # Save track updates to session for persistence on reload
        if "TRACK_UPDATE" in step_name:
            payload_str = message.get("message", "")
            if "|" in payload_str:
                parts = payload_str.split("|")
                track_name = parts[0]
                is_liked = "isliked=true" in payload_str.lower()
                dev_id = message.get("device_id")
                if dev_id:
                    await update_session_track(dev_id, track_name, is_liked)

        if "TRACK_UPDATE" not in step_name and "LIKE_UPDATE" not in step_name and not message.get("track_name"):
            return

    await broadcast_frontends(message)


def _any_apk_connected_for_serial(serial: str, id_to_serial: dict[str, str]) -> bool:
    if not serial:
        return False
    for bound_id in connected_apks:
        if id_to_serial.get(bound_id, "") == serial:
            return True
    return False


async def adb_autolaunch_watcher() -> None:
    """Auto relaunch APK when a new physical device appears (not per TLS alias / transport flap)."""
    known_ids: set[str] = set()
    launched_serials: set[str] = set()
    while True:
        try:
            ids = set(await list_device_ids())
            new_ids = ids - known_ids
            if new_ids:
                devices = await list_devices()
                id_to_serial = {
                    d["id"]: _normalize_field(d.get("hardware_serial")) for d in devices
                }
                for device_id in sorted(new_ids):
                    if _is_mdns_tls_alias(device_id):
                        print(f"[ADB_AUTOLAUNCH] skip_tls_alias device_id={device_id}")
                        continue
                    serial = id_to_serial.get(device_id, "")
                    serial_key = serial or f"id:{device_id}"
                    if serial and _any_apk_connected_for_serial(serial, id_to_serial):
                        print(
                            f"[ADB_AUTOLAUNCH] skip_already_connected serial={serial} "
                            f"device_id={device_id}"
                        )
                        launched_serials.add(serial)
                        continue
                    if serial_key in launched_serials:
                        print(
                            f"[ADB_AUTOLAUNCH] skip_already_launched serial_key={serial_key} "
                            f"device_id={device_id}"
                        )
                        continue
                    result = await relaunch_bot_app(device_id)
                    if result.get("success"):
                        print(f"[ADB_AUTOLAUNCH] launched device_id={device_id}")
                    else:
                        print(
                            f"[ADB_AUTOLAUNCH] failed device_id={device_id} "
                            f"error={result.get('error', '')}"
                        )
                    launched_serials.add(serial_key)
            known_ids = ids
        except Exception as error:
            print(f"[ADB_AUTOLAUNCH] watcher_error={error}")
        await asyncio.sleep(3.0)


async def session_monitor_task() -> None:
    """Background loop to start/stop scheduled sessions."""
    while True:
        try:
            now = datetime.now(timezone.utc)
            # 1. Check for sessions that need to start
            scheduled = await list_sessions(status="scheduled")
            for sess in scheduled:
                try:
                    start_dt = datetime.fromisoformat(sess["start_time"])
                    if start_dt <= now:
                        # Start it!
                        await update_session_status(sess["id"], "running")
                        task = await get_task(sess["task_id"])
                        if task:
                            payload = {
                                "type": "DISPATCH_COMMAND",
                                "is_session": True,
                                "device_id": sess["device_id"],
                                "session_id": sess["id"],
                                "command_id": f"SESS_{sess['id']}_{int(now.timestamp())}",
                                "end_time_ms": int(datetime.fromisoformat(sess["end_time"]).timestamp() * 1000),
                                "command_type": _get_refined_command_type(task),
                                "search_query": task["search_query"],
                                "action_params": task["action_params"]
                            }
                            # Find active WebSocket
                            ws, _ = await _apk_ws_for_dispatch(sess["device_id"])
                            if ws:
                                await ws.send_text(json.dumps(payload))
                                print(f"[SESSION] Started session {sess['id']} on {sess['device_id']}")
                            else:
                                print(f"[SESSION] Failed to start {sess['id']}: Device offline")
                                await update_session_status(sess["id"], "failed")
                except Exception as e:
                    print(f"[SESSION] Error starting {sess['id']}: {e}")

            # 2. Check for sessions that need to stop (safety cleanup)
            running = await list_sessions(status="running")
            for sess in running:
                try:
                    end_dt = datetime.fromisoformat(sess["end_time"])
                    if end_dt <= now:
                        await update_session_status(sess["id"], "completed")
                        ws, _ = await _apk_ws_for_dispatch(sess["device_id"])
                        if ws:
                            await ws.send_text(json.dumps({"type": "STOP_SESSION"}))
                        print(f"[SESSION] Finished session {sess['id']} (Time limit reached)")
                except Exception as e:
                    print(f"[SESSION] Error stopping {sess['id']}: {e}")

        except Exception as e:
            print(f"[SESSION_MONITOR] Error: {e}")
        
        await asyncio.sleep(2)


async def _prime_registry_snapshot() -> None:
    """Warm registry cache so /ws/frontend accept does not block on cold list_devices."""
    global _latest_registry_snapshot
    try:
        _latest_registry_snapshot = await build_device_registry()
    except Exception as error:
        print(f"[REGISTRY_PRIME] error={error}")


@asynccontextmanager
async def lifespan(_: FastAPI):
    global _adb_watcher_task
    await init_db()
    asyncio.create_task(_prime_registry_snapshot())
    if _adb_autolaunch_enabled():
        print("[ADB_AUTOLAUNCH] watcher enabled (ADB_AUTOLAUNCH=1)")
        _adb_watcher_task = asyncio.create_task(adb_autolaunch_watcher())
    else:
        print("[ADB_AUTOLAUNCH] watcher disabled; set ADB_AUTOLAUNCH=1 to enable auto-relaunch")
        _adb_watcher_task = None
    
    global _session_monitor_task
    _session_monitor_task = asyncio.create_task(session_monitor_task())
    print("[SESSION_MONITOR] Started background loop")

    try:
        yield
    finally:
        if _adb_watcher_task and not _adb_watcher_task.done():
            _adb_watcher_task.cancel()
            try:
                await _adb_watcher_task
            except asyncio.CancelledError:
                pass


app = FastAPI(lifespan=lifespan)

app.add_middleware(
    CORSMiddleware,
    allow_origins=[
        "http://localhost:5173",
        "http://localhost:5174",
        "http://127.0.0.1:5173",
        "http://127.0.0.1:5174",
    ],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)


class CommandRequest(BaseModel):
    device_id: str
    action: Literal["play", "pause", "next", "prev", "like"]


class DeviceLabelBody(BaseModel):
    label: str


def _allow_public_registration() -> bool:
    v = os.getenv("ALLOW_PUBLIC_REGISTRATION", "1").strip().lower()
    return v in ("1", "true", "yes", "on")


def _db_device_to_out(row: dict) -> DeviceOut:
    caps_raw = row.get("capabilities_json") or "[]"
    try:
        caps = json.loads(caps_raw) if caps_raw else []
        if not isinstance(caps, list):
            caps = []
    except json.JSONDecodeError:
        caps = []
    return DeviceOut(
        device_id=row.get("device_id", ""),
        label=row.get("label"),
        status=row.get("status", "offline"),
        capabilities=[str(x) for x in caps],
        last_seen=row.get("last_seen", ""),
        app_version=row.get("app_version") or None,
    )


def _task_row_to_task_out(row: dict) -> TaskOut:
    return TaskOut(
        id=int(row["id"]),
        task_name=row.get("task_name", ""),
        action_type=row.get("action_type", ""),
        search_query=row.get("search_query") or "",
        action_params=row.get("action_params") or {},
        created_at=row.get("created_at", ""),
        updated_at=row.get("updated_at", ""),
    )


@app.post("/login", response_model=LoginResponse)
async def login(body: LoginRequest) -> LoginResponse:
    user = await get_user_by_username(body.username.strip().lower())
    if user is None or not verify_password(body.password, user.get("password_hash", "")):
        raise HTTPException(
            status_code=401,
            detail={"reason": "INVALID_CREDENTIALS"},
        )
    token = create_access_token(
        user_id=int(user["id"]),
        username=str(user["username"]),
    )
    return LoginResponse(access_token=token, token_type="bearer")


@app.post("/register", response_model=RegisterResponse)
async def register(request: Request, body: RegisterRequest) -> RegisterResponse:
    if not _allow_public_registration():
        raise HTTPException(
            status_code=403,
            detail={"reason": "REGISTRATION_DISABLED"},
        )
    registration_rate_limiter.check(client_ip(request))
    existing = await get_user_by_username(body.username)
    if existing is not None:
        raise HTTPException(
            status_code=409,
            detail={"reason": "USERNAME_TAKEN"},
        )
    try:
        user = await create_user(body.username, hash_password(body.password))
    except Exception:
        raise HTTPException(
            status_code=409,
            detail={"reason": "USERNAME_TAKEN"},
        ) from None
    token = create_access_token(
        user_id=int(user["id"]),
        username=str(user["username"]),
    )
    return RegisterResponse(
        access_token=token,
        token_type="bearer",
        user=UserOut(id=int(user["id"]), username=str(user["username"])),
    )


@app.get("/tasks", response_model=list[TaskOut])
async def api_list_tasks(_user: dict = Depends(get_current_user)) -> list[TaskOut]:
    rows = await list_tasks()
    return [_task_row_to_task_out(r) for r in rows]


@app.post("/tasks", response_model=TaskOut)
async def api_create_task(body: TaskCreate, _user: dict = Depends(get_current_user)) -> TaskOut:
    row = await create_task(
        body.task_name,
        body.action_type,
        body.search_query,
        body.action_params,
    )
    return _task_row_to_task_out(row)


@app.patch("/tasks/{task_id}", response_model=TaskOut)
async def api_update_task(
    task_id: int,
    body: TaskUpdate,
    _user: dict = Depends(get_current_user),
) -> TaskOut:
    row = await update_task(
        task_id,
        name=body.task_name,
        action_type=body.action_type,
        search_query=body.search_query,
        action_params=body.action_params,
    )
    if row is None:
        raise HTTPException(status_code=404, detail="Task not found")
    return _task_row_to_task_out(row)


@app.delete("/tasks/{task_id}")
async def api_delete_task(task_id: int, _user: dict = Depends(get_current_user)) -> dict:
    ok = await delete_task(task_id)
    if not ok:
        raise HTTPException(status_code=404, detail="Task not found")
    return {"ok": True}


# --- Sessions ---

@app.get("/api/sessions/active")
async def get_active_session(user: dict = Depends(get_current_user)):
    """Finds the currently running session and its latest track update."""
    active_sessions = await list_sessions(user_id=user["id"], status="running")
    if not active_sessions:
        return {"active": False}
    
    session = active_sessions[0]
    task = await get_task(session["task_id"])
    
    # Try to find the latest track update for this session's command
    # We need the command_id. We'll look for the latest dispatch for this session.
    # For now, let's just return the session and task info.
    
    return {
        "active": True,
        "session": session,
        "task": task,
        "last_track": session.get("last_track"),
        "is_liked": bool(session.get("is_liked"))
    }


@app.post("/sessions", response_model=SessionOut)
async def api_create_session(body: SessionCreate, _user: dict = Depends(get_current_user)) -> SessionOut:
    # 1. Validate times
    try:
        start_dt = datetime.fromisoformat(body.start_time)
        end_dt = datetime.fromisoformat(body.end_time)
        if end_dt <= start_dt:
            raise HTTPException(status_code=400, detail={"reason": "END_TIME_BEFORE_START"})
    except ValueError:
        raise HTTPException(status_code=400, detail={"reason": "INVALID_TIME_FORMAT"})

    # 2. Check for conflicts on this device
    existing = await list_sessions() # In a real app, we'd filter in SQL
    for sess in existing:
        if sess["device_id"] == body.device_id and sess["status"] in ("scheduled", "running"):
            s_start = datetime.fromisoformat(sess["start_time"])
            s_end = datetime.fromisoformat(sess["end_time"])
            # Overlap check
            if (start_dt < s_end) and (end_dt > s_start):
                raise HTTPException(
                    status_code=409, 
                    detail={"reason": "SESSION_CONFLICT", "message": "Another session is already scheduled for this time slot."}
                )

    row = await create_session(
        _user["id"],
        body.task_id,
        body.device_id,
        body.start_time,
        body.end_time
    )
    return SessionOut(**row)


@app.get("/sessions", response_model=list[SessionOut])
async def api_list_sessions(status: str | None = None, _user: dict = Depends(get_current_user)) -> list[SessionOut]:
    rows = await list_sessions(user_id=_user["id"], status=status)
    return [SessionOut(**r) for r in rows]


@app.delete("/sessions/{session_id}")
async def api_delete_session(session_id: int, _user: dict = Depends(get_current_user)) -> dict:
    # If running, try to send stop command
    sess = await list_sessions()
    target = next((s for s in sess if s["id"] == session_id), None)
    if target and target["status"] == "running":
        ws, _ = await _apk_ws_for_dispatch(target["device_id"])
        if ws:
            await ws.send_text(json.dumps({"type": "STOP_SESSION"}))
            await update_session_status(session_id, "cancelled")

    ok = await delete_session(session_id)
    if not ok:
        raise HTTPException(status_code=404, detail="Session not found")
    return {"ok": True}


@app.get("/api/devices", response_model=list[DeviceOut])
async def api_devices_db(_user: dict = Depends(get_current_user)) -> list[DeviceOut]:
    rows = await list_devices_db()
    return [_db_device_to_out(r) for r in rows]


@app.get("/runs", response_model=list[RunOut])
async def api_list_runs(
    task_id: int | None = None,
    device_id: str | None = None,
    limit: int = 100,
    _user: dict = Depends(get_current_user),
) -> list[RunOut]:
    rows = await list_runs(task_id=task_id, device_id=device_id, limit=limit)
    return [RunOut(**r) for r in rows]


@app.get("/runs/{run_id}", response_model=RunOut)
async def api_get_run(run_id: str, _user: dict = Depends(get_current_user)) -> RunOut:
    row = await get_run(run_id)
    if row is None:
        raise HTTPException(status_code=404, detail="Run not found")
    return RunOut(**row)


@app.get("/runs/{run_id}/events", response_model=list[RunEventOut])
async def api_run_events(run_id: str, _user: dict = Depends(get_current_user)) -> list[RunEventOut]:
    if await get_run(run_id) is None:
        raise HTTPException(status_code=404, detail="Run not found")
    events = await list_run_events(run_id)
    return [
        RunEventOut(
            id=int(e["id"]),
            run_id=e["run_id"],
            command_id=e["command_id"],
            event_type=e["event_type"],
            reason_code=e.get("reason_code") or None,
            payload=e.get("payload"),
            timestamp=e.get("timestamp", ""),
        )
        for e in events
    ]


@app.post("/send_command", response_model=SendCommandResponse)
async def send_command(body: SendCommandRequest, _user: dict = Depends(get_current_user)) -> SendCommandResponse:
    task = await get_task(body.task_id)
    if task is None:
        raise HTTPException(status_code=404, detail="Task not found")

    target_device_id = body.device_id.strip()
    apk_ws, bound_device_id = await _apk_ws_for_dispatch(target_device_id)
    if apk_ws is None:
        raise HTTPException(
            status_code=409,
            detail={"reason": "DEVICE_OFFLINE"},
        )

    command_id = str(uuid.uuid4())
    run_id = str(uuid.uuid4())
    command_type = _get_refined_command_type(task)
    ttl_ms = _command_ttl_ms()
    ttl_sec = max(1, ttl_ms // 1000)
    issued_at = datetime.now(timezone.utc).isoformat()

    await create_run(
        run_id,
        int(task["id"]),
        bound_device_id,
        command_id,
        status="dispatched",
    )
    _command_run_index[command_id] = run_id

    is_new, _existing = await record_dispatch(command_id, command_type, bound_device_id)
    if not is_new:
        _command_run_index.pop(command_id, None)
        raise HTTPException(status_code=409, detail="Duplicate command_id collision")

    outbound_base = {
        "type": "DISPATCH_COMMAND",
        "command_id": command_id,
        "command_type": command_type,
        "task_id": task["id"],
        "action_type": task.get("action_type"),
        "action_params": task.get("action_params") or {},
        "search_query": task.get("search_query") or "",
        "issued_at": issued_at,
        "ttl": ttl_sec,
        "ttl_ms": ttl_ms,
    }

    async def _dispatch_job() -> None:
        ev = register_command_wait(command_id)
        try:
            ws, bound = await _apk_ws_for_dispatch(target_device_id)
            if ws is None:
                end = datetime.now(timezone.utc).isoformat()
                await update_run_status(run_id, "failed", end_time=end)
                _command_run_index.pop(command_id, None)
                _command_seen_failure.discard(command_id)
                fail_msg = {
                    "type": "STEP_FAILED",
                    "command_id": command_id,
                    "reason_code": "DEVICE_OFFLINE",
                }
                await log_command_event(command_id, "STEP_FAILED", "DEVICE_OFFLINE", None)
                await update_dispatch_status(
                    command_id,
                    status="STEP_FAILED",
                    last_event="STEP_FAILED",
                    last_payload=fail_msg,
                )
                await broadcast_frontends(fail_msg)
                return
            outbound = {**outbound_base, "device_id": bound}
            await ws.send_text(json.dumps(outbound))
            await asyncio.wait_for(ev.wait(), timeout=float(ttl_sec) + 5.0)
        except asyncio.TimeoutError:
            end = datetime.now(timezone.utc).isoformat()
            await update_run_status(run_id, "timed_out", end_time=end)
            _command_run_index.pop(command_id, None)
            _command_seen_failure.discard(command_id)
        except Exception:
            end = datetime.now(timezone.utc).isoformat()
            await update_run_status(run_id, "failed", end_time=end)
            _command_run_index.pop(command_id, None)
            _command_seen_failure.discard(command_id)
        finally:
            cancel_command_wait(command_id)

    await enqueue_device_job(bound_device_id, _dispatch_job)
    return SendCommandResponse(command_id=command_id, run_id=run_id, status="dispatched")


@app.get("/health")
async def health() -> dict:
    return {"status": "ok"}


@app.get("/devices")
async def devices() -> dict:
    return {"devices": await list_devices()}


@app.get("/registered-devices")
async def registered_devices() -> dict:
    rows = await list_device_bindings()
    out: list[dict] = []
    for row in rows:
        last = _normalize_field(row.get("last_device_id"))
        out.append(
            {
                "apk_instance_id": row.get("apk_instance_id", ""),
                "label": row.get("label") or "",
                "android_id": row.get("android_id") or "",
                "last_device_id": last,
                "last_seen": row.get("last_seen") or "",
                "online": await _device_has_connected_apk(last),
            }
        )
    return {"devices": out}


@app.post("/registered-devices/{apk_instance_id:path}/label")
async def update_registered_device_label(
    apk_instance_id: str,
    body: DeviceLabelBody,
    _user: dict = Depends(get_current_user),
) -> dict:
    if not await fetch_binding_by_apk(apk_instance_id):
        raise HTTPException(status_code=404, detail="Unknown apk_instance_id")
    ok = await set_device_label(apk_instance_id, body.label.strip())
    if not ok:
        raise HTTPException(status_code=404, detail="Unknown apk_instance_id")
    row = await fetch_binding_by_apk(apk_instance_id)
    if row is None:
        raise HTTPException(status_code=404, detail="Unknown apk_instance_id")
    last = _normalize_field(row.get("last_device_id"))
    return {
        "apk_instance_id": row.get("apk_instance_id", ""),
        "label": row.get("label") or "",
        "android_id": row.get("android_id") or "",
        "last_device_id": last,
        "last_seen": row.get("last_seen") or "",
        "online": await _device_has_connected_apk(last),
    }


@app.post("/command")
async def command(
    payload: CommandRequest,
    _user: dict = Depends(get_current_user),
) -> dict:
    adb_target = await _pick_active_transport(payload.device_id)
    result = await run_adb_command(adb_target, payload.action)
    if not result["success"]:
        raise HTTPException(status_code=400, detail=result["error"] or "ADB command failed")
    return {
        "success": True,
        "action": payload.action,
        "device_id": adb_target,
        "transport": "adb",
    }


@app.websocket("/ws/device/{device_id:path}")
async def device_socket(websocket: WebSocket, device_id: str):
    await websocket.accept()
    expected_secret = os.getenv("DEVICE_SHARED_SECRET", "")
    try:
        raw = await asyncio.wait_for(websocket.receive_text(), timeout=30.0)
        hello = json.loads(raw)
    except WebSocketDisconnect as exc:
        print(
            "[DEVICE_WS_CLOSE] phase=hello_wait "
            f"device_path={device_id!r} "
            f"code={getattr(exc, 'code', None)!r} "
            f"reason={getattr(exc, 'reason', None)!r}"
        )
        return
    except (asyncio.TimeoutError, json.JSONDecodeError, TypeError):
        await websocket.close(code=1008, reason="EXPECTED_DEVICE_HELLO")
        return

    if hello.get("type") != "DEVICE_HELLO":
        await websocket.close(code=1008, reason="EXPECTED_DEVICE_HELLO")
        return

    device_token = _normalize_field(hello.get("device_auth_token")) or _normalize_field(
        hello.get("shared_secret", "")
    )
    if device_token != expected_secret:
        try:
            await websocket.send_text(
                json.dumps({"type": "HELLO_REJECT", "reason": "INVALID_TOKEN"})
            )
        except Exception:
            pass
        await websocket.close(code=4001, reason="INVALID_SECRET")
        return

    apk_instance_id = _normalize_field(hello.get("apk_instance_id")) or _normalize_field(
        hello.get("device_id")
    )
    if not apk_instance_id:
        apk_instance_id = device_id

    resolved_device_id = await resolve_adb_device_id(
        path_device_id=device_id,
        hello_device_id=_normalize_field(hello.get("device_id")),
        hello_adb_device_id=_normalize_field(hello.get("adb_device_id")),
        hello_android_id=_normalize_field(hello.get("android_id")),
        apk_instance_id=apk_instance_id,
        source_host=_normalize_field(getattr(websocket.client, "host", "")),
    )
    if not resolved_device_id:
        # ADB can temporarily disappear during USB unplug while APK socket is still healthy.
        # Keep a stable ws-only identity so frontend can still show the phone online.
        resolved_device_id = f"ws:{apk_instance_id}"
        print(
            "[DEVICE_BIND] resolved_by=ws_only_fallback "
            f"apk_instance_id={apk_instance_id!r} device_key={resolved_device_id!r}"
        )

    old_device = apk_instance_to_device.get(apk_instance_id)
    if old_device and old_device != resolved_device_id:
        _unbind_device(old_device)

    existing_apk_instance = device_to_apk_instance.get(resolved_device_id)
    if existing_apk_instance and existing_apk_instance != apk_instance_id:
        apk_instance_to_device.pop(existing_apk_instance, None)

    connected_apks[resolved_device_id] = websocket
    apk_instance_to_device[apk_instance_id] = resolved_device_id
    device_to_apk_instance[resolved_device_id] = apk_instance_id
    websocket_bindings[websocket] = (apk_instance_id, resolved_device_id)
    print(f"[DEBUG] Device bound: resolved_device_id={resolved_device_id}, apk_instance_id={apk_instance_id}")
    await upsert_device_binding(
        apk_instance_id,
        _normalize_field(hello.get("android_id")),
        resolved_device_id,
    )
    hello_label = _compose_phone_label(
        _normalize_field(hello.get("manufacturer")),
        _normalize_field(hello.get("model")),
    )
    if hello_label:
        await set_device_label(apk_instance_id, hello_label)
        _last_known_apk_labels[apk_instance_id] = hello_label

    label = hello_label or resolved_device_id
    try:
        for d in await list_devices():
            if d.get("id") == resolved_device_id:
                label = d.get("label") or resolved_device_id
                break
    except Exception:
        pass
    caps = hello.get("capabilities")
    if not isinstance(caps, list):
        caps = []
    app_version = _normalize_field(hello.get("app_version")) or _normalize_field(
        hello.get("version")
    )
    now_iso = datetime.now(timezone.utc).isoformat()
    await upsert_device_row(
        resolved_device_id,
        label=label,
        status="online",
        capabilities=caps,
        last_seen=now_iso,
        app_version=app_version or None,
    )
    await websocket.send_text(
        json.dumps(
            {
                "type": "HELLO_ACK",
                "device_id": resolved_device_id,
                "apk_instance_id": apk_instance_id,
                "server_time": now_iso,
            }
        )
    )
    await broadcast_frontends({"type": "DEVICE_ONLINE", "device_id": resolved_device_id})
    await schedule_registry_broadcast()

    try:
        while True:
            raw_message = await websocket.receive_text()
            try:
                message = json.loads(raw_message)
            except json.JSONDecodeError:
                continue
            event_type = message.get("type")
            if event_type in (
                "STEP_STARTED",
                "STEP_OK",
                "STEP_FAILED",
                "COMMAND_DONE",
                "STEP_LOG",
                "SESSION_START",
                "TRACK_UPDATE",
            ):
                if "device_id" not in message:
                    message["device_id"] = resolved_device_id
                await persist_and_broadcast_apk_event(message)
    except WebSocketDisconnect:
        pass
    finally:
        binding = websocket_bindings.pop(websocket, None)
        if binding:
            _apk_instance_id, bound_device_id = binding
            if connected_apks.get(bound_device_id) is websocket:
                _unbind_device(bound_device_id)
                await set_device_status_db(bound_device_id, "offline")
                await broadcast_frontends(
                    {"type": "DEVICE_OFFLINE", "device_id": bound_device_id}
                )
                await schedule_registry_broadcast()


@app.websocket("/ws/frontend")
async def frontend_socket(websocket: WebSocket):
    await websocket.accept()
    try:
        user = await get_user_from_ws_token(websocket.query_params.get("token"))
    except HTTPException:
        await websocket.close(code=1008, reason="UNAUTHORIZED")
        return
    frontend_clients.add(websocket)
    
    # 3. PROACTIVE PUSH: Send current track info for any active sessions immediately
    try:
        active_sessions = await list_sessions(user_id=user["id"], status="running")
        for sess in active_sessions:
            if sess.get("last_track"):
                track_msg = {
                    "type": "STEP_LOG",
                    "step_name": "TRACK_UPDATE",
                    "device_id": sess["device_id"],
                    "message": f"{sess['last_track']}|isLiked={'true' if sess.get('is_liked') else 'false'}"
                }
                await websocket.send_text(json.dumps(track_msg))
    except Exception as e:
        print(f"[WS_FRONTEND] Failed to push initial state: {e}")

    await websocket.send_text(
        json.dumps(
            {"type": "DEVICE_REGISTRY", "devices": list(_latest_registry_snapshot)}
        )
    )
    await schedule_registry_broadcast()
    try:
        while True:
            raw = await websocket.receive_text()
            try:
                message = json.loads(raw)
            except json.JSONDecodeError:
                continue

            if message.get("type") == "REQUEST_REGISTRY":
                await websocket.send_text(
                    json.dumps(
                        {
                            "type": "DEVICE_REGISTRY",
                            "devices": list(_latest_registry_snapshot),
                        }
                    )
                )
                await schedule_registry_broadcast()
                continue

            if message.get("type") == "PING":
                await websocket.send_text(
                    json.dumps({"type": "PONG", "id": message.get("id")})
                )
                continue

            if message.get("type") == "SESSION_CONTROL":
                # Forward real-time skip/like/follow to the device
                target_id = message.get("device_id")
                if target_id:
                    ws, _ = await _apk_ws_for_dispatch(target_id)
                    if ws:
                        await ws.send_text(json.dumps(message))
                        print(f"[WS_FRONTEND] Forwarded control {message.get('action')} to {target_id}")
                continue

            if message.get("type") == "STOP_SESSION":
                target_id = message.get("device_id")
                if target_id:
                    ws, _ = await _apk_ws_for_dispatch(target_id)
                    if ws:
                        await ws.send_text(json.dumps({"type": "STOP_SESSION"}))
                        print(f"[WS_FRONTEND] Sent STOP_SESSION to {target_id}")
                continue

            if message.get("type") != "DISPATCH_COMMAND":
                continue

            command_id = message.get("command_id")
            command_type = message.get("command_type")
            target_device = message.get("device_id")
            issued_at = message.get("issued_at")
            ttl = message.get("ttl", 30)

            if not command_id or not command_type or not target_device:
                await websocket.send_text(
                    json.dumps(
                        {
                            "type": "STEP_FAILED",
                            "command_id": command_id,
                            "reason_code": "INVALID_PAYLOAD",
                        }
                    )
                )
                continue

            is_new, _existing = await record_dispatch(command_id, command_type, target_device)
            if not is_new:
                prior = await fetch_command_events(command_id)
                if not prior:
                    dup_msg = {
                        "type": "STEP_FAILED",
                        "command_id": command_id,
                        "reason_code": "DUPLICATE",
                    }
                    await websocket.send_text(json.dumps(dup_msg))
                else:
                    await replay_command_events(websocket, command_id)
                continue

            apk_ws, bound_device_id = await _apk_ws_for_dispatch(target_device)
            if apk_ws is None:
                fail_msg = {
                    "type": "STEP_FAILED",
                    "command_id": command_id,
                    "reason_code": "DEVICE_OFFLINE",
                }
                await log_command_event(command_id, "STEP_FAILED", "DEVICE_OFFLINE", None)
                await update_dispatch_status(
                    command_id,
                    status="STEP_FAILED",
                    last_event="STEP_FAILED",
                    last_payload=fail_msg,
                )
                await websocket.send_text(json.dumps(fail_msg))
                await broadcast_frontends(fail_msg)
                continue

            outbound = {
                "type": "DISPATCH_COMMAND",
                "command_id": command_id,
                "command_type": command_type,
                "device_id": bound_device_id,
                "issued_at": issued_at,
                "ttl": ttl,
            }
            try:
                await apk_ws.send_text(json.dumps(outbound))
            except Exception:
                _unbind_device(bound_device_id)
                fail_msg = {
                    "type": "STEP_FAILED",
                    "command_id": command_id,
                    "reason_code": "DEVICE_OFFLINE",
                }
                await log_command_event(command_id, "STEP_FAILED", "DEVICE_OFFLINE", None)
                await update_dispatch_status(
                    command_id,
                    status="STEP_FAILED",
                    last_event="STEP_FAILED",
                    last_payload=fail_msg,
                )
                await websocket.send_text(json.dumps(fail_msg))
                await schedule_registry_broadcast()
    except WebSocketDisconnect:
        pass
    finally:
        frontend_clients.discard(websocket)
