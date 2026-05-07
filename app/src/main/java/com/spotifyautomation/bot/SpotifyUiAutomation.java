package com.spotifyautomation.bot;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/**
 * Spotify like flow for WebSocket commands. All AccessibilityNodeInfo access happens on the main looper.
 */
public final class SpotifyUiAutomation {

    private static final String TAG = "SpotifyBot";
    private static final String TREE_TAG = "SpotifyBotTree";
    private static final String SPOTIFY_PACKAGE = "com.spotify.music";
    private static final String TRACK_TITLE_ID = "com.spotify.music:id/track_info_view_title";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    public interface ResultCallback {
        void onDone(String outcome, String trackName, boolean alreadyLiked, String likeState);
        void onStep(String type, String message);
    }

    private enum LaunchResult {
        OK, NOT_INSTALLED, FAILED
    }

    public static void runLikeDispatch(
            Context appContext,
            JSONObject payload,
            ResultCallback callback
    ) {
        EXECUTOR.submit(() -> {
            try {
                String commandType = payload.optString("command_type", "");
                String searchQuery = payload.optString("search_query", "");
                long issuedAtEpochMs = payload.optLong("issued_at_ms", 0); // Backend sends issued_at as string, but payload might have long
                // Wait, BackendSocketService parses it. Let's stick to consistent args.
                
                    if ("PLAY_ARTIST".equals(commandType) || "SEARCH_AND_PLAY".equals(commandType)) {
                        executePlayFromArtist(payload, callback);
                        return;
                    }
                    
                    if ("FOLLOW_ARTIST".equals(commandType)) {
                        executeFollowArtist(payload, callback);
                        return;
                    }

                    if ("PLAY_PLAYLIST".equals(commandType)) {
                        executePlayFromPlaylist(payload, callback);
                        return;
                    }

                    if ("PLAY_ALBUM".equals(commandType)) {
                        executePlayFromAlbum(payload, callback);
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
                                + firstError.getMessage()
                );
                SystemClock.sleep(1500L);
                try {
                    processCommand(appContext,  payload, callback);
                } catch (Throwable secondError) {
                    Log.e(
                            TAG,
                            "INTERNAL_ERROR after retry: "
                                    + secondError.getClass().getName()
                                    + " "
                                    + secondError.getMessage(),
                            secondError
                    );
                    callback.onDone("INTERNAL_ERROR", null, false, "");
                }
            }
        });
    }

    private static void processCommand(
            Context appContext,
            JSONObject payload,
            ResultCallback callback
    ) {
        long issuedAtEpochMs = payload.optLong("issued_at_ms", 0);
        int ttlSeconds = payload.optInt("ttl", 30);

        long now = System.currentTimeMillis();
        // Allow for 60 second default TTL if not specified, and handle missing timestamp gracefully
        if (issuedAtEpochMs > 0) {
            long deadline = issuedAtEpochMs + (ttlSeconds > 0 ? ttlSeconds : 60) * 1000L;
            if (now > deadline) {
                Log.w("SpotifyBot", "[TTL] Command expired. Issued: " + issuedAtEpochMs + ", Now: " + now);
                logStep("TTL_CHECK", false, "TTL_EXPIRED");
                callback.onDone("TTL_EXPIRED", null, false, "");
                return;
            }
        } else {
            Log.i("SpotifyBot", "[TTL] No timestamp found in payload, skipping safety check.");
        }

        if (!SpotifyAccessibilityService.isAccessibilityActive()) {
            logStep("ACCESSIBILITY_CHECK", false, "ACCESSIBILITY_SERVICE_OFF");
            callback.onDone("ACCESSIBILITY_SERVICE_OFF", null, false, "");
            return;
        }

        LaunchResult launchResult = launchSpotifyOnMain(appContext);
        if (launchResult == LaunchResult.NOT_INSTALLED) {
            logStep("SPOTIFY_LAUNCH", false, "SPOTIFY_NOT_INSTALLED");
            callback.onDone("SPOTIFY_NOT_INSTALLED", null, false, "");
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
            callback.onDone("LIKED", realTrack, false, "liked");
        } else {
            callback.onDone("SERVICE_ERROR", null, false, "");
        }
    }

