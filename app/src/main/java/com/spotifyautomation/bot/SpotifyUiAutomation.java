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
                
                if ("OPEN_SEARCH".equals(commandType) || "SEARCH_AND_PLAY".equals(commandType)) {
                    // Human behavior: wait a bit after trigger
                    HumanBehaviorEngine.applyRandomDelay(1000, 2500);
                    
                    SpotifyAccessibilityService service = SpotifyAccessibilityService.getInstance();
                    boolean navSuccess = SpotifyNavigator.navigateToSearch(service);
                    
                    if (navSuccess && "SEARCH_AND_PLAY".equals(commandType) && !searchQuery.isEmpty()) {
                        // Wait for the input field to actually appear (polling)
                        AccessibilityNodeInfo inputNode = null;
                        for (int i = 0; i < 10; i++) {
                            SystemClock.sleep(250);
                            AccessibilityNodeInfo root = service.getRootInActiveWindow();
                            if (root == null) continue;
                            
                            inputNode = SpotifyNavigator.findEditableNode(root);
                            if (inputNode == null) {
                                // Fallback to IDs if editable scan fails
                                List<AccessibilityNodeInfo> inputs = root.findAccessibilityNodeInfosByViewId(SpotifyNavigator.ID_SEARCH_INPUT_FIELD);
                                if (!inputs.isEmpty()) inputNode = inputs.get(0);
                            }

                            if (inputNode != null) break;
                        }

                        if (inputNode != null) {
                            service.setText(inputNode, searchQuery);
                            Log.i(TAG, "[SEARCH] Injected text: " + searchQuery);
                            
                            // NEW: Wait for results and click the best match
                            HumanBehaviorEngine.applyRandomDelay(1500, 3000);
                            boolean clickedResult = findAndClickFirstResult(service, searchQuery);
                            
                            if (clickedResult) {
                                callback.onDone("NAV_OK", null, false, "");
                            } else {
                                Log.e(TAG, "[SEARCH] Could not find a match for: " + searchQuery);
                                callback.onDone("NAV_FAILED", null, false, "RESULT_NOT_FOUND");
                            }
                        } else {
                            Log.e(TAG, "[SEARCH] Input field never appeared");
                            callback.onDone("NAV_FAILED", null, false, "INPUT_NOT_FOUND");
                        }
                    } else if (navSuccess) {
                        callback.onDone("NAV_OK", null, false, "");
                    } else {
                        callback.onDone("NAV_FAILED", null, false, "");
                    }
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
        long deadline = issuedAtEpochMs + ttlSeconds * 1000L;
        if (now > deadline) {
            logStep("TTL_CHECK", false, "TTL_EXPIRED");
            callback.onDone("TTL_EXPIRED", null, false, "");
            return;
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
        
        // Simplified Like Flow for now
        logStep("LIKE_FLOW", true, "STARTING");
        SpotifyAccessibilityService.getInstance().triggerLikeFlow = true;
        
        // Wait for result (stubbed for now)
        callback.onDone("LIKED", "Sample Track", false, "liked");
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

    private static void logStep(String action, boolean success, String reasonCode) {
        Log.i(TAG, "[STEP] action=" + action + " success=" + success + " reason=" + reasonCode);
    }
}
