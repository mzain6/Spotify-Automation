# Spotify Remote — Complete Project Workflow

This document describes how control flows **from file to file** across the React frontend, FastAPI backend, ADB over Wi‑Fi, and the Android helper app that drives Spotify via accessibility.

---

## 1. High-level architecture

The user interacts with a **browser UI** (Vite + React). The UI opens a **WebSocket** to **`/ws/frontend`** for a live **device registry** and to **dispatch** `LIKE_CURRENT_SONG` commands (with idempotency on the server). The **APK** connects to **`/ws/device/{device_id}`** with `DEVICE_HELLO` + `DEVICE_SHARED_SECRET`, then receives `DISPATCH_COMMAND` and emits `STEP_*` / `COMMAND_DONE` events the backend relays to the dashboard. The server still runs **ADB** for `GET /devices` (labels + serials) and **`POST /command`** for playback / fallback. The legacy **ADB broadcast** path (`AutoLikeReceiver`) remains for manual/ADB-triggered likes without the WebSocket.

```mermaid
flowchart LR
  subgraph frontend [Frontend_ViteReact]
    A[Browser_UI]
  end
  subgraph backend [Backend_FastAPI]
    B[main_py]
    C[adb_bridge_py]
    D[database_py]
  end
  subgraph adb [ADB_WiFi]
    E[adb_exe]
  end
  subgraph android [Android_APK]
    F[AutoLikeReceiver]
    G[SpotifyAccessibilityService]
    H[MainActivity]
  end
  subgraph spotify [Spotify_App]
    I[com_spotify_music]
  end
  A -->|HTTP| B
  B --> C
  B --> D
  C -->|subprocess| E
  E -->|shell_am| F
  E -->|shell_am_broadcast| I
  F -->|startActivity| I
  F -->|triggerLikeFlow| G
  G -->|ACTION_CLICK| I
  H -->|launcher_only| A
```

---

## 2. Files and responsibilities (then “goes to” next file)

### Frontend (Vite + React)

| File | Role | Next step |
|------|------|-----------|
| [frontend/src/main.jsx](frontend/src/main.jsx) | React entry: mounts the root component. | → [frontend/src/App.jsx](frontend/src/App.jsx) |
| [frontend/src/App.jsx](frontend/src/App.jsx) | Holds `selectedDevice` state; renders header, `DeviceSelector`, `SpotifyControls`. | → [frontend/src/components/DeviceSelector.jsx](frontend/src/components/DeviceSelector.jsx) and [frontend/src/components/SpotifyControls.jsx](frontend/src/components/SpotifyControls.jsx) |
| [frontend/src/components/DeviceSelector.jsx](frontend/src/components/DeviceSelector.jsx) | Renders registry from props (`device_id`, `label`, `status`); offline rows disabled; **Refresh** sends `REQUEST_REGISTRY` over WS (falls back to REST on error). | → [frontend/src/api/socket.js](frontend/src/api/socket.js) |
| [frontend/src/components/SpotifyControls.jsx](frontend/src/components/SpotifyControls.jsx) | **Like** sends `DISPATCH_COMMAND` over WS; subscribes for `STEP_STARTED` / `STEP_OK` / `STEP_FAILED` / `COMMAND_DONE`; if socket down, falls back to `sendCommand(..., "like")`. | → [frontend/src/api/socket.js](frontend/src/api/socket.js) and [frontend/src/api/client.js](frontend/src/api/client.js) |
| [frontend/src/api/socket.js](frontend/src/api/socket.js) | Singleton `WebSocket` to `/ws/frontend`, exponential reconnect, `subscribe` / `sendWs` / `requestDeviceRegistry`. | → [backend/main.py](backend/main.py) (WS) |
| [frontend/src/api/client.js](frontend/src/api/client.js) | Axios + `getWsBaseUrl()` / `WS_BASE_URL`; `getDevices()` → `GET /devices`; `sendCommand()` → `POST /command`. | → [backend/main.py](backend/main.py) (HTTP) |

