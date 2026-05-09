package com.spotifyautomation.bot;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/**
 * Spotify like flow for WebSocket commands. All AccessibilityNodeInfo access
 * happens on the main looper.
 */
public final class SpotifyUiAutomation {

    private static final String TAG = "SpotifyBot";
    private static final String TREE_TAG = "SpotifyBotTree";
    private static final String SPOTIFY_PACKAGE = "com.spotify.music";
    private static final String TRACK_TITLE_ID = "com.spotify.music:id/track_info_view_title";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static volatile boolean stopSessionRequested = false;
    private static String lastReportedTrack = "";

    public static void requestStopSession() {
        stopSessionRequested = true;
        Log.w(TAG, "[SESSION] Emergency stop requested!");
    }

    public interface ResultCallback {
        void onDone(String commandId, String deviceId, String outcome, String trackName, boolean alreadyLiked,
                String likeState, String reasonCode);

        void onStep(String commandId, String deviceId, String stepName, String message);
    }

    private enum LaunchResult {
        OK, NOT_INSTALLED, FAILED
    }

    public static void runLikeDispatch(
            Context appContext,
            JSONObject payload,
            ResultCallback callback) {
        EXECUTOR.submit(() -> {
            String cmdId = payload.optString("command_id", "UNKNOWN");
            String devId = payload.optString("device_id", "UNKNOWN");

            try {
                String commandType = payload.optString("command_type", "");
                String searchQuery = payload.optString("search_query", "");
                long issuedAtEpochMs = payload.optLong("issued_at_ms", 0);

                if ("PLAY_ARTIST".equals(commandType) || "SEARCH_AND_PLAY".equals(commandType)) {
                    executePlayFromArtist(cmdId, devId, payload, callback);
                    return;
                }

                if ("FOLLOW_ARTIST".equals(commandType)) {
                    executeFollowArtist(cmdId, devId, payload, callback);
                    return;
                }

                if ("PLAY_PLAYLIST".equals(commandType)) {
                    executePlayFromPlaylist(cmdId, devId, payload, callback);
                    return;
                }

                if ("PLAY_ALBUM".equals(commandType)) {
                    executePlayFromAlbum(cmdId, devId, payload, callback);
                    return;
                }

                if ("CREATE_PLAYLIST".equals(commandType)) {
                    executeCreatePlaylist(cmdId, devId, payload, callback);
                    return;
                }

                if ("ADD_PLAYLIST_TO_LIBRARY".equals(commandType)) {
                    executeAddPlaylistToLibrary(cmdId, devId, payload, callback);
                    return;
                }

                // For legacy Like flow, we'll keep the simple signature or update it
                processCommand(appContext, payload, callback);
            } catch (Throwable firstError) {
                Log.w(
                        TAG,
                        "[LIKE_RETRY_AFTER_EXCEPTION] "
                                + firstError.getClass().getSimpleName()
                                + ": "
                                + firstError.getMessage());
                SystemClock.sleep(1500L);
                try {
                    processCommand(appContext, payload, callback);
                } catch (Throwable secondError) {
                    Log.e(
                            TAG,
                            "INTERNAL_ERROR after retry: "
                                    + secondError.getClass().getName()
                                    + " "
                                    + secondError.getMessage(),
                            secondError);
                    callback.onDone(cmdId, devId, "INTERNAL_ERROR", null, false, "", "DISPATCH_CRASH");
                }
            }
        });
    }

