package com.spotifyautomation.bot;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

public class LikeFlowCoordinator {
    private static final String TAG = "SpotifyBot";
    private static final long RETRY_DELAY_MS = 2000L;

    public static void triggerLikeFlow(Context context, String reason) {
        SpotifyAccessibilityService.lastLikeResult = "pending";
        SpotifyAccessibilityService.lastLikeReason = "flow_started";
        SpotifyAccessibilityService.lastLikeResultTs = System.currentTimeMillis();
        
        Log.i(TAG, "[LIKE_FLOW_TRIGGER] reason=" + reason + " success=true ts=" + System.currentTimeMillis());
        
        openSpotify(context);
        
        long randomDelayMs = 2000 + (long)(Math.random() * 1001);
        Handler mainHandler = new Handler(Looper.getMainLooper());
        
        mainHandler.postDelayed(() -> {
            SpotifyAccessibilityService.triggerLikeFlow = true;
            Log.i(TAG, "[LIKE_FLOW_ARMED] reason=random_delay delay_ms=" + randomDelayMs);
        }, randomDelayMs);

        mainHandler.postDelayed(() -> {
            if ("pending".equals(SpotifyAccessibilityService.lastLikeResult)) {
                SpotifyAccessibilityService.triggerLikeFlow = true;
                Log.i(TAG, "[LIKE_FLOW_RETRY] reason=cold_start_retry");
            }
        }, randomDelayMs + RETRY_DELAY_MS);

        mainHandler.postDelayed(() -> {
            if (SpotifyAccessibilityService.triggerLikeFlow) {
                SpotifyAccessibilityService.triggerLikeFlow = false;
                Log.w(TAG, "[LIKE_FLOW_TIMEOUT] reason=no_action_in_15s");
            }
        }, 15000L);
    }

    private static void openSpotify(Context context) {
        try {
            Intent launchIntent = context.getPackageManager().getLaunchIntentForPackage("com.spotify.music");
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                context.startActivity(launchIntent);
                Log.i(TAG, "[OPEN_SPOTIFY] reason=launched_via_intent success=true");
                return;
            }

            Intent fallbackIntent = new Intent(Intent.ACTION_MAIN);
            fallbackIntent.setPackage("com.spotify.music");
            fallbackIntent.addCategory(Intent.CATEGORY_LAUNCHER);
            fallbackIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            fallbackIntent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            context.startActivity(fallbackIntent);
            Log.i(TAG, "[OPEN_SPOTIFY] reason=launched_via_fallback success=true");
        } catch (Exception e) {
            Log.e(TAG, "[OPEN_SPOTIFY] reason=exception message=" + e.getMessage());
        }
    }
}
