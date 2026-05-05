# Spotify Automation Bot

End-to-end project for controlling Spotify on Android devices from a web dashboard.

It includes:

- **Frontend** (React + Vite): device list, multi-device selection, and like command dispatch.
- **Backend** (FastAPI + WebSocket + SQLite): device registry, command dispatch, event relay, and ADB integration.
- **Android APK** (Kotlin/Java): persistent device socket client + accessibility-driven Spotify automation.

---

## What It Does

- Shows connected devices in a web UI.
- Lets you select one or more devices and run **Like current song**.
- Sends commands over device WebSocket for per-device outcomes.
- Reports success/failure per device independently (one failure does not block others).
- Keeps persistent device records (`apk_instance_id`) in SQLite.
- Auto-relaunches the APK when a new ADB device appears.

---

## Architecture (High Level)

1. Frontend opens `ws://.../ws/frontend` for live registry + command events.
2. APK opens `ws://.../ws/device/{apk_instance_id}` and sends `DEVICE_HELLO`.
3. Backend resolves APK to current ADB transport, sends `HELLO_ACK`, and marks device online.
4. Frontend sends `DISPATCH_COMMAND`.
5. APK executes accessibility automation and returns `STEP_*` + `COMMAND_DONE`.
6. Backend relays events to frontend and persists command history.

---

## Repository Structure

- `frontend/` - React app (UI + websocket client)
- `backend/` - FastAPI server, ADB bridge, SQLite helpers
- `app/` - Android application module (`:app`)
- `WORKFLOW.md` - detailed file-to-file flow documentation

---

## Prerequisites

### Common

- Git
- Android phone(s) with:
  - Spotify installed
  - Developer options + USB/Wireless debugging enabled
  - Accessibility service enabled for this APK

### Frontend

- Node.js 20+
- npm

### Backend

- Python 3.10+ (tested on 3.11)
- `adb` installed and reachable

### Android

- Android Studio / Gradle toolchain

---

## Environment Configuration

### Backend (`backend/.env`)

```env
DATABASE_URL=./app.db
ADB_PATH=C:/path/to/adb.exe
DEVICE_SHARED_SECRET=changeme

# Dashboard auth (JWT)
JWT_SECRET=change-me-to-a-long-random-string
ACCESS_TOKEN_EXPIRE_MINUTES=60
COMMAND_TTL_MS_DEFAULT=180000
ALLOW_PUBLIC_REGISTRATION=1
```

`DEVICE_SHARED_SECRET` must match APK `BuildConfig.DEVICE_SHARED_SECRET`.

### Dashboard login

1. **Create the first user (CLI)** from `backend/`:

   `python scripts/create_user.py myuser mypassword`

2. Or use **Register** on `/register` if `ALLOW_PUBLIC_REGISTRATION=1`.

3. Open the web app (`/` redirects to `/login` or `/dashboard`). Sign in; the frontend stores a JWT and opens `/ws/frontend?token=...` for live updates.

4. Protected HTTP routes (tasks, runs, `/send_command`, `/command`) require `Authorization: Bearer <token>`.

### Frontend (`frontend/.env`)

```env
VITE_API_BASE_URL=http://localhost:8000
```

### APK BuildConfig (`app/build.gradle.kts`)

Configured in `defaultConfig`:

- `BACKEND_WS_HOST`
- `BACKEND_WS_PORT`
- `DEVICE_SHARED_SECRET`

When network changes, update host if needed and reinstall APK.

---

## Install & Run

## 1) Backend

```bash
cd backend
pip install -r requirements.txt
python -m uvicorn main:app --host 0.0.0.0 --port 8000
```

Health check:

```bash
curl http://localhost:8000/health
```

## 2) Frontend

```bash
cd frontend
npm install
npm run dev -- --host 0.0.0.0 --port 5173
```

Open: `http://localhost:5173` (or printed Vite URL).

## 3) Android APK

Build/install:

```bash
cd app
../gradlew assembleDebug
adb install -r build/outputs/apk/debug/app-debug.apk
```

Launch:

```bash
adb shell monkey -p com.spotifyautomation.bot -c android.intent.category.LAUNCHER 1
```

---

## Core Runtime Features

## Device Binding & Stability

- Host normalization supports IPv4 + IPv6-mapped addresses.
- Persistent mapping table (`device_bindings`) stores:
  - `apk_instance_id`
  - `android_id`
  - `last_device_id`
  - `label`
  - `last_seen`
- Resolver is DB-first and supports USB/wireless transport shifts.
- **USB + Wi-Fi same phone:** `GET /devices` includes `hardware_serial` (`ro.serialno`). The device registry marks **every** ADB transport for that serial **online** if the APK is connected on **any** of them. The APK WebSocket binds to the **USB** transport when both are present; `POST /command` and WebSocket `DISPATCH_COMMAND` target the USB id when you pick either row.
- Distinct close reasons:
  - `INVALID_SECRET`
  - `BIND_FAILED`
  - `EXPECTED_DEVICE_HELLO`

## Multi-Device Commands

- UI supports checkbox multi-select.
- One command generated per selected device.
- Results are tracked and rendered per device.

## Auto Relaunch on New ADB Device

- Backend watcher polls ADB device IDs.
- On newly connected device, backend force-stops + relaunches APK automatically.

## Slow Device Handling

- Automation adds extra wait/retry before returning `UI_TREE_EMPTY`.
- Reduces false failures on slower phones.

---

## HTTP & WebSocket API

## HTTP

- `GET /health` - backend status
- `GET /devices` - current ADB devices
- `GET /registered-devices` - persisted device records + online state
- `POST /registered-devices/{apk_instance_id}/label` - set label
- `POST /command` - ADB command fallback (`play|pause|next|prev|like`)

## WebSocket

- `/ws/frontend`:
  - receives `DEVICE_REGISTRY`, `DEVICE_ONLINE`, `DEVICE_OFFLINE`, `STEP_*`, `COMMAND_DONE`
  - accepts `DISPATCH_COMMAND`, `REQUEST_REGISTRY`
- `/ws/device/{device_id:path}`:
  - receives APK `DEVICE_HELLO`
  - sends `HELLO_ACK`
  - receives/sends command lifecycle events

---

## Troubleshooting

## Device appears offline but is connected before

- Check current ADB state:

```bash
adb devices
```

Only `device` status is healthy. `offline` or missing rows cause offline UI.

## Multiple stale ADB identities shown

- Wireless ADB aliases can become stale. Backend filters `adb-..._adb-tls-connect._tcp` style IDs from UI registry.

## Bind failures

- Ensure backend and APK secrets match.
- Ensure phone appears in `adb devices`.
- Restart backend if old process is still serving old logic.

## Reconnect churn / blinking

- Keep only one backend process on port 8000.
- Avoid running multiple uvicorn instances.

## Useful commands

```bash
adb devices
adb logcat -d -s SpotifyBot
netstat -ano | findstr :8000
```

---

## Database

SQLite file: `backend/app.db`

Main tables:

- `command_log`
- `command_events`
- `dispatched_commands`
- `device_bindings`

---

## Security Notes

- Do not commit real secrets in `.env` or `build.gradle.kts`.
- Use a strong `DEVICE_SHARED_SECRET` outside local development.
- Prefer private/trusted networks for ADB over Wi-Fi.

---

## Development Notes

- Backend uses async subprocess calls for ADB.
- Frontend uses a singleton websocket client with reconnect.
- Android side uses accessibility events and UI-tree based click logic.

For a deep, file-by-file flow reference, see `WORKFLOW.md`.