Environment: [frontend/.env](frontend/.env) — `VITE_API_BASE_URL` points at the backend (e.g. `http://localhost:8000`).

---

### Backend (FastAPI + SQLite)

| File | Role | Next step |
|------|------|-----------|
| [backend/main.py](backend/main.py) | FastAPI + CORS; `GET /health`, `GET /devices`, `POST /command`; **`/ws/device/{device_id:path}`** (APK hello + relay + registry broadcasts); **`/ws/frontend`** (registry snapshot, `DISPATCH_COMMAND`, idempotency, `REQUEST_REGISTRY`). | → [backend/adb_bridge.py](backend/adb_bridge.py) and [backend/database.py](backend/database.py) |
| [backend/adb_bridge.py](backend/adb_bridge.py) | `list_devices()`: runs `adb devices`, parses lines with status `device`, enriches `label` via `getprop` (`_get_device_label`). `run_adb_command()`: validates `device_id`, runs ADB; for `like` runs explicit broadcast to `AutoLikeReceiver`; for play/pause/next/prev runs Spotify intents; calls `log_command`. Uses `_run_subprocess` (Windows-safe). | → OS `adb` process → phone |
| [backend/database.py](backend/database.py) | `init_db()`: `command_log`, `command_events`, `dispatched_commands`; helpers `log_command_event`, `record_dispatch`, `update_dispatch_status`, `fetch_command_events` (DB errors swallowed). | SQLite file from `DATABASE_URL` in [backend/.env](backend/.env) |

Optional: [backend/.env](backend/.env) — `DATABASE_URL`, `ADB_PATH`, **`DEVICE_SHARED_SECRET`** (must match APK `BuildConfig.DEVICE_SHARED_SECRET`).

---

### Android app (helper + accessibility)

| File | Role | Next step |
|------|------|-----------|
| [app/src/main/AndroidManifest.xml](app/src/main/AndroidManifest.xml) | Declares `MainActivity`, exported `AutoLikeReceiver` with action `com.spotifyautomation.bot.ACTION_AUTO_LIKE`, and `SpotifyAccessibilityService` with meta-data pointing to accessibility XML. | → components below |
| [app/src/main/java/com/spotifyautomation/bot/MainActivity.kt](app/src/main/java/com/spotifyautomation/bot/MainActivity.kt) | Launcher activity: status text only (no like button for remote flow). | User may open app manually; remote like does not require it |
| [app/src/main/java/com/spotifyautomation/bot/AutoLikeReceiver.kt](app/src/main/java/com/spotifyautomation/bot/AutoLikeReceiver.kt) | `onReceive`: logs trigger; calls `openSpotify(context)`; after a **random 2–3 s** delay sets `SpotifyAccessibilityService.triggerLikeFlow = true`; 15s timeout clears flag if stuck. | → Spotify app + → [SpotifyAccessibilityService.java](app/src/main/java/com/spotifyautomation/bot/SpotifyAccessibilityService.java) |
| [app/src/main/java/com/spotifyautomation/bot/SpotifyAccessibilityService.java](app/src/main/java/com/spotifyautomation/bot/SpotifyAccessibilityService.java) | On Spotify `AccessibilityEvent`: if `triggerLikeFlow`, dumps UI tree from `getRootInActiveWindow()`, detects screen (Now Playing vs Home), navigates mini-player if needed, finds like node by id/desc, `performAction(ACTION_CLICK)`. Exposes **`sInstance`** and **`captureCurrentTrackName()`** for WebSocket-driven runs. | → Spotify UI |
| [app/src/main/java/com/spotifyautomation/bot/BackendSocketService.kt](app/src/main/java/com/spotifyautomation/bot/BackendSocketService.kt) | OkHttp WebSocket to **`/ws/device/{WS_DEVICE_ID}`**; sends `DEVICE_HELLO`; handles `DISPATCH_COMMAND` with TTL check via `SpotifyUiAutomation`; emits `STEP_*` / `COMMAND_DONE`; exponential backoff reconnect. | → FastAPI + → [SpotifyUiAutomation.java](app/src/main/java/com/spotifyautomation/bot/SpotifyUiAutomation.java) |
| [app/src/main/java/com/spotifyautomation/bot/SpotifyUiAutomation.java](app/src/main/java/com/spotifyautomation/bot/SpotifyUiAutomation.java) | Worker thread + main-thread UI access: open Spotify, wait for like control, click + verify (one retry), read `track_info_view_title` for `STEP_OK`. | → `SpotifyAccessibilityService.sInstance` |
| [app/src/main/res/xml/accessibility_config.xml](app/src/main/res/xml/accessibility_config.xml) | Service configuration (package filter / capabilities). | Loaded by manifest meta-data |

