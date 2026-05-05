# PROJECT STATUS CURRENT - SpotifyAutomation Bot

This file is the latest status snapshot of the project and reflects the current code state.

## 1) Current Snapshot

Project: `SpotifyAutomation Bot` (Android app with Accessibility Service for Spotify automation)

Current state:
- Accessibility Service is registered, enabled, and receives Spotify events.
- Spotify can be launched from app UI with primary + fallback intent flow.
- A trigger-based "Like Current Track" flow is implemented.
- Full Spotify UI tree dump is active in logs for debugging selectors.
- Screen detection and navigation logic exists (Now Playing vs Home/Unknown).
- Like button lookup and click attempt are implemented with confirmation check.
- Current Android build compiles successfully.

## 2) Milestone 1 Progress Estimate

Overall Milestone 1 progress (based on evidence in this repo/session): **~75% to 82%**

Breakdown:
- Documentation read-through: done (as reported)
- Android setup + Accessibility setup: largely done
- Spotify launch + first click framework: done at implementation level
- Structured verification and formal reason-code contract: partially done
- Backend and frontend environment proof from this workspace/session: still pending evidence

## 3) What Is Done (Verified)

- Accessibility Service class exists and runs:
  - `onServiceConnected()`
  - `onAccessibilityEvent()`
  - `onInterrupt()`
- Service logs lifecycle and raw events with `SpotifyBot`.
- Service safely handles null events and null roots.
- Service filters Spotify package events (`com.spotify.music`).
- Manifest has Spotify package query for Android 11+ package visibility.
- Accessibility config captures Spotify events with window-content retrieval.
- Main UI has `Like Current Track` button.
- MainActivity launches Spotify using:
  - `getLaunchIntentForPackage(...)` (primary)
  - explicit package launcher fallback intent
- Trigger flow delay and timeout are implemented:
  - arm after 2500ms
  - timeout reset after 15000ms
- Service includes per-event cooldown (1000ms) to avoid rapid repeated actions.
- Service dumps full node tree every Spotify event.
- Service detects screen and:
  - attempts mini-player navigation when not on now playing
  - attempts like click on now playing
- Build verification has succeeded repeatedly with `:app:assembleDebug`.

## 4) File-by-File Work Detail

### A) `app/src/main/java/com/spotifyautomation/bot/MainActivity.kt`

Purpose:
- User trigger layer for the automation flow.

Implemented behavior:
- Renders a button: `Like Current Track`.
- On click:
  1. logs trigger (`[LIKE_FLOW_TRIGGER]`)
  2. calls `openSpotify()`
  3. arms flow after delay:
     - `SpotifyAccessibilityService.triggerLikeFlow = true` at 2500ms
     - logs `[LIKE_FLOW_ARMED]`
  4. runs safety timeout:
     - at 15000ms, if still true => set false and log `[LIKE_FLOW_TIMEOUT]`

`openSpotify()` behavior:
- Method 1:
  - `getLaunchIntentForPackage("com.spotify.music")`
  - adds `FLAG_ACTIVITY_NEW_TASK` and `FLAG_ACTIVITY_REORDER_TO_FRONT`
- Method 2 fallback:
  - `Intent(ACTION_MAIN)` + `CATEGORY_LAUNCHER` + `setPackage("com.spotify.music")`
- Logs success/failure and exception cases.

### B) `app/src/main/java/com/spotifyautomation/bot/SpotifyAccessibilityService.java`

Purpose:
- Core automation engine driven by accessibility events.

Implemented behavior:
- Logs service connected status (`[SERVICE]`).
- Logs raw event as first line (`[RAW_EVENT]`).
- Filters to Spotify package events.
- Applies event cooldown:
  - `ACTION_COOLDOWN_MS = 1000`
- Reads root with null protection and logs diagnostics.
- Always dumps full tree for Spotify events:
  - `dumpNodeTree(root, 0)`

Flow control:
- If `triggerLikeFlow` is false:
  - logs `[FLOW_IDLE]` and returns.
- If true:
  - detects current screen with `detectScreen(...)`
  - switch behavior:
    - `NOW_PLAYING` -> consume trigger and call `attemptLike(...)`
    - `HOME` or `OTHER` -> call `navigateToNowPlaying(...)`
    - `UNKNOWN` -> wait for next event and retry later

