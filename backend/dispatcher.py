"""Per-device sequential dispatch: one in-flight command per device_id at a time."""

from __future__ import annotations

import asyncio
import traceback
from collections.abc import Awaitable, Callable
from typing import Any

# command_id -> Event set when COMMAND_DONE (or failure path) received from device
_command_done_events: dict[str, asyncio.Event] = {}

# device_id -> queue of async callables (no-arg) to run sequentially
_device_queues: dict[str, asyncio.Queue[Callable[[], Awaitable[None]]]] = {}
_device_workers: dict[str, asyncio.Task[None]] = {}
_worker_lock = asyncio.Lock()


def register_command_wait(command_id: str) -> asyncio.Event:
    ev = asyncio.Event()
    _command_done_events[command_id] = ev
    return ev


def signal_command_done(command_id: str) -> None:
    ev = _command_done_events.pop(command_id, None)
    if ev is not None and not ev.is_set():
        ev.set()


def cancel_command_wait(command_id: str) -> None:
    """Remove waiter without signaling (e.g. timeout or disconnect)."""
    _command_done_events.pop(command_id, None)


async def _device_worker_loop(device_id: str) -> None:
    q = _device_queues.get(device_id)
    if q is None:
        return
    while True:
        try:
            job = await q.get()
        except asyncio.CancelledError:
            break
        try:
            await job()
        except Exception:
            traceback.print_exc()
        finally:
            try:
                q.task_done()
            except Exception:
                pass


async def _ensure_worker(device_id: str) -> None:
    async with _worker_lock:
        if device_id not in _device_queues:
            _device_queues[device_id] = asyncio.Queue()
        t = _device_workers.get(device_id)
        if t is None or t.done():
            _device_workers[device_id] = asyncio.create_task(_device_worker_loop(device_id))


async def enqueue_device_job(
    device_id: str,
    job: Callable[[], Awaitable[None]],
) -> None:
    if not device_id:
        return
    await _ensure_worker(device_id)
    q = _device_queues[device_id]
    await q.put(job)