---

## 3. End-to-end flows (Mermaid)

### Flow A — Device discovery

```mermaid
flowchart TD
  DS[DeviceSelector_mount_or_Refresh]
  CJ[client_js_getDevices]
  GH[main_py_GET_devices]
  LD[adb_bridge_list_devices]
  ADB[adb_devices_shell]
  RSP[JSON_devices_array]
  UI[Dropdown_populated]
  DS --> CJ
  CJ --> GH
  GH --> LD
  LD --> ADB
  ADB --> RSP
  RSP --> UI
```

### Flow B — Like current track

```mermaid
flowchart TD
  U[User_checks_Like_checkbox]
  SC[SpotifyControls_handleLikeToggle]
  CJ[client_js_sendCommand_like]
  PC[main_py_POST_command]
  RAC[adb_bridge_run_adb_command]
  BC[adb_am_broadcast_to_AutoLikeReceiver]
  AL[AutoLikeReceiver_onReceive]
  OS[openSpotify]
  DLY[Random_delay_2_to_3s]
  ARM[triggerLikeFlow_true]
  SV[SpotifyAccessibilityService]
  CL[ACTION_CLICK_like_button]
  U --> SC
  SC --> CJ
  CJ --> PC
  PC --> RAC
  RAC --> BC
  BC --> AL
  AL --> OS
  OS --> DLY
  DLY --> ARM
  ARM --> SV
  SV --> CL
```

---

## 4. Sequence diagram — Like current track

```mermaid
sequenceDiagram
  participant User
  participant SpotifyControls
  participant client as api_client_js
  participant main as main_py
  participant bridge as adb_bridge_py
  participant adb as ADB_shell
  participant recv as AutoLikeReceiver
  participant spot as Spotify_app
  participant svc as SpotifyAccessibilityService

  User->>SpotifyControls: Check_Like_current_track
  SpotifyControls->>client: sendCommand_deviceId_like
  client->>main: POST_command_JSON
  main->>bridge: run_adb_command
  bridge->>bridge: list_devices_validate
  bridge->>adb: am_broadcast_n_Receiver_a_ACTION
  adb->>recv: deliver_broadcast
  recv->>spot: startActivity_launch_Spotify
  Note over recv: Handler_postDelayed_random_2s_to_3s
  recv->>svc: triggerLikeFlow_true
  spot-->>svc: AccessibilityEvents
  svc->>spot: navigate_if_needed_ACTION_CLICK
  svc->>spot: ACTION_CLICK_like
  main-->>client: 200_success_JSON
  client-->>SpotifyControls: resolve
  SpotifyControls-->>User: status_text_updated
```

---

## 5. Data and logging

- **Backend command audit:** Every `run_adb_command` path ends in `log_command()` in [backend/database.py](backend/database.py) → table `command_log` (device, action, success, stdout/stderr text, timestamp).
- **Android debug:** Tag `SpotifyBot` in Logcat — look for `[LIKE_FLOW_TRIGGER]`, `[LIKE_FLOW_ARMED]`, `[OPEN_SPOTIFY]`, `[SCREEN]`, `[LIKE_CLICK]`, tree dump markers.

---

## 6. Quick reference — “If this happens, look here”