Selectors and constants currently used:
- `LIKE_BUTTON_ID = com.spotify.music:id/add_to_button`
- `LIKE_BUTTON_DESC = Add item`
- `NOW_PLAYING_INDICATOR_ID = com.spotify.music:id/nowplaying_elements_playpause_button`
- `MINI_PLAYER_ID = com.spotify.music:id/tracks_carousel_view`
- `TRACK_TITLE_ID = com.spotify.music:id/track_info_view_title`

Like logic:
- Finds like button by ID first, then description fallback.
- Performs `ACTION_CLICK`.
- Confirms after 800ms using fresh root and fresh button state.
- Logs outcomes (`[LIKE_START]`, `[LIKE_SEARCH]`, `[LIKE_CLICK]`, `[LIKE_CONFIRM]`).

### C) `app/src/main/AndroidManifest.xml`

Purpose:
- App component and service registration.

Current relevant entries:
- `<queries>` includes:
  - `<package android:name="com.spotify.music" />`
- Accessibility service declaration:
  - `android:name=".SpotifyAccessibilityService"`
  - `android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE"`
  - intent action `android.accessibilityservice.AccessibilityService`
  - metadata -> `@xml/accessibility_config`

### D) `app/src/main/res/xml/accessibility_config.xml`

Purpose:
- Accessibility capabilities for service.

Current config highlights:
- `android:accessibilityEventTypes="typeAllMask"`
- `android:accessibilityFeedbackType="feedbackAllMask"`
- `android:accessibilityFlags="flagReportViewIds|flagRetrieveInteractiveWindows"`
- `android:canRetrieveWindowContent="true"`
- `android:packageNames="com.spotify.music"`
- timeout and description configured

### E) `app/src/main/res/values/strings.xml`

Purpose:
- Display strings for app and accessibility service metadata.

Configured:
- `app_name`
- `accessibility_service_label`
- `accessibility_service_description`

## 5) Runtime Evidence Summary

From recent logs and tests:
- Spotify events are being received by the service.
- Full tree dumps are present.
- Confirmed Spotify nodes are visible (example IDs observed in logs):
  - `com.spotify.music:id/add_to_button`
  - `com.spotify.music:id/tracks_carousel_view`
  - `com.spotify.music:id/track_info_view_title`
  - `com.spotify.music:id/nowplaying_elements_playpause_button`
- Trigger race condition was identified and mitigated with delayed arming.

## 6) Remaining Work (Milestone 1 Gap Checklist)

### Still needed for clean Milestone 1 closure

- Standardize outcome reason codes exactly as milestone spec where needed:
  - `UI_ELEMENT_NOT_FOUND`
  - `UNEXPECTED_STATE`
- Ensure explicit "state changed as expected" verification path after click.
- Add one guaranteed retry policy for click/state-check path:
  - wait 1 second
  - retry once
- Verify final log format consistency for every action path:
  - timestamp
  - action name
  - result
  - reason code on failure

### Potential non-Android milestone gaps (if not already done outside this repo)

- FastAPI environment setup + proof:
  - server run, `/docs`, envs, DB created
- React/Vite environment setup + proof:
  - app run and backend API connectivity
- Architecture mapping artifacts:
  - command lifecycle, TTL/idempotency, reason-code interpretation notes

## 7) Immediate Next 3 Actions

1. Finalize reason-code contract in service logs (`UI_ELEMENT_NOT_FOUND`, `UNEXPECTED_STATE`) with strict consistency.
2. Add explicit 1-second single retry for like attempt/state verification when first attempt fails or state unchanged.
3. Run one end-to-end validation and capture a short evidence log block showing:
   - trigger armed
   - now playing detected
   - target found
   - click result
   - state verification result

## 8) Done / In Progress / Remaining

Done:
- Accessibility infrastructure
- Spotify launch integration
- Triggered automation scaffold
- Selector discovery + node dump diagnostics

In Progress:
- Reliability/timing tuning for like flow across dynamic Spotify rendering states

Remaining:
- Formal milestone-grade verification/reason-code compliance and (if pending) frontend/backend environment proof artifacts