    private static void executePlayFromArtist(JSONObject payload, ResultCallback callback) {
        SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
        String artistName = payload.optString("artist_name", payload.optString("search_query", ""));
        
        // FIX: Extract mode and search type from action_params
        JSONObject params = payload.optJSONObject("action_params");
        String mode = (params != null) ? params.optString("artist_mode", "CATALOG") : "CATALOG";
        String searchType = (params != null) ? params.optString("search_type", "ARTIST") : "ARTIST";
        boolean likeSong = (params != null) && params.optBoolean("like_song", false);
        
        callback.onStep("STEP_STARTED", "Starting " + searchType + " flow for " + artistName);
        HumanBehaviorEngine.applyRandomDelay(2000, 4000);

        // 1. Navigation to Search
        if (!SpotifyNavigator.navigateToSearch(service)) {
            callback.onDone("STEP_FAILED", "NAVIGATION_FAILED", false, "");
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
                
                service.setText(inputNode, searchQuery);
                Log.i(TAG, "[SEARCH] Injected query: " + searchQuery);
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
                        callback.onStep("FOLLOWING", "Following artist...");
                        SpotifyNavigator.clickFollowButton(service);
                        SystemClock.sleep(1500); 
                    }
                    
                    // 3. Trigger Playback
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
                    
                    // 4. Verification & Like
                    verifyPlayback(artistName, callback);
                    
                    if (likeSong) {
                        Log.i(TAG, "[AUTO] Triggering automatic Like for current song...");
                        service.triggerLikeFlow = true;
                    }
                } else {
                    callback.onDone("STEP_FAILED", "NO_RESULTS_FOUND", false, "");
                }
            } else {
                callback.onDone("STEP_FAILED", "NAVIGATION_FAILED", false, "INPUT_NOT_FOUND");
            }
        } else {
            callback.onDone("STEP_FAILED", "NAVIGATION_FAILED", false, "");
        }
    }

    private static void verifyPlayback(String targetArtist, ResultCallback callback) {
        SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
        for (int i = 0; i < 5; i++) { // Poll every 2s for 10s
            SystemClock.sleep(2000);
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root == null) continue;
            
            // 1. Check for the Now Playing Bar ID from uiauto.dev
            List<AccessibilityNodeInfo> bar = root.findAccessibilityNodeInfosByViewId(SpotifyNavigator.ID_NOW_PLAYING_BAR);
            String currentInfo = SpotifyNavigator.getCurrentTrackInfo(root);
            
            Log.i(TAG, "[VERIFY] Attempt " + (i+1) + ": BarVisible=" + !bar.isEmpty() + ", Info=" + currentInfo);
            
            if (!bar.isEmpty() && currentInfo != null && !currentInfo.contains("Unknown")) {
                // SUCCESS: Bar is visible and we have track data
                callback.onDone("SUCCESS", "Playing: " + currentInfo, true, currentInfo);
                return;
            }
        }
        callback.onDone("STEP_FAILED", "PLAYBACK_DID_NOT_START", false, "");
    }

    private static LaunchResult launchSpotifyOnMain(Context context) {
        Intent intent = context.getPackageManager().getLaunchIntentForPackage(SPOTIFY_PACKAGE);
        if (intent == null) return LaunchResult.NOT_INSTALLED;
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
        return LaunchResult.OK;
    }

    private static boolean findAndClickFirstResult(SpotifyAccessibilityService service, String query) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return false;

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
        if (node == null) return false;
        if (node.isClickable()) {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
        return performSmartClick(node.getParent());
    }

    private static void executeFollowArtist(JSONObject payload, ResultCallback callback) {
        SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
        if (service == null) {
            callback.onDone("ERROR", "SERVICE_NOT_RUNNING", false, "");
            return;
        }

        String artistName = payload.optString("artist_name", payload.optString("search_query", ""));
        callback.onStep("STEP_STARTED", "Starting Follow flow for " + artistName);
        
        // 1. Search and Navigate to Artist Page
        if (SpotifyNavigator.navigateToSearch(service)) {
            SystemClock.sleep(800);
            AccessibilityNodeInfo inputNode = SpotifyNavigator.findEditableNode(service.getRootInActiveWindow());
            if (inputNode != null) {
                service.setText(inputNode, ""); 
                SystemClock.sleep(500);
                service.setText(inputNode, artistName);
                callback.onStep("SEARCHING", "Searching for " + artistName);
                SystemClock.sleep(2000); // Wait for results to refresh
                
                SpotifyNavigator.applySearchFilter(service, "Artists");
                HumanBehaviorEngine.applyRandomDelay(2000, 4000);
                
                AccessibilityNodeInfo result = SpotifyNavigator.scrollAndFuzzyMatch(service, artistName, "Artist");
                if (result != null && SpotifyNavigator.performClick(result)) {
                    callback.onStep("ARTIST_PAGE", "Opening profile...");
                    HumanBehaviorEngine.applyRandomDelay(3000, 5000);
                    
                    // 2. Click Follow
                    if (SpotifyNavigator.clickFollowButton(service)) {
                        SystemClock.sleep(2000);
                        // Verification
                        AccessibilityNodeInfo followBtn = SpotifyNavigator.findFollowButton(service.getRootInActiveWindow());
                        if (followBtn != null && followBtn.getText() != null && 
                            followBtn.getText().toString().equalsIgnoreCase("Following")) {
                            callback.onDone("SUCCESS", "Successfully followed " + artistName, true, "");
                        } else {
                            callback.onDone("SUCCESS", "Follow clicked (Check manually)", true, "");
                        }
                    } else {
                        callback.onDone("STEP_FAILED", "FOLLOW_BUTTON_NOT_FOUND", false, "");
                    }
                } else {
                    callback.onDone("STEP_FAILED", "ARTIST_NOT_FOUND", false, "");
                }
            }
        }
    }

    private static void executePlayFromPlaylist(JSONObject payload, ResultCallback callback) {
        SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
        if (service == null) {
            callback.onDone("ERROR", "SERVICE_NOT_RUNNING", false, "");
            return;
        }

        String playlistName = payload.optString("playlist_name", payload.optString("search_query", ""));
        callback.onStep("STEP_STARTED", "Starting Playlist flow for: " + playlistName);
        HumanBehaviorEngine.applyRandomDelay(2000, 4000);

        // 1. Navigation to Search
        if (!SpotifyNavigator.navigateToSearch(service)) {
            callback.onDone("STEP_FAILED", "NAVIGATION_FAILED", false, "");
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
                service.setText(inputNode, searchQuery);
                Log.i(TAG, "[SEARCH] Optimized Playlist Query: " + searchQuery);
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
                        verifyPlayback(playlistName, callback);
                    } else {
                        callback.onDone("STEP_FAILED", "PLAY_BUTTON_NOT_FOUND", false, "");
                    }
                } else {
                    callback.onDone("STEP_FAILED", "PLAYLIST_NOT_FOUND", false, "");
                }
            } else {
                callback.onDone("STEP_FAILED", "INPUT_FIELD_NOT_FOUND", false, "");
            }
        } else {
            callback.onDone("STEP_FAILED", "SEARCH_FOCUS_FAILED", false, "");
        }
    }

    private static void executePlayFromAlbum(JSONObject payload, ResultCallback callback) {
        SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
        if (service == null) {
            callback.onDone("ERROR", "SERVICE_NOT_RUNNING", false, "");
            return;
        }

        String albumName = payload.optString("album_name", payload.optString("search_query", ""));
        callback.onStep("STEP_STARTED", "Starting Album flow for: " + albumName);
        HumanBehaviorEngine.applyRandomDelay(2000, 4000);

        // 1. Navigation to Search
        if (!SpotifyNavigator.navigateToSearch(service)) {
            callback.onDone("STEP_FAILED", "NAVIGATION_FAILED", false, "");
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
                service.setText(inputNode, searchQuery);
                Log.i(TAG, "[SEARCH] Optimized Album Query: " + searchQuery);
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
                        verifyPlayback(albumName, callback);
                    } else {
                        callback.onDone("STEP_FAILED", "PLAY_BUTTON_NOT_FOUND", false, "");
                    }
                } else {
                    callback.onDone("STEP_FAILED", "ALBUM_NOT_FOUND", false, "");
                }
            } else {
                callback.onDone("STEP_FAILED", "INPUT_FIELD_NOT_FOUND", false, "");
            }
        } else {
            callback.onDone("STEP_FAILED", "SEARCH_FOCUS_FAILED", false, "");
        }
    }

    private static void logStep(String action, boolean success, String reasonCode) {
        Log.i(TAG, "[STEP] action=" + action + " success=" + success + " reason=" + reasonCode);
    }
}
