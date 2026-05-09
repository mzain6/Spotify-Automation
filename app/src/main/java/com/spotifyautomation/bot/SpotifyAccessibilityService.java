package com.spotifyautomation.bot;

import android.accessibilityservice.AccessibilityService;
import android.os.Handler;
import android.os.Looper;
import android.os.Bundle;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;

public class SpotifyAccessibilityService extends AccessibilityService {

    public static volatile SpotifyAccessibilityService sInstance;

    public static SpotifyAccessibilityService getInstance() {
        return sInstance;
    }

    /** Whether this accessibility service is currently bound (UI status dot). */
    public static boolean isAccessibilityActive() {
        return sInstance != null;
    }
    public static volatile boolean spotifyInForeground = false;
    public static volatile boolean spotifyContentReady = false;
    public static volatile AccessibilityNodeInfo spotifyWindowRoot = null;

    public AccessibilityNodeInfo getRootNode() {
        return getRootInActiveWindow();
    }

    public boolean setText(AccessibilityNodeInfo node, String text) {
        if (node == null) return false;
        Bundle arguments = new Bundle();
        arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments);
    }

    private static final String TAG = "SpotifyBot";
    private static final String SPOTIFY_PACKAGE = "com.spotify.music";
    private static final long VERIFY_DELAY_MS = 800L;
    private static final String LIKE_BUTTON_ID = "com.spotify.music:id/add_to_button";
    private static final String LIKE_BUTTON_DESC = "Add item";
    private static final String NOW_PLAYING_INDICATOR_ID = "com.spotify.music:id/nowplaying_elements_playpause_button";
    private static final String MINI_PLAYER_ID = "com.spotify.music:id/tracks_carousel_view";
    private static final String TRACK_TITLE_ID = "com.spotify.music:id/track_info_view_title";
    private static final long ACTION_COOLDOWN_MS = 1000L;

    public static volatile boolean triggerLikeFlow = false;
    public static volatile String lastLikeResult = "idle";
    public static volatile String lastLikeReason = "";
    public static volatile long lastLikeResultTs = 0L;
    private long lastActionTime = 0L;

    private enum SpotifyScreen { UNKNOWN, HOME, NOW_PLAYING, OTHER }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        Log.i(TAG, "[SERVICE] status=connected ts=" + System.currentTimeMillis());
    }

    @Override
    public void onDestroy() {
        if (sInstance == this) {
            sInstance = null;
        }
        spotifyInForeground = false;
        spotifyContentReady = false;
        spotifyWindowRoot = null;
        super.onDestroy();
    }

    /** Current track title from the Spotify now-playing UI (for WebSocket STEP_OK). */
    public static String captureCurrentTrackName() {
        SpotifyAccessibilityService svc = sInstance;
        if (svc == null) {
            return "";
        }
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) {
            return "";
        }
        List<AccessibilityNodeInfo> titles = root.findAccessibilityNodeInfosByViewId(TRACK_TITLE_ID);
        if (titles != null && !titles.isEmpty() && titles.get(0).getText() != null) {
            return titles.get(0).getText().toString();
        }
        return "";
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        Log.d(
                TAG,
                "[RAW_EVENT] pkg=" + (event != null ? event.getPackageName() : "null")
                        + " type=" + (event != null ? event.getEventType() : "null")
                        + " ts=" + System.currentTimeMillis()
        );

        if (event == null) {
            logEvent("EVENT_NULL", "event object was null", false);
            return;
        }

        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence pkg = event.getPackageName();
            Log.d(TAG, "Window changed: " + pkg);
            if (pkg != null && SPOTIFY_PACKAGE.contentEquals(pkg)) {
                spotifyInForeground = true;
                spotifyWindowRoot = getRootInActiveWindow();
            } else {
                spotifyInForeground = false;
                spotifyContentReady = false;
                spotifyWindowRoot = null;
            }
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            CharSequence pkg = event.getPackageName();
            if (pkg != null && SPOTIFY_PACKAGE.contentEquals(pkg)) {
                spotifyContentReady = true;
                spotifyWindowRoot = getRootInActiveWindow();
            }
        }

        CharSequence packageName = event.getPackageName();
        if (packageName == null || !SPOTIFY_PACKAGE.contentEquals(packageName)) {
            return;
        }

        long now = System.currentTimeMillis();
        if (now - lastActionTime < ACTION_COOLDOWN_MS) {
            Log.d(TAG, "[COOLDOWN] skipping event ts=" + now);
            return;
        }

        Log.d(
                TAG,
                "[DEBUG] event received pkg=com.spotify.music"
                        + " triggerLikeFlow=" + triggerLikeFlow
                        + " eventType=" + event.getEventType()
                        + " ts=" + System.currentTimeMillis()
        );

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            Log.e(
                    TAG,
                    "[DEBUG] root=NULL — cannot read UI tree. Event type="
                            + event.getEventType()
                            + " ts=" + System.currentTimeMillis()
            );
            return;
        } else {
            Log.d(
                    TAG,
                    "[DEBUG] root=OK childCount=" + root.getChildCount()
                            + " ts=" + System.currentTimeMillis()
            );
        }

        Log.d(TAG, "===== TREE DUMP START =====");
        dumpNodeTree(root, 0);
        Log.d(TAG, "===== TREE DUMP END =====");

        if (!triggerLikeFlow) {
            Log.d(TAG, "[FLOW_IDLE] reason=triggerLikeFlow is false");
            return;
        }
        SpotifyScreen screen = detectScreen(root);
        Log.d(TAG, "[SCREEN] detected=" + screen + " ts=" + System.currentTimeMillis());

        switch (screen) {
            case NOW_PLAYING:
                triggerLikeFlow = false;
                lastActionTime = System.currentTimeMillis();
                attemptLike(root);
                break;
            case HOME:
            case OTHER:
                lastActionTime = System.currentTimeMillis();
                navigateToNowPlaying(root);
                break;
            case UNKNOWN:
            default:
                Log.w(
                        TAG,
                        "[SCREEN] UNKNOWN — Spotify still rendering, waiting for next event ts="
                                + System.currentTimeMillis()
                );
                break;
        }
    }

    @Override
    public void onInterrupt() {
        logEvent("SERVICE_INTERRUPTED", "system interrupted accessibility service", false);
    }

    private SpotifyScreen detectScreen(AccessibilityNodeInfo root) {
        if (root == null) return SpotifyScreen.UNKNOWN;

        List<AccessibilityNodeInfo> playPause =
                root.findAccessibilityNodeInfosByViewId(NOW_PLAYING_INDICATOR_ID);
        if (playPause != null && !playPause.isEmpty()) {
            Log.d(TAG, "[SCREEN] detected=NOW_PLAYING");
            return SpotifyScreen.NOW_PLAYING;
        }

        List<AccessibilityNodeInfo> miniPlayer =
                root.findAccessibilityNodeInfosByViewId(MINI_PLAYER_ID);
        if (miniPlayer != null && !miniPlayer.isEmpty()) {
            Log.d(TAG, "[SCREEN] detected=HOME mini_player_found");
            return SpotifyScreen.HOME;
        }

        List<AccessibilityNodeInfo> trackTitle =
                root.findAccessibilityNodeInfosByViewId(TRACK_TITLE_ID);
        if (trackTitle != null && !trackTitle.isEmpty()) {
            Log.d(TAG, "[SCREEN] detected=NOW_PLAYING track_title_found");
            return SpotifyScreen.NOW_PLAYING;
        }

        Log.d(TAG, "[SCREEN] detected=UNKNOWN");
        return SpotifyScreen.UNKNOWN;
    }

    private void navigateToNowPlaying(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> miniPlayer =
                root.findAccessibilityNodeInfosByViewId(MINI_PLAYER_ID);

        if (miniPlayer == null || miniPlayer.isEmpty()) {
            miniPlayer = root.findAccessibilityNodeInfosByText("Currently playing track");
        }

        if (miniPlayer == null || miniPlayer.isEmpty()) {
            Log.e(TAG, "[NAV_FAIL] reason=mini_player_not_found");
            return;
        }

        boolean clicked = miniPlayer.get(0).performAction(AccessibilityNodeInfo.ACTION_CLICK);
        Log.i(TAG, "[NAV_CLICK] result=" + clicked + " ts=" + System.currentTimeMillis());
    }

    private AccessibilityNodeInfo findLikeButton(AccessibilityNodeInfo root) {
        if (root == null) return null;

        String[] ids = {
            SpotifyNavigator.ID_HEART_BUTTON,
            SpotifyNavigator.ID_NPB_HEART_BUTTON,
            "com.spotify.music:id/button_add",
            "com.spotify.music:id/button_heart",
            LIKE_BUTTON_ID
        };

        for (String id : ids) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
            if (nodes != null && !nodes.isEmpty()) {
                Log.d(TAG, "[LIKE_SEARCH] found by ID: " + id);
                return nodes.get(0);
            }
        }

        List<AccessibilityNodeInfo> byDesc = root.findAccessibilityNodeInfosByText(LIKE_BUTTON_DESC);
        if (byDesc != null && !byDesc.isEmpty()) {
            Log.d(TAG, "[LIKE_SEARCH] found by DESC: " + LIKE_BUTTON_DESC);
            return byDesc.get(0);
        }

        return null;
    }

    private void attemptLike(AccessibilityNodeInfo root) {
        Log.i(TAG, "[LIKE_START] ts=" + System.currentTimeMillis());
        AccessibilityNodeInfo likeBtn = findLikeButton(root);

        if (likeBtn == null) {
            Log.e(TAG, "[LIKE_FAIL] reason=button_not_found");
            updateLikeResult("failed", "button_not_found");
            triggerLikeFlow = false;
            return;
        }

        Log.d(
                TAG,
                "[LIKE_NODE]"
                        + " id=" + likeBtn.getViewIdResourceName()
                        + " desc=" + likeBtn.getContentDescription()
                        + " text=" + likeBtn.getText()
                        + " clickable=" + likeBtn.isClickable()
                        + " enabled=" + likeBtn.isEnabled()
        );

        if (SpotifyNavigator.isCurrentTrackLiked(this)) {
            Log.i(TAG, "[LIKE_SKIP] reason=already_liked (Navigator check) ts=" + System.currentTimeMillis());
            updateLikeResult("already_liked", "already_liked");
            triggerLikeFlow = false;
            return;
        }

        CharSequence descSeq = likeBtn.getContentDescription();
        String desc = descSeq != null ? descSeq.toString().toLowerCase() : "";
        
        CharSequence textSeq = likeBtn.getText();
        String text = textSeq != null ? textSeq.toString().toLowerCase() : "";

        boolean alreadyLiked = desc.contains("remove")
                || desc.contains("liked")
                || desc.contains("added")
                || text.contains("remove")
                || text.contains("liked")
                || text.contains("added");

        if (alreadyLiked) {
            Log.i(TAG, "[LIKE_SKIP] reason=already_liked (Description check) ts=" + System.currentTimeMillis());
            updateLikeResult("already_liked", "already_liked");
            triggerLikeFlow = false;
            return;
        }

        boolean clicked = likeBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        Log.i(TAG, "[LIKE_CLICK] result=" + clicked + " ts=" + System.currentTimeMillis());
        if (!clicked) {
            updateLikeResult("failed", "click_failed");
            triggerLikeFlow = false;
            return;
        }

        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            AccessibilityNodeInfo freshRoot = getRootInActiveWindow();
            if (freshRoot == null) {
                triggerLikeFlow = false;
                Log.e(TAG, "[LIKE_CONFIRM_FAIL] reason=root_null");
                updateLikeResult("failed", "confirm_root_null");
                return;
            }

            AccessibilityNodeInfo freshBtn = findLikeButton(freshRoot);
            if (freshBtn != null) {
                Log.i(
                        TAG,
                        "[LIKE_CONFIRM]"
                                + " desc=" + freshBtn.getContentDescription()
                                + " ts=" + System.currentTimeMillis()
                );
            } else {
                Log.w(
                        TAG,
                        "[LIKE_CONFIRM] button gone after click"
                                + " — may have opened a menu ts=" + System.currentTimeMillis()
                );
            }
            updateLikeResult("liked", "click_success");
            triggerLikeFlow = false;
        }, VERIFY_DELAY_MS);
    }

    private static void updateLikeResult(String result, String reason) {
        lastLikeResult = result;
        lastLikeReason = reason;
        lastLikeResultTs = System.currentTimeMillis();
    }

    private void dumpNodeTree(AccessibilityNodeInfo node, int depth) {
        if (node == null) {
            return;
        }

        StringBuilder pad = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            pad.append("  ");
        }

        Log.d(
                TAG,
                pad + "CLASS=" + node.getClassName()
                        + " | ID=" + node.getViewIdResourceName()
                        + " | TEXT=" + node.getText()
                        + " | DESC=" + node.getContentDescription()
                        + " | CLICKABLE=" + node.isClickable()
                        + " | ENABLED=" + node.isEnabled()
                        + " | VISIBLE=" + node.isVisibleToUser()
        );

        for (int i = 0; i < node.getChildCount(); i++) {
            dumpNodeTree(node.getChild(i), depth + 1);
        }
    }

    private void logEvent(String eventName, String reason, boolean success) {
        Log.i(
                TAG,
                "[" + eventName + "] reason=" + reason
                        + " success=" + success
                        + " ts=" + System.currentTimeMillis()
        );
    }
}
