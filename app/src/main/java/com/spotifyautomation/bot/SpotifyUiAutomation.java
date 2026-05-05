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
            long issuedAtEpochMs,
            int ttlSeconds,
            ResultCallback callback
    ) {
        EXECUTOR.submit(() -> {
            try {
                processCommand(appContext, issuedAtEpochMs, ttlSeconds, callback);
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
                    processCommand(appContext, issuedAtEpochMs, ttlSeconds, callback);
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
            long issuedAtEpochMs,
            int ttlSeconds,
            ResultCallback callback
    ) {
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
        if (launchResult != LaunchResult.OK) {
            callback.onDone("INTERNAL_ERROR", null, false, "");
            return;
        }

        AccessibilityNodeInfo firstRoot = captureRootForCommand();
        if (firstRoot == null && SpotifyAccessibilityService.spotifyInForeground) {
            logStep("UI_WAIT_EXTRA", true, "SLOW_DEVICE_RETRY");
            SystemClock.sleep(3000L);
            firstRoot = captureRenderedRootWithRetry();
        }
        if (firstRoot == null) {
            if (!SpotifyAccessibilityService.isAccessibilityActive()) {
                logStep("ACCESSIBILITY_CHECK", false, "ACCESSIBILITY_SERVICE_OFF");
                callback.onDone("ACCESSIBILITY_SERVICE_OFF", null, false, "");
            } else if (SpotifyAccessibilityService.spotifyInForeground) {
                callback.onDone("UI_TREE_EMPTY", null, false, "");
            } else {
                logStep("FOREGROUND_CHECK", false, "SPOTIFY_LAUNCH_TIMEOUT");
                callback.onDone("SPOTIFY_LAUNCH_TIMEOUT", null, false, "");
            }
            return;
        }

        LikeAttempt first = attemptLikeOnce(firstRoot);
        if (first.outcome == LikeOutcome.LIKED || first.outcome == LikeOutcome.ALREADY_LIKED) {
            emitFinal(callback, first);
            return;
        }
        if (first.outcome == LikeOutcome.UI_ELEMENT_NOT_FOUND) {
            callback.onDone("UI_ELEMENT_NOT_FOUND", null, false, "");
            return;
        }

        logStep("LIKE_RETRY", true, null);
        SystemClock.sleep(1000L);
        AccessibilityNodeInfo secondRoot = captureRootForCommand();
        if (secondRoot == null && SpotifyAccessibilityService.spotifyInForeground) {
            logStep("UI_WAIT_EXTRA", true, "SLOW_DEVICE_RETRY");
            SystemClock.sleep(3000L);
            secondRoot = captureRenderedRootWithRetry();
        }
        if (secondRoot == null) {
            if (!SpotifyAccessibilityService.isAccessibilityActive()) {
                logStep("ACCESSIBILITY_CHECK", false, "ACCESSIBILITY_SERVICE_OFF");
                callback.onDone("ACCESSIBILITY_SERVICE_OFF", null, false, "");
            } else if (SpotifyAccessibilityService.spotifyInForeground) {
                callback.onDone("UI_TREE_EMPTY", null, false, "");
            } else {
                logStep("FOREGROUND_CHECK", false, "SPOTIFY_LAUNCH_TIMEOUT");
                callback.onDone("SPOTIFY_LAUNCH_TIMEOUT", null, false, "");
            }
            return;
        }
        LikeAttempt second = attemptLikeOnce(secondRoot);
        emitFinal(callback, second);
    }

    private static AccessibilityNodeInfo captureRootForCommand() {
        if (waitForSpotifyForeground(10_000L, 500L)) {
            SystemClock.sleep(1500L);
        }
        return captureRenderedRootWithRetry();
    }

    private static void emitFinal(ResultCallback callback, LikeAttempt attempt) {
        if (attempt.outcome == LikeOutcome.LIKED) {
            logStep("LIKE", true, null);
            callback.onDone("LIKED", attempt.trackName, false, attempt.likeState);
        } else if (attempt.outcome == LikeOutcome.ALREADY_LIKED) {
            logStep("LIKE", true, "ALREADY_LIKED");
            callback.onDone("LIKED", attempt.trackName, true, attempt.likeState);
        } else if (attempt.outcome == LikeOutcome.UI_ELEMENT_NOT_FOUND) {
            callback.onDone("UI_ELEMENT_NOT_FOUND", null, false, "");
        } else {
            logStep("LIKE", false, "UNEXPECTED_STATE");
            callback.onDone("UNEXPECTED_STATE", attempt.trackName, false, attempt.likeState);
        }
    }

    private enum LikeOutcome {
        LIKED, ALREADY_LIKED, UI_ELEMENT_NOT_FOUND, UNEXPECTED_STATE
    }

    private enum LikeStateBeforeClick {
        ALREADY_LIKED, NOT_LIKED, UNKNOWN
    }

    private static final class LikeAttempt {
        final LikeOutcome outcome;
        final String trackName;
        final String likeState;

        private LikeAttempt(LikeOutcome outcome, String trackName, String likeState) {
            this.outcome = outcome;
            this.trackName = trackName != null ? trackName : "";
            this.likeState = likeState != null ? likeState : "";
        }
    }

    private static void logStep(String action, boolean success, String reasonCode) {
        String rc = reasonCode == null ? "" : (" " + reasonCode);
        Log.i(
                TAG,
                "[" + System.currentTimeMillis() + "] [" + action + "] ["
                        + (success ? "SUCCESS" : "FAILED") + "]" + rc
        );
    }

    private static void openSpotify(Context context) {
        try {
            Intent launchIntent = context.getPackageManager().getLaunchIntentForPackage(SPOTIFY_PACKAGE);
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                context.startActivity(launchIntent);
                return;
            }
            Intent fallbackIntent = new Intent(Intent.ACTION_MAIN);
            fallbackIntent.setPackage(SPOTIFY_PACKAGE);
            fallbackIntent.addCategory(Intent.CATEGORY_LAUNCHER);
            fallbackIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            fallbackIntent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            context.startActivity(fallbackIntent);
        } catch (Exception e) {
            Log.e(TAG, "[OPEN_SPOTIFY] failed=" + e.getMessage());
        }
    }

    private static LikeAttempt attemptLikeOnce(AccessibilityNodeInfo root) {
        dumpUiTree(root, 0);
        AccessibilityNodeInfo like = findLikeNodeByDescription(root);
        if (like == null) {
            logStep("FIND_LIKE", false, "UI_ELEMENT_NOT_FOUND");
            return new LikeAttempt(LikeOutcome.UI_ELEMENT_NOT_FOUND, "", "");
        }
        String initialDesc = normalizeDesc(like);
        Log.d(TAG, "Like button found: desc=" + initialDesc);
        Log.d(TAG, "Like button current state: " + initialDesc);

        LikeStateBeforeClick stateBeforeClick = detectLikeState(initialDesc);
        if (stateBeforeClick == LikeStateBeforeClick.ALREADY_LIKED) {
            return new LikeAttempt(LikeOutcome.ALREADY_LIKED, readTrackTitle(root), "already_liked");
        }
        if (stateBeforeClick == LikeStateBeforeClick.UNKNOWN) {
            return new LikeAttempt(LikeOutcome.UNEXPECTED_STATE, readTrackTitle(root), initialDesc);
        }

        boolean clicked = like.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        if (!clicked) {
            logStep("LIKE_CLICK", false, "UNEXPECTED_STATE");
            return new LikeAttempt(LikeOutcome.UNEXPECTED_STATE, readTrackTitle(root), initialDesc);
        }

        String updatedDesc = readCurrentLikeButtonDesc();
        if (!isAlreadyLikedDesc(updatedDesc)) {
            SystemClock.sleep(1000L);
            AccessibilityNodeInfo retryRoot = getRootOnMain();
            if (retryRoot != null) {
                AccessibilityNodeInfo retryLike = findLikeNodeByDescription(retryRoot);
                if (retryLike != null) {
                    retryLike.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                }
            }
            updatedDesc = readCurrentLikeButtonDesc();
        }
        if (!isAlreadyLikedDesc(updatedDesc)) {
            return new LikeAttempt(LikeOutcome.UNEXPECTED_STATE, readTrackTitle(root), updatedDesc);
        }

        logStep("LIKE_VERIFY", true, null);
        return new LikeAttempt(LikeOutcome.LIKED, readTrackTitle(getRootOnMain()), "liked");
    }

    private static String readCurrentLikeButtonDesc() {
        SystemClock.sleep(2000L);
        AccessibilityNodeInfo verifyRoot = getRootOnMain();
        if (verifyRoot == null) {
            Log.e(TAG, "Root is null after click wait");
            return null;
        }
        AccessibilityNodeInfo updatedNode = findLikeNodeByDescription(verifyRoot);
        if (updatedNode == null) {
            Log.w(TAG, "Button not found after click — assuming like succeeded");
            return "added";
        }
        String updatedDesc = normalizeDesc(updatedNode);
        Log.d(TAG, "Like state after click: desc=" + updatedDesc);
        return updatedDesc;
    }

    private static AccessibilityNodeInfo findLikeNodeByDescription(AccessibilityNodeInfo node) {
        if (node == null) {
            return null;
        }
        try {
            String classValue = node.getClassName() != null ? node.getClassName().toString() : "";
            String desc = normalizeDesc(node);
            if ("android.widget.ImageButton".equals(classValue)) {
                Log.d(TAG, "[IMG_BUTTON] desc=" + desc + " clickable=" + node.isClickable());
                if (node.isClickable() && isLikeKeyword(desc)) {
                    return node;
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo found = findLikeNodeByDescription(node.getChild(i));
                if (found != null) {
                    return found;
                }
            }
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "[TREE_WALK] recycled_or_null: " + t.getClass().getSimpleName());
            return null;
        }
    }

    private static AccessibilityNodeInfo getRootOnMain() {
        AtomicReference<AccessibilityNodeInfo> rootRef = new AtomicReference<>(null);
        CountDownLatch latch = new CountDownLatch(1);
        MAIN.post(() -> {
            try {
                SpotifyAccessibilityService svc = SpotifyAccessibilityService.sInstance;
                AccessibilityNodeInfo root = svc != null ? svc.getRootInActiveWindow() : null;
                rootRef.set(root);
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        return rootRef.get();
    }

    private static LaunchResult launchSpotifyOnMain(Context context) {
        AtomicReference<LaunchResult> resultRef = new AtomicReference<>(LaunchResult.FAILED);
        CountDownLatch latch = new CountDownLatch(1);
        MAIN.post(() -> {
            try {
                Intent launchIntent = context.getPackageManager().getLaunchIntentForPackage(SPOTIFY_PACKAGE);
                if (launchIntent == null) {
                    resultRef.set(LaunchResult.NOT_INSTALLED);
                    return;
                }
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                context.startActivity(launchIntent);
                resultRef.set(LaunchResult.OK);
            } catch (ActivityNotFoundException e) {
                resultRef.set(LaunchResult.NOT_INSTALLED);
            } catch (Exception e) {
                Log.e(TAG, "[OPEN_SPOTIFY] failed=" + e.getMessage(), e);
                resultRef.set(LaunchResult.FAILED);
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return LaunchResult.FAILED;
        }
        return resultRef.get();
    }

    private static boolean waitForSpotifyForeground(long timeoutMs, long intervalMs) {
        long end = SystemClock.uptimeMillis() + timeoutMs;
        while (SystemClock.uptimeMillis() < end) {
            if (SpotifyAccessibilityService.spotifyInForeground && SpotifyAccessibilityService.spotifyContentReady) {
                return true;
            }
            SystemClock.sleep(intervalMs);
        }
        return false;
    }

    private static AccessibilityNodeInfo captureRenderedRootWithRetry() {
        for (int attempt = 1; attempt <= 5; attempt++) {
            AccessibilityNodeInfo root = getRootOnMain();
            int childCount = root != null ? root.getChildCount() : 0;
            Log.d(TAG, "Tree capture attempt " + attempt + " childCount=" + childCount);
            if (root != null && childCount > 0) {
                SpotifyAccessibilityService.spotifyWindowRoot = root;
                return root;
            }
            SystemClock.sleep(1000L);
        }
        return null;
    }

    private static void dumpUiTree(AccessibilityNodeInfo node, int depth) {
        if (node == null) {
            return;
        }
        try {
            StringBuilder indent = new StringBuilder();
            for (int i = 0; i < depth; i++) {
                indent.append("  ");
            }
            Log.i(
                    TREE_TAG,
                    indent
                            + "class=" + node.getClassName()
                            + " desc=" + node.getContentDescription()
                            + " id=" + node.getViewIdResourceName()
                            + " clickable=" + node.isClickable()
                            + " enabled=" + node.isEnabled()
            );
            for (int i = 0; i < node.getChildCount(); i++) {
                dumpUiTree(node.getChild(i), depth + 1);
            }
        } catch (Throwable t) {
            Log.w(TREE_TAG, "[TREE_WALK_DUMP] skipped subtree: " + t.getClass().getSimpleName());
        }
    }

    private static boolean isLikedState(AccessibilityNodeInfo node) {
        return isLikedStateText(normalizeDesc(node));
    }

    private static boolean isLikedStateText(String desc) {
        String d = desc != null ? desc : "";
        return d.contains("added") || d.contains("saved") || d.contains("liked");
    }

    private static boolean isAlreadyLikedDesc(String desc) {
        String d = desc != null ? desc : "";
        return d.contains("item added") || d.contains("added");
    }

    private static LikeStateBeforeClick detectLikeState(String desc) {
        String d = desc != null ? desc : "";
        if (d.contains("item added") || d.contains("added")) {
            return LikeStateBeforeClick.ALREADY_LIKED;
        }
        if ((d.contains("add") || d.contains("like") || d.contains("save")) && !d.contains("added")) {
            return LikeStateBeforeClick.NOT_LIKED;
        }
        return LikeStateBeforeClick.UNKNOWN;
    }

    private static boolean isLikeKeyword(String desc) {
        String d = desc != null ? desc : "";
        return d.contains("added")
                || d.contains("add")
                || d.contains("like")
                || d.contains("library")
                || d.contains("save")
                || d.contains("heart");
    }

    private static String normalizeDesc(AccessibilityNodeInfo node) {
        if (node == null || node.getContentDescription() == null) {
            return "";
        }
        return node.getContentDescription().toString().toLowerCase(Locale.US);
    }

    private static String readTrackTitle(AccessibilityNodeInfo root) {
        if (root == null) {
            return "Unknown";
        }
        List<AccessibilityNodeInfo> titles = root.findAccessibilityNodeInfosByViewId(TRACK_TITLE_ID);
        if (titles != null && !titles.isEmpty() && titles.get(0).getText() != null) {
            return titles.get(0).getText().toString();
        }
        return "Unknown";
    }
}
