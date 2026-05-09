import asyncio
import os
import sys
import time

from database import log_command

ACTION_TO_INTENT = {
    "play": "com.spotify.music.playpause",
    "pause": "com.spotify.music.playpause",
    "next": "com.spotify.music.next",
    "prev": "com.spotify.music.previous",
}

# TTL caches (seconds)
_DEVICE_IDS_TTL = 5.0
_LIST_DEVICES_TTL = 30.0

# Per-shell-call timeout (slow / Doze devices can otherwise block list_devices forever)
_SHELL_TIMEOUT_SEC = 4.0
_ADB_DEVICES_TIMEOUT_SEC = 10.0

_device_ids_cache: tuple[float, list[str]] | None = None
_list_devices_cache: tuple[float, list[dict]] | None = None


def _adb_executable() -> str:
    return os.getenv("ADB_PATH", "adb")


def _parse_device_ids_from_output(output: str) -> list[str]:
    devices: list[str] = []
    for line in output.splitlines():
        if not line.strip() or line.startswith("List of devices attached"):
            continue
        parts = line.split()
        if len(parts) < 2:
            continue
        device_id, status = parts[0], parts[1]
        if status == "device":
            devices.append(device_id)
    return devices


async def _run_subprocess(*args: str) -> tuple[int, bytes, bytes]:
    try:
        process = await asyncio.create_subprocess_exec(
            *args,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        stdout, stderr = await process.communicate()
        return process.returncode, stdout, stderr
    except NotImplementedError:
        return await asyncio.to_thread(_run_subprocess_in_thread, args)


async def _run_subprocess_timed(
    *args: str, timeout_sec: float = _SHELL_TIMEOUT_SEC
) -> tuple[int, bytes, bytes]:
    """Like _run_subprocess but kills the child on timeout (avoids hung list_devices)."""
    try:
        process = await asyncio.create_subprocess_exec(
            *args,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
    except FileNotFoundError:
        raise
    except NotImplementedError:
        return await asyncio.to_thread(_run_subprocess_in_thread, args)

    try:
        stdout, stderr = await asyncio.wait_for(
            process.communicate(), timeout=timeout_sec
        )
        return process.returncode, stdout, stderr
    except asyncio.TimeoutError:
        try:
            process.kill()
            await asyncio.wait_for(process.wait(), timeout=2.0)
        except (ProcessLookupError, asyncio.TimeoutError):
            pass
        return (124, b"", b"TIMEOUT")


def _run_subprocess_in_thread(args: tuple[str, ...]) -> tuple[int, bytes, bytes]:
    async def runner() -> tuple[int, bytes, bytes]:
        process = await asyncio.create_subprocess_exec(
            *args,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        stdout, stderr = await process.communicate()
        return process.returncode, stdout, stderr

    if sys.platform == "win32":
        asyncio.set_event_loop_policy(asyncio.WindowsProactorEventLoopPolicy())
    return asyncio.run(runner())


async def _get_device_label(device_id: str) -> str:
    try:
        _, model_stdout, _ = await _run_subprocess_timed(
            _adb_executable(),
            "-s",
            device_id,
            "shell",
            "getprop",
            "ro.product.model",
        )
        _, brand_stdout, _ = await _run_subprocess_timed(
            _adb_executable(),
            "-s",
            device_id,
            "shell",
            "getprop",
            "ro.product.brand",
        )
    except FileNotFoundError:
        return device_id

    model = model_stdout.decode("utf-8", errors="replace").strip()
    brand = brand_stdout.decode("utf-8", errors="replace").strip()

    if model and brand:
        return f"{brand} {model}"
    if model:
        return model
    return device_id


async def _get_android_id(device_id: str) -> str:
    try:
        _, stdout, _ = await _run_subprocess_timed(
            _adb_executable(),
            "-s",
            device_id,
            "shell",
            "settings",
            "get",
            "secure",
            "android_id",
        )
    except FileNotFoundError:
        return ""
    return stdout.decode("utf-8", errors="replace").strip()


async def _get_hardware_serial(device_id: str) -> str:
    """Same ro.serialno across USB and wireless transports for one physical device."""
    try:
        _, stdout, _ = await _run_subprocess_timed(
            _adb_executable(),
            "-s",
            device_id,
            "shell",
            "getprop",
            "ro.serialno",
        )
    except FileNotFoundError:
        return ""
    return stdout.decode("utf-8", errors="replace").strip()


async def list_device_ids() -> list[str]:
    """Cheap: one `adb devices` subprocess only. Cached ~5s."""
    global _device_ids_cache
    now = time.monotonic()
    if _device_ids_cache is not None:
        ts, ids = _device_ids_cache
        if now - ts < _DEVICE_IDS_TTL:
            return list(ids)

    try:
        _, stdout, _ = await _run_subprocess_timed(
            _adb_executable(), "devices", timeout_sec=_ADB_DEVICES_TIMEOUT_SEC
        )
    except FileNotFoundError:
        _device_ids_cache = (now, [])
        return []

    output = stdout.decode("utf-8", errors="replace")
    ids = _parse_device_ids_from_output(output)
    _device_ids_cache = (now, ids)
    return list(ids)


def invalidate_device_caches() -> None:
    global _device_ids_cache, _list_devices_cache
    _device_ids_cache = None
    _list_devices_cache = None


async def _build_one_device(device_id: str) -> dict:
    label, android_id, hardware_serial = await asyncio.gather(
        _get_device_label(device_id),
        _get_android_id(device_id),
        _get_hardware_serial(device_id),
    )
    return {
        "id": device_id,
        "label": label,
        "status": "device",
        "android_id": android_id,
        "hardware_serial": hardware_serial,
    }


async def list_devices() -> list[dict]:
    """Full metadata per device. Cached ~30s; metadata fetched in parallel."""
    global _list_devices_cache
    now = time.monotonic()
    if _list_devices_cache is not None:
        ts, devices = _list_devices_cache
        if now - ts < _LIST_DEVICES_TTL:
            return [dict(d) for d in devices]

    try:
        _, stdout, _ = await _run_subprocess_timed(
            _adb_executable(), "devices", timeout_sec=_ADB_DEVICES_TIMEOUT_SEC
        )
    except FileNotFoundError:
        _list_devices_cache = (now, [])
        return []

    output = stdout.decode("utf-8", errors="replace")
    device_ids = _parse_device_ids_from_output(output)
    if not device_ids:
        _list_devices_cache = (now, [])
        return []

    devices = await asyncio.gather(*[_build_one_device(did) for did in device_ids])
    _list_devices_cache = (now, list(devices))
    return [dict(d) for d in devices]


async def run_adb_command(device_id: str, action: str) -> dict:
    devices = await list_devices()
    if not any(device["id"] == device_id for device in devices):
        error = f"Device '{device_id}' is not connected or not authorized."
        result = {"success": False, "output": "", "error": error}
        await log_command(device_id, action, False, "", error)
        return result

    if action == "like":
        try:
            return_code, stdout, stderr = await _run_subprocess_timed(
                _adb_executable(),
                "-s",
                device_id,
                "shell",
                "am",
                "broadcast",
                "-n",
                "com.spotifyautomation.bot/.AutoLikeReceiver",
                "-a",
                "com.spotifyautomation.bot.ACTION_AUTO_LIKE",
            )
        except FileNotFoundError:
            error = "ADB executable not available for async subprocess on this runtime."
            await log_command(device_id, action, False, "", error)
            return {"success": False, "output": "", "error": error}

        output = stdout.decode("utf-8", errors="replace").strip()
        error = stderr.decode("utf-8", errors="replace").strip()
        success = return_code == 0
        await log_command(device_id, action, success, output, error)
        return {"success": success, "output": output, "error": error}

    intent = ACTION_TO_INTENT.get(action)
    if not intent:
        error = f"Unsupported action '{action}'."
        result = {"success": False, "output": "", "error": error}
        await log_command(device_id, action, False, "", error)
        return result

    try:
        return_code, stdout, stderr = await _run_subprocess_timed(
            _adb_executable(),
            "-s",
            device_id,
            "shell",
            "am",
            "broadcast",
            "-a",
            intent,
        )
    except FileNotFoundError:
        error = "ADB executable not available for async subprocess on this runtime."
        await log_command(device_id, action, False, "", error)
        return {"success": False, "output": "", "error": error}

    output = stdout.decode("utf-8", errors="replace").strip()
    error = stderr.decode("utf-8", errors="replace").strip()
    success = return_code == 0

    await log_command(device_id, action, success, output, error)
    return {"success": success, "output": output, "error": error}


async def relaunch_bot_app(device_id: str) -> dict:
    """Force-stop and relaunch the APK on a specific ADB device."""
    try:
        stop_code, stop_out, stop_err = await _run_subprocess_timed(
            _adb_executable(),
            "-s",
            device_id,
            "shell",
            "am",
            "force-stop",
            "com.spotifyautomation.bot",
        )
        launch_code, launch_out, launch_err = await _run_subprocess_timed(
            _adb_executable(),
            "-s",
            device_id,
            "shell",
            "monkey",
            "-p",
            "com.spotifyautomation.bot",
            "-c",
            "android.intent.category.LAUNCHER",
            "1",
        )
    except FileNotFoundError:
        return {
            "success": False,
            "error": "ADB executable not available for async subprocess on this runtime.",
        }

    success = stop_code == 0 and launch_code == 0
    output = (stop_out + launch_out).decode("utf-8", errors="replace").strip()
    error = (stop_err + launch_err).decode("utf-8", errors="replace").strip()
    return {"success": success, "output": output, "error": error}


async def force_stop_spotify(device_id: str) -> bool:
    """Force-stop Spotify app on the device to clear it from recents."""
    try:
        code, _, _ = await _run_subprocess_timed(
            _adb_executable(),
            "-s",
            device_id,
            "shell",
            "am",
            "force-stop",
            "com.spotify.music",
        )
        return code == 0
    except Exception:
        return False