    private static void processCommand(
            Context appContext,
            JSONObject payload,
            ResultCallback callback) {
        String cmdId = payload.optString("command_id", "UNKNOWN");
        String devId = payload.optString("device_id", "UNKNOWN");
        long issuedAtEpochMs = payload.optLong("issued_at_ms", 0);
        int ttlSeconds = payload.optInt("ttl", 30);

        long now = System.currentTimeMillis();
        // Allow for 60 second default TTL if not specified, and handle missing
        // timestamp gracefully
        if (issuedAtEpochMs > 0) {
            long deadline = issuedAtEpochMs + (ttlSeconds > 0 ? ttlSeconds : 60) * 1000L;
            if (now > deadline) {
                Log.w("SpotifyBot", "[TTL] Command expired. Issued: " + issuedAtEpochMs + ", Now: " + now);
                logStep("TTL_CHECK", false, "TTL_EXPIRED");
                callback.onDone(cmdId, devId, "TTL_EXPIRED", null, false, "", "TTL_EXPIRED");
                return;
            }
        } else {
            Log.i("SpotifyBot", "[TTL] No timestamp found in payload, skipping safety check.");
        }

        if (!SpotifyAccessibilityService.isAccessibilityActive()) {
            logStep("ACCESSIBILITY_CHECK", false, "ACCESSIBILITY_SERVICE_OFF");
            callback.onDone(cmdId, devId, "ACCESSIBILITY_SERVICE_OFF", null, false, "", "SERVICE_OFF");
            return;
        }

        LaunchResult launchResult = launchSpotifyOnMain(appContext);
        if (launchResult == LaunchResult.NOT_INSTALLED) {
            logStep("SPOTIFY_LAUNCH", false, "SPOTIFY_NOT_INSTALLED");
            callback.onDone(cmdId, devId, "SPOTIFY_NOT_INSTALLED", null, false, "", "APP_NOT_INSTALLED");
            return;
        }

        // Start the Like Flow in the background
        logStep("LIKE_FLOW", true, "STARTING");
        SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
        if (service != null) {
            service.triggerLikeFlow = true;

            // Wait a moment for the UI to update, then grab the real name
            SystemClock.sleep(1500);
            String realTrack = SpotifyNavigator.getCurrentTrackInfo(service.getRootInActiveWindow());
            callback.onDone(cmdId, devId, "LIKED", realTrack, false, "liked", "");
        } else {
            callback.onDone(cmdId, devId, "SERVICE_ERROR", null, false, "", "SERVICE_MISSING");
        }
    }

    private static void executePlayFromArtist(String cmdId, String devId, JSONObject payload, ResultCallback callback) {
        SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
        String artistName = payload.optString("artist_name", payload.optString("search_query", ""));

        // FIX: Extract mode and search type from action_params
        JSONObject params = payload.optJSONObject("action_params");
        String mode = (params != null) ? params.optString("artist_mode", "CATALOG") : "CATALOG";
        String searchType = (params != null) ? params.optString("search_type", "ARTIST") : "ARTIST";
        boolean likeSong = (params != null) && params.optBoolean("like_song", false);

        callback.onStep(cmdId, devId, "STEP_STARTED", "Starting " + searchType + " flow for " + artistName);
        
        // CLEANUP: If Now Playing is covering the UI, swipe it down first
        if (SpotifyNavigator.isNowPlayingVisible(service)) {
            Log.i(TAG, "[CLEANUP] Now Playing detected. Collapsing...");
            SpotifyNavigator.swipeDown(service);
        }

        HumanBehaviorEngine.applyRandomDelay(2000, 4000);

        // 1. Navigation to Search
        if (!SpotifyNavigator.navigateToSearch(service)) {
            callback.onDone(cmdId, devId, "STEP_FAILED", "NAVIGATION_FAILED", false, "", "NAV_SEARCH_FAILED");
            return;
        }
        HumanBehaviorEngine.applyRandomDelay(2000, 4000);

        // 2. Search Logic based on Mode
        // For all modes (CATALOG, THIS_IS, RADIO), we start by finding the Artist
        String searchQuery = artistName;
        String filter = "Artists";
        String matchType = "Artist";

        if ("SONG".equals(searchType)) {
            filter = "Songs";
            matchType = "Song";
        }

        if (SpotifyNavigator.focusSearchInput(service)) {
            SystemClock.sleep(800);

            // Re-find the exact editable node to ensure reliable typing (as requested)
            AccessibilityNodeInfo inputNode = SpotifyNavigator.findEditableNode(service.getRootInActiveWindow());
            if (inputNode != null) {
                // Clear existing text first
                service.setText(inputNode, "");
                SystemClock.sleep(500);

                simulateTyping(service, inputNode, searchQuery);
                Log.i(TAG, "[SEARCH] Typed query: " + searchQuery);
                HumanBehaviorEngine.applyRandomDelay(2000, 3000); // Wait for suggestions to appear

                // NEW: Ensure we hit 'Search' on keyboard if needed or wait for results
                SystemClock.sleep(1000);

                // Apply category filter chip (This forces exit from 'Recent Searches')
                SpotifyNavigator.applySearchFilter(service, filter);
                HumanBehaviorEngine.applyRandomDelay(2000, 4000);

                // 3. Scroll and Fuzzy match the result
                AccessibilityNodeInfo result = SpotifyNavigator.scrollAndFuzzyMatch(service, searchQuery, matchType);
                if (result != null && SpotifyNavigator.performClick(result)) {
                    HumanBehaviorEngine.applyRandomDelay(3000, 5000);

                    // NEW: Integrated Follow Logic
                    boolean followArtist = payload.optJSONObject("action_params").optBoolean("follow_artist", false);
                    if (followArtist) {
                        callback.onStep(cmdId, devId, "FOLLOWING", "Following artist...");
                        SpotifyNavigator.clickFollowButton(service);
                        SystemClock.sleep(1500);
                    }

                    // 3. Trigger Playback (Skip if searching for a specific SONG, as the click above already started it)
                    if (!"SONG".equals(searchType)) {
                        if ("RADIO".equals(mode)) {
                            // Optimized: Use the 3-dots menu instead of searching for a playlist
                            if (!SpotifyNavigator.openArtistRadio(service)) {
                                // Fallback: If menu fails, try the main play button anyway
                                SpotifyNavigator.findAndClickMainPlay(service);
                            }
                        } else if ("THIS_IS".equals(mode)) {
                            // NEW: Browse the artist page to find the playlist (Human Behavior)
                            if (!SpotifyNavigator.findAndPlayThisIsPlaylist(service, artistName)) {
                                // Fallback: If browsing fails, just shuffle the catalog
                                SpotifyNavigator.findAndClickMainPlay(service);
                            }
                        } else {
                            // CATALOG mode: just hit the main shuffle button
                            SpotifyNavigator.findAndClickMainPlay(service);
                        }
                    }

                    // 4. Verification & Like
                    verifyPlayback(cmdId, devId, artistName, callback);

                    // Immediate Track Update for Frontend Sync
                    String initialTrack = SpotifyNavigator.getCurrentTrackInfo(service.getRootInActiveWindow());
                    if (initialTrack != null && !initialTrack.contains("Unknown")) {
                        boolean isLiked = SpotifyNavigator.isCurrentTrackLiked(service);
                        callback.onStep(cmdId, devId, "TRACK_UPDATE", initialTrack + "|isLiked=" + isLiked);
                        lastReportedTrack = initialTrack;
                    }

                    if (likeSong) {
                        Log.i(TAG, "[AUTO] Triggering automatic Like for current song...");
                        service.triggerLikeFlow = true;
                    }
                } else {
                    callback.onDone(cmdId, devId, "STEP_FAILED", "NO_RESULTS_FOUND", false, "", "SEARCH_MATCH_FAILED");
                }
            } else {
                callback.onDone(cmdId, devId, "STEP_FAILED", "NAVIGATION_FAILED", false, "", "INPUT_NOT_FOUND");
            }
        } else {
            callback.onDone(cmdId, devId, "STEP_FAILED", "NAVIGATION_FAILED", false, "", "SEARCH_FOCUS_FAILED");
        }
    }