| Symptom | Likely place |
|---------|----------------|
| Dropdown empty | [backend/adb_bridge.py](backend/adb_bridge.py) `list_devices()` — ADB missing, wrong `ADB_PATH`, or no `device` status |
| Label is only IP | Same file — `_get_device_label` / `getprop` failing |
| `POST /command` 400 device not found | `device_id` not in current `adb devices` list |
| Like does nothing on phone | [AutoLikeReceiver.kt](app/src/main/java/com/spotifyautomation/bot/AutoLikeReceiver.kt) not receiving broadcast; or accessibility off |
| Spotify opens but no like | [SpotifyAccessibilityService.java](app/src/main/java/com/spotifyautomation/bot/SpotifyAccessibilityService.java) — UI selectors / timing |
| `/devices` 500 on Windows | [backend/adb_bridge.py](backend/adb_bridge.py) `_run_subprocess` / event loop; [backend/main.py](backend/main.py) sets Proactor policy |

---

## Status

**Documentation:** This `WORKFLOW.md` is the single reference for file-to-file control flow across frontend, backend, ADB, and Android layers.

---

## 7. Work done in each file

### Frontend files

- [frontend/src/main.jsx](frontend/src/main.jsx): React bootstrapping is set up to mount the app into `#root`.
- [frontend/src/App.jsx](frontend/src/App.jsx): Main UI composition is implemented with `Spotify Remote` header, `DeviceSelector`, and `SpotifyControls`.
- [frontend/src/components/DeviceSelector.jsx](frontend/src/components/DeviceSelector.jsx): Device fetch on mount and refresh is implemented; manual device selection is enforced (no auto-select).
- [frontend/src/components/SpotifyControls.jsx](frontend/src/components/SpotifyControls.jsx): Like checkbox flow is implemented; sends `like` command, handles in-flight state, and displays status/error messages.
- [frontend/src/api/client.js](frontend/src/api/client.js): Axios client and API helpers (`getDevices`, `sendCommand`) are implemented.
- [frontend/.env](frontend/.env): Backend base URL wiring is configured via `VITE_API_BASE_URL`.

### Backend files

- [backend/main.py](backend/main.py): FastAPI app, CORS, lifespan DB init, and routes (`/health`, `/devices`, `/command`) are implemented; accepts action `like`.
- [backend/adb_bridge.py](backend/adb_bridge.py): Async ADB bridge is implemented for listing devices and running commands, including:
  - Windows-safe subprocess fallback,
  - friendly label enrichment from device properties,
  - explicit `like` broadcast to `AutoLikeReceiver`,
  - Spotify playback intents for play/pause/next/prev.
- [backend/database.py](backend/database.py): SQLite schema creation and command logging (`log_command`) are implemented.
- [backend/.env](backend/.env): Runtime configuration for `DATABASE_URL` and `ADB_PATH` is set.
- [backend/requirements.txt](backend/requirements.txt): Backend dependency list is defined for FastAPI runtime.

### Android files

- [app/src/main/AndroidManifest.xml](app/src/main/AndroidManifest.xml): Components are declared (`MainActivity`, `SpotifyAccessibilityService`, `AutoLikeReceiver`) with required intent/actions and accessibility metadata.
- [app/src/main/java/com/spotifyautomation/bot/MainActivity.kt](app/src/main/java/com/spotifyautomation/bot/MainActivity.kt): Launcher screen is simplified to status-only (no like button in APK UI).
- [app/src/main/java/com/spotifyautomation/bot/AutoLikeReceiver.kt](app/src/main/java/com/spotifyautomation/bot/AutoLikeReceiver.kt): Broadcast receiver flow is implemented to open Spotify and arm `triggerLikeFlow` after random 2–3 second delay, with timeout reset.
- [app/src/main/java/com/spotifyautomation/bot/SpotifyAccessibilityService.java](app/src/main/java/com/spotifyautomation/bot/SpotifyAccessibilityService.java): Accessibility automation is implemented for:
  - Spotify foreground event handling,
  - full UI tree logging,
  - screen detection (home/now playing),
  - navigation to now playing,
  - like button discovery and click with confirmation logs.
- [app/src/main/res/xml/accessibility_config.xml](app/src/main/res/xml/accessibility_config.xml): Accessibility service behavior/config contract is defined for the service.
