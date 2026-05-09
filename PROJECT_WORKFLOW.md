# Spotify Automation Project Workflow

```mermaid
sequenceDiagram
    participant User
    participant Dashboard as Web Dashboard (React)
    participant Backend as FastAPI Server
    participant DB as SQLite Database
    participant Bot as Android App (Accessibility)
    participant Spotify as Spotify App

    Note over Bot, Backend: Persistent WebSocket Connection
    Bot->>Backend: HELLO (ID, Model, Version)
    Backend->>Dashboard: DEVICE_ONLINE

    User->>Dashboard: Schedule Session (Metallica)
    Dashboard->>Backend: POST /sessions
    Backend->>DB: Save Session (Status: Scheduled)

    loop Every 2 Seconds
        Backend->>DB: Check due sessions
    end

    Backend->>Bot: DISPATCH_COMMAND (Search & Play)
    Bot->>Spotify: Collapse Now Playing (Swipe)
    Bot->>Spotify: Search & Select Result
    Bot->>Spotify: Click Play/Shuffle
    
    loop Every 15 Seconds
        Bot->>Spotify: Monitor Playback
        Bot->>Backend: TRACK_UPDATE (Song, Liked)
        Backend->>Dashboard: Broadcast Status
        Dashboard->>User: Update Live Monitor (UI)
    end

    Backend->>Bot: STOP_SESSION (Time limit reached)
    Bot->>Spotify: Pause Music
    Backend->>DB: Update Session (Status: Completed)
```

This document outlines the end-to-end technical workflow of the Spotify Automation system, covering the interaction between the Android Bot, the Python Backend, and the Web Dashboard.

---

## 1. System Architecture Overview

The project consists of three core components:
1.  **Android Bot (APK)**: The "executor" that interacts directly with the Spotify app using Android Accessibility Services.
2.  **Backend (FastAPI)**: The "brain" that manages device connections, session scheduling, and database persistence.
3.  **Dashboard (React)**: The "command center" where users schedule tasks and monitor live device status.

---

## 2. Phase 1: The Connection (Handshake)

1.  **Device Registration**: When the Android app starts, it initiates a persistent **WebSocket connection** to the Backend.
2.  **HELLO Exchange**: The app sends a `HELLO` payload containing its device ID, model name, and Spotify version.
3.  **Registry Update**: The Backend adds the device to the `app.db` and broadcasts a `DEVICE_ONLINE` event to any connected web dashboards.

---

## 3. Phase 2: Scheduling & Monitoring

1.  **Creating a Session**: The user selects a device and a task (e.g., "Play Artist: Metallica") on the Dashboard.
2.  **Persistence**: The Dashboard sends a POST request to the Backend, which saves the session as `scheduled` in the database.
3.  **Background Monitor**: A background task in the Backend (`session_monitor_task`) scans the database every 2 seconds. When a session's start time is reached, it triggers the dispatch logic.

---

## 4. Phase 3: Command Dispatch & Execution

1.  **Dispatch**: The Backend sends a `DISPATCH_COMMAND` JSON payload to the specific Android device via its active WebSocket.
2.  **APK Reception**: `BackendSocketService.java` receives the command and passes it to the `SpotifyUiAutomation` engine.
3.  **UI Cleanup**: Before doing anything, the bot checks if the "Now Playing" screen is open and uses a **Swipe Down gesture** to collapse it.
4.  **Navigation & Search**:
    *   The bot navigates to the **Search** tab.
    *   It types the query (e.g., "Metallica") using `simulateTyping`.
    *   It applies filters (e.g., "Artists") and finds the best match using fuzzy-matching logic.
5.  **Playback**: The bot clicks the result and triggers the **Shuffle/Play** button.

---

## 5. Phase 4: Real-time Feedback Loop

1.  **Step Logs**: As the bot performs each action (Searching, Clicking, Playing), it sends `STEP_LOG` events back to the Backend.
2.  **Track Updates**: Once music starts, the bot enters a **Monitoring Loop**. Every 15 seconds, it checks what is currently playing and sends a `TRACK_UPDATE` (including the track name and "Liked" status).
3.  **Dashboard Sync**: The Backend receives these updates and forwards them instantly to the Dashboard's **Live Monitor**, which updates the UI (animations, track titles, and pulse indicators).

---

## 6. Phase 5: Session Conclusion

1.  **Completion**: When the session end time is reached, the Backend sends a `STOP_SESSION` command.
2.  **Cleanup**: The bot pauses the music and returns the status to "Idle."
3.  **Status Update**: The Backend marks the session as `completed` in the database.