    private static void verifyPlayback(String cmdId, String devId, String targetArtist, ResultCallback callback) {
        SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
        for (int i = 0; i < 5; i++) { // Poll every 2s for 10s
            SystemClock.sleep(2000);
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root == null)
                continue;

            // 1. Check for the Now Playing Bar ID from uiauto.dev
            List<AccessibilityNodeInfo> bar = root
                    .findAccessibilityNodeInfosByViewId(SpotifyNavigator.ID_NOW_PLAYING_BAR);
            String currentInfo = SpotifyNavigator.getCurrentTrackInfo(root);

            Log.i(TAG, "[VERIFY] Attempt " + (i + 1) + ": BarVisible=" + !bar.isEmpty() + ", Info=" + currentInfo);

            if (!bar.isEmpty() && currentInfo != null && !currentInfo.contains("Unknown")) {
                // SUCCESS: Bar is visible and we have track data
                boolean isLiked = SpotifyNavigator.isCurrentTrackLiked(service);
                callback.onDone(cmdId, devId, "SUCCESS", "Playing: " + currentInfo, true, currentInfo, isLiked ? "ALREADY_LIKED" : "NOT_LIKED");
                return;
            }
        }
        callback.onDone(cmdId, devId, "STEP_FAILED", "PLAYBACK_DID_NOT_START", false, "", "VERIFY_TIMEOUT");
    }

    private static LaunchResult launchSpotifyOnMain(Context context) {
        // SMART LAUNCH: Skip if already in foreground
        if (SpotifyNavigator.isSpotifyInForeground(context)) {
            Log.i(TAG, "[AUTO] Spotify already in foreground, skipping launch.");
            return LaunchResult.OK;
        }

        try {
            Intent intent = context.getPackageManager().getLaunchIntentForPackage(SPOTIFY_PACKAGE);
            if (intent == null)
                return LaunchResult.NOT_INSTALLED;

            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            Log.i(TAG, "[AUTO] Launched Spotify activity");
            return LaunchResult.OK;
        } catch (Exception e) {
            Log.e(TAG, "[AUTO] Launch failed: " + e.getMessage());
            return LaunchResult.FAILED;
        }
    }

    private static boolean findAndClickFirstResult(SpotifyAccessibilityService service, String query) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null)
            return false;

        // Common IDs for search result titles in Spotify
        String[] resultIds = {
                "com.spotify.music:id/title",
                "android:id/title",
                "com.spotify.music:id/list_item_title"
        };

        for (String id : resultIds) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
            for (AccessibilityNodeInfo node : nodes) {
                // Perform a human-like click on the first match
                if (node.isClickable() || (node.getParent() != null && node.getParent().isClickable())) {
                    boolean success = performSmartClick(node);
                    if (success) {
                        Log.i(TAG, "[SEARCH] Clicked result: " + (node.getText() != null ? node.getText() : "Unknown"));
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean performSmartClick(AccessibilityNodeInfo node) {
        if (node == null)
            return false;
        if (node.isClickable()) {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
        return performSmartClick(node.getParent());
    }

    private static void executeFollowArtist(String cmdId, String devId, JSONObject payload, ResultCallback callback) {
        SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
        if (service == null) {
            callback.onDone(cmdId, devId, "ERROR", "SERVICE_NOT_RUNNING", false, "", "SERVICE_MISSING");
            return;
        }

        String artistName = payload.optString("artist_name", payload.optString("search_query", ""));
        callback.onStep(cmdId, devId, "STEP_STARTED", "Starting Follow flow for " + artistName);

        // 1. Search and Navigate to Artist Page
        if (SpotifyNavigator.navigateToSearch(service)) {
            SystemClock.sleep(800);
            AccessibilityNodeInfo inputNode = SpotifyNavigator.findEditableNode(service.getRootInActiveWindow());
            if (inputNode != null) {
                service.setText(inputNode, "");
                SystemClock.sleep(500);
                simulateTyping(service, inputNode, artistName);
                callback.onStep(cmdId, devId, "SEARCHING", "Searching for " + artistName);
                SystemClock.sleep(2000); // Wait for results to refresh

                SpotifyNavigator.applySearchFilter(service, "Artists");
                HumanBehaviorEngine.applyRandomDelay(2000, 4000);

                AccessibilityNodeInfo result = SpotifyNavigator.scrollAndFuzzyMatch(service, artistName, "Artist");
                if (result != null && SpotifyNavigator.performClick(result)) {
                    callback.onStep(cmdId, devId, "ARTIST_PAGE", "Opening profile...");
                    HumanBehaviorEngine.applyRandomDelay(3000, 5000);

                    // 2. Click Follow
                    if (SpotifyNavigator.clickFollowButton(service)) {
                        SystemClock.sleep(2000);
                        // Verification
                        AccessibilityNodeInfo followBtn = SpotifyNavigator
                                .findFollowButton(service.getRootInActiveWindow());
                        if (followBtn != null && followBtn.getText() != null &&
                                followBtn.getText().toString().equalsIgnoreCase("Following")) {
                            callback.onDone(cmdId, devId, "SUCCESS", "Successfully followed " + artistName, true, "",
                                    "");
                        } else {
                            callback.onDone(cmdId, devId, "SUCCESS", "Follow clicked (Check manually)", true, "", "");
                        }
                    } else {
                        callback.onDone(cmdId, devId, "STEP_FAILED", "FOLLOW_BUTTON_NOT_FOUND", false, "",
                                "FOLLOW_BTN_MISSING");
                    }
                } else {
                    callback.onDone(cmdId, devId, "STEP_FAILED", "ARTIST_NOT_FOUND", false, "", "SEARCH_MATCH_FAILED");
                }
            }
        }
    }

    private static void executePlayFromPlaylist(String cmdId, String devId, JSONObject payload,
            ResultCallback callback) {
        SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
        if (service == null) {
            callback.onDone(cmdId, devId, "ERROR", "SERVICE_NOT_RUNNING", false, "", "SERVICE_MISSING");
            return;
        }

        String playlistName = payload.optString("playlist_name", payload.optString("search_query", ""));
        callback.onStep(cmdId, devId, "STEP_STARTED", "Starting Playlist flow for: " + playlistName);

        // CLEANUP: If Now Playing is covering the UI, swipe it down first
        if (SpotifyNavigator.isNowPlayingVisible(service)) {
            Log.i(TAG, "[CLEANUP] Now Playing detected. Collapsing...");
            SpotifyNavigator.swipeDown(service);
        }

        HumanBehaviorEngine.applyRandomDelay(2000, 4000);

        // 1. Navigation to Search
        if (!SpotifyNavigator.navigateToSearch(service)) {
            callback.onDone(cmdId, devId, "STEP_FAILED", "NAVIGATION_FAILED", false, "", "NAV_SEARCH_FAILED");
            return;
        }
        HumanBehaviorEngine.applyRandomDelay(1500, 3000);

        // 2. Typing Search Query
        if (SpotifyNavigator.focusSearchInput(service)) {
            AccessibilityNodeInfo inputNode = SpotifyNavigator.findEditableNode(service.getRootInActiveWindow());
            if (inputNode != null) {
                service.setText(inputNode, "");
                SystemClock.sleep(500);
                // Optimization: Append "Playlist" to force the correct category in results
                String searchQuery = playlistName;
                if (!searchQuery.toLowerCase().contains("playlist")) {
                    searchQuery = searchQuery + " Playlist";
                }
                simulateTyping(service, inputNode, searchQuery);
                Log.i(TAG, "[SEARCH] Typed Playlist Query: " + searchQuery);
                SystemClock.sleep(2000); // Wait for results to refresh

                // 3. Apply "Playlists" filter chip
                SpotifyNavigator.applySearchFilter(service, "Playlists");
                HumanBehaviorEngine.applyRandomDelay(2000, 4000);

                // 4. Scroll and Find the best match
                AccessibilityNodeInfo result = SpotifyNavigator.scrollAndFuzzyMatch(service, playlistName, "Playlist");
                if (result != null && SpotifyNavigator.performClick(result)) {
                    Log.i(TAG, "[AUTO] Opened playlist: " + playlistName);
                    HumanBehaviorEngine.applyRandomDelay(3000, 5000);

                    // 5. Initiate Playback using Pure Data Logic
                    if (SpotifyNavigator.findAndClickMainPlay(service)) {
                        Log.i(TAG, "[AUTO] Play clicked successfully");
                        verifyPlayback(cmdId, devId, playlistName, callback);
                    } else {
                        callback.onDone(cmdId, devId, "STEP_FAILED", "PLAY_BUTTON_NOT_FOUND", false, "",
                                "PLAY_BTN_MISSING");
                    }
                } else {
                    callback.onDone(cmdId, devId, "STEP_FAILED", "PLAYLIST_NOT_FOUND", false, "",
                            "SEARCH_MATCH_FAILED");
                }
            } else {
                callback.onDone(cmdId, devId, "STEP_FAILED", "INPUT_FIELD_NOT_FOUND", false, "", "INPUT_MISSING");
            }
        } else {
            callback.onDone(cmdId, devId, "STEP_FAILED", "SEARCH_FOCUS_FAILED", false, "", "FOCUS_FAILED");
        }
    }

    private static void executePlayFromAlbum(String cmdId, String devId, JSONObject payload, ResultCallback callback) {
        SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
        if (service == null) {
            callback.onDone(cmdId, devId, "ERROR", "SERVICE_NOT_RUNNING", false, "", "SERVICE_MISSING");
            return;
        }

        String albumName = payload.optString("album_name", payload.optString("search_query", ""));
        callback.onStep(cmdId, devId, "STEP_STARTED", "Starting Album flow for: " + albumName);

        // CLEANUP: If Now Playing is covering the UI, swipe it down first
        if (SpotifyNavigator.isNowPlayingVisible(service)) {
            Log.i(TAG, "[CLEANUP] Now Playing detected. Collapsing...");
            SpotifyNavigator.swipeDown(service);
        }

        HumanBehaviorEngine.applyRandomDelay(2000, 4000);

        // 1. Navigation to Search
        if (!SpotifyNavigator.navigateToSearch(service)) {
            callback.onDone(cmdId, devId, "STEP_FAILED", "NAVIGATION_FAILED", false, "", "NAV_SEARCH_FAILED");
            return;
        }
        HumanBehaviorEngine.applyRandomDelay(1500, 3000);

        // 2. Typing Search Query
        if (SpotifyNavigator.focusSearchInput(service)) {
            AccessibilityNodeInfo inputNode = SpotifyNavigator.findEditableNode(service.getRootInActiveWindow());
            if (inputNode != null) {
                service.setText(inputNode, "");
                SystemClock.sleep(500);
                // Optimization: Append "Album" to force the correct category in results
                String searchQuery = albumName;
                if (!searchQuery.toLowerCase().contains("album")) {
                    searchQuery = searchQuery + " Album";
                }
                simulateTyping(service, inputNode, searchQuery);
                Log.i(TAG, "[SEARCH] Typed Album Query: " + searchQuery);
                SystemClock.sleep(2000); // Wait for results to refresh

                // 3. Apply "Albums" filter chip
                SpotifyNavigator.applySearchFilter(service, "Albums");
                HumanBehaviorEngine.applyRandomDelay(2000, 4000);

                // 4. Scroll and Find the best match
                AccessibilityNodeInfo result = SpotifyNavigator.scrollAndFuzzyMatch(service, albumName, "Album");
                if (result != null && SpotifyNavigator.performClick(result)) {
                    Log.i(TAG, "[AUTO] Opened album: " + albumName);
                    HumanBehaviorEngine.applyRandomDelay(3000, 5000);

                    // 5. Initiate Playback
                    if (SpotifyNavigator.findAndClickMainPlay(service)) {
                        Log.i(TAG, "[AUTO] Play clicked on album page");
                        verifyPlayback(cmdId, devId, albumName, callback);
                    } else {
                        callback.onDone(cmdId, devId, "STEP_FAILED", "PLAY_BUTTON_NOT_FOUND", false, "",
                                "PLAY_BTN_MISSING");
                    }
                } else {
                    callback.onDone(cmdId, devId, "STEP_FAILED", "ALBUM_NOT_FOUND", false, "", "SEARCH_MATCH_FAILED");
                }
            } else {
                callback.onDone(cmdId, devId, "STEP_FAILED", "INPUT_FIELD_NOT_FOUND", false, "", "INPUT_MISSING");
            }
        } else {
            callback.onDone(cmdId, devId, "STEP_FAILED", "SEARCH_FOCUS_FAILED", false, "", "FOCUS_FAILED");
        }
    }

    private static volatile boolean isSessionPaused = false;
    private static volatile String pendingControlAction = null;

    public static void requestControlAction(String action) {
        pendingControlAction = action;
        Log.w(TAG, "[SESSION] Remote control request: " + action);
    }

    public static void executeSessionLoop(
            Context appContext,
            JSONObject payload,
            ResultCallback callback) {
        EXECUTOR.submit(() -> {
            String cmdId = payload.optString("command_id", "UNKNOWN");
            String devId = payload.optString("device_id", "UNKNOWN");
            long endTimeMs = payload.optLong("end_time_ms", 0);

            stopSessionRequested = false;
            isSessionPaused = false;
            pendingControlAction = null;
            callback.onStep(cmdId, devId, "SESSION_START", "Starting autonomous session loop");

            // ... (Initial Playback logic omitted for brevity, keeping same)
            // 1. Initial Playback Trigger
            String commandType = payload.optString("command_type", "SEARCH_AND_PLAY");
            ResultCallback initialCallback = new ResultCallback() {
                @Override public void onDone(String c, String d, String o, String t, boolean al, String ls, String rc) {}
                @Override public void onStep(String c, String d, String s, String m) {
                    callback.onStep(c, d, s, m);
                }
            };

            if ("PLAY_PLAYLIST".equals(commandType)) {
                executePlayFromPlaylist(cmdId, devId, payload, initialCallback);
            } else if ("PLAY_ALBUM".equals(commandType)) {
                executePlayFromAlbum(cmdId, devId, payload, initialCallback);
            } else {
                executePlayFromArtist(cmdId, devId, payload, initialCallback);
            }

            lastReportedTrack = "";
            long lastMonitorTime = 0;

            // Trigger an immediate track update to sync dashboard
            SpotifyAccessibilityService initialService = SpotifyAccessibilityService.getInstance();
            if (initialService != null) {
                String initialTrack = SpotifyNavigator.getCurrentTrackInfo(initialService.getRootInActiveWindow());
                if (initialTrack != null && !initialTrack.contains("Unknown")) {
                    boolean isLiked = SpotifyNavigator.isCurrentTrackLiked(initialService);
                    callback.onStep(cmdId, devId, "TRACK_UPDATE", initialTrack + "|isLiked=" + isLiked);
                    lastReportedTrack = initialTrack;
                }
            }

            // 2. Monitoring and Interrupt Loop
            while (!stopSessionRequested) {
                long now = System.currentTimeMillis();
                if (now >= endTimeMs) {
                    Log.i(TAG, "[SESSION] Target end time reached. Stopping session.");
                    break;
                }

                SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
                if (service != null) {
                    // Check for Remote Control Interrupts
                    if (pendingControlAction != null) {
                        String action = pendingControlAction;
                        pendingControlAction = null; 
                        Log.i(TAG, "[SESSION] Executing interrupt: " + action);
                        
                        if ("SKIP".equals(action)) {
                            SpotifyNavigator.skipTrack(service);
                            SystemClock.sleep(2500); // Wait for UI to transition
                            String newTrack = SpotifyNavigator.getCurrentTrackInfo(service.getRootInActiveWindow());
                            if (newTrack != null && !newTrack.contains("Unknown")) {
                                boolean isLiked = SpotifyNavigator.isCurrentTrackLiked(service);
                                callback.onStep(cmdId, devId, "TRACK_UPDATE", newTrack + "|LIKED=" + isLiked);
                                lastReportedTrack = newTrack;
                            }
                        } else if ("LIKE".equals(action)) {
                            String likeStatus = SpotifyNavigator.findAndClickLike(service);
                            callback.onStep(cmdId, devId, "LIKE_UPDATE", likeStatus);
                        } else if ("FOLLOW".equals(action)) {
                            String followStatus = SpotifyNavigator.clickFollowOnArtistPage(service);
                            callback.onStep(cmdId, devId, "FOLLOW_UPDATE", followStatus);
                        } else if ("ADD_TO_LIBRARY".equals(action)) {
                            SpotifyNavigator.clickAddToLibrary(service);
                        } else if ("PAUSE".equals(action)) {
                            isSessionPaused = true;
                            SpotifyNavigator.pauseTrack(service);
                            callback.onStep(cmdId, devId, "SESSION_PAUSED", "Session suspended by user");
                        } else if ("RESUME".equals(action)) {
                            isSessionPaused = false;
                            SpotifyNavigator.playTrack(service);
                            callback.onStep(cmdId, devId, "SESSION_RESUMED", "Session resumed");
                        }
                        SystemClock.sleep(1000); // Shorter wait for action to settle
                    }

                    // Only monitor/auto-recover if NOT paused and session still valid
                    if (!isSessionPaused && now - lastMonitorTime > 15000) {
                        String currentTrack = SpotifyNavigator.getCurrentTrackInfo(service.getRootInActiveWindow());
                        
                        if (currentTrack != null && !currentTrack.equals(lastReportedTrack) && !currentTrack.contains("Unknown")) {
                            boolean isLiked = SpotifyNavigator.isCurrentTrackLiked(service);
                            // New descriptive format: "Track Name|isLiked=true/false"
                            String statusMsg = currentTrack + "|isLiked=" + isLiked;
                            callback.onStep(cmdId, devId, "TRACK_UPDATE", statusMsg);
                            lastReportedTrack = currentTrack;
                        }

                        // Smart Recovery: Only if we have at least 10s left
                        if ((currentTrack == null || currentTrack.contains("Unknown")) && (endTimeMs - System.currentTimeMillis() > 10000)) {
                            Log.w(TAG, "[SESSION] Music appears to have stopped. Attempting to resume...");
                            if ("PLAY_PLAYLIST".equals(commandType)) {
                                executePlayFromPlaylist(cmdId, devId, payload, initialCallback);
                            } else if ("PLAY_ALBUM".equals(commandType)) {
                                executePlayFromAlbum(cmdId, devId, payload, initialCallback);
                            } else {
                                executePlayFromArtist(cmdId, devId, payload, initialCallback);
                            }
                        }
                        lastMonitorTime = System.currentTimeMillis();
                    }
                }
                
                // Fine-grained sleep to check endTimeMs frequently
                long timeToWait = Math.min(1000, endTimeMs - System.currentTimeMillis());
                if (timeToWait > 0) {
                    SystemClock.sleep(timeToWait);
                } else {
                    break;
                }
            }

            // 3. Final Cleanup: Ensure playback is paused
            SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
            if (service != null) {
                Log.i(TAG, "[SESSION] Final cleanup: Pausing playback.");
                SpotifyNavigator.pausePlayback(service);
            }

            String finalOutcome = stopSessionRequested ? "CANCELLED" : "COMPLETED";
            callback.onDone(cmdId, devId, finalOutcome, null, false, "", "");
            Log.i(TAG, "[SESSION] Loop finished. Outcome: " + finalOutcome);
        });
    }

    private static void logStep(String action, boolean success, String reasonCode) {
        Log.i(TAG, "[STEP] action=" + action + " success=" + success + " reason=" + reasonCode);
    }

    private static void executeCreatePlaylist(String cmdId, String devId, JSONObject payload, ResultCallback callback) {
        SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
        if (service == null) {
            callback.onDone(cmdId, devId, "ERROR", null, false, "", "SERVICE_MISSING");
            return;
        }

        String playlistName = payload.optString("playlist_name", payload.optString("search_query", "New Playlist"));
        callback.onStep(cmdId, devId, "STARTING", "Creating playlist: " + playlistName);

        // CLEANUP: If Now Playing is covering the UI, swipe it down first
        if (SpotifyNavigator.isNowPlayingVisible(service)) {
            Log.i(TAG, "[CLEANUP] Now Playing detected. Collapsing...");
            SpotifyNavigator.swipeDown(service);
        }

        // 0. Ensure Spotify is open
        if (!SpotifyNavigator.isSpotifyInForeground(service)) {
            Log.i(TAG, "[NAV] Spotify not in foreground. Launching...");
            SpotifyNavigator.launchSpotify(service);
            SystemClock.sleep(3000);
        }

        // 0b. SMART CHECK: If the "Playlist" option is ALREADY open, skip navigation!
        if (SpotifyNavigator.clickCreatePlaylistOption(service)) {
            Log.i(TAG, "[NAV] Playlist option already visible. Skipping navigation.");
        } else {
            // 1. Navigate to Library (Standard Path)
            if (!SpotifyNavigator.navigateToLibrary(service)) {
                callback.onDone(cmdId, devId, "FAILED", "Could not find Library tab", false, "", "NAV_LIB_FAILED");
                return;
            }
            SystemClock.sleep(1500);

            // 2. Click Create (+) Icon
            if (!SpotifyNavigator.clickCreatePlaylistIcon(service)) {
                callback.onDone(cmdId, devId, "FAILED", "Could not find '+' button in Library", false, "", "BTN_MISSING");
                return;
            }
            
            SystemClock.sleep(4000);

            // 3. Select "Playlist" option
            if (!SpotifyNavigator.clickCreatePlaylistOption(service)) {
                SystemClock.sleep(1500);
                if (!SpotifyNavigator.clickCreatePlaylistOption(service)) {
                    callback.onDone(cmdId, devId, "FAILED", "Could not find 'Playlist' option", false, "", "OPTION_MISSING");
                    return;
                }
            }
        }
        SystemClock.sleep(2500);

        // 4. Enter Name
        AccessibilityNodeInfo nameInput = SpotifyNavigator.findEditableNode(service.getRootInActiveWindow());
        if (nameInput != null) {
            simulateTyping(service, nameInput, playlistName);
            SystemClock.sleep(1000);
            
            // 5. Click "Create"
            if (SpotifyNavigator.findAndClickByTextRecursive(service.getRootInActiveWindow(), "Create", true)) {
                callback.onDone(cmdId, devId, "SUCCESS", "Created playlist: " + playlistName, false, "", "");
            } else {
                callback.onDone(cmdId, devId, "FAILED", "Create button not found", false, "", "BTN_CREATE_MISSING");
            }
        } else {
            callback.onDone(cmdId, devId, "FAILED", "Input field not found", false, "", "INPUT_MISSING");
        }
    }

    private static void executeAddPlaylistToLibrary(String cmdId, String devId, JSONObject payload, ResultCallback callback) {
        SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
        if (service == null) return;

        callback.onStep(cmdId, devId, "STARTING", "Adding current playlist to library...");
        if (SpotifyNavigator.clickAddToLibrary(service)) {
            callback.onDone(cmdId, devId, "SUCCESS", "Playlist added to library", false, "", "");
        } else {
            callback.onDone(cmdId, devId, "FAILED", "Add button not found", false, "", "BTN_ADD_MISSING");
        }
    }

    private static void simulateTyping(SpotifyAccessibilityService service, AccessibilityNodeInfo node, String text) {
        if (node == null || text == null) return;

        StringBuilder currentText = new StringBuilder();
        Random random = new Random();

        for (char c : text.toCharArray()) {
            currentText.append(c);
            
            // This Bundle sends the text built so far to the Android system
            Bundle arguments = new Bundle();
            arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, currentText.toString());
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments);

            // This creates the "Typing" delay (between 40ms and 120ms per letter)
            SystemClock.sleep(40 + random.nextInt(80)); 
        }
    }
}
