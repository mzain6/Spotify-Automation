package com.spotifyautomation.bot;

import android.util.Log;
import java.util.Random;

/**
 * Handles randomization of delays and interactions to simulate human behavior
 * and avoid automated detection.
 */
public class HumanBehaviorEngine {
    private static final String TAG = "SpotifyBot";
    private static final Random RANDOM = new Random();

    /**
     * Blocks the current thread for a random amount of time between min and max.
     */
    public static void applyRandomDelay(long minMs, long maxMs) {
        if (minMs >= maxMs) {
            applyDelay(minMs);
            return;
        }
        long delay = minMs + (long) (RANDOM.nextDouble() * (maxMs - minMs));
        Log.i(TAG, "[HUMAN] Applying random delay: " + delay + "ms");
        applyDelay(delay);
    }

    private static void applyDelay(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Generates a small random offset (e.g. for click coordinates).
     */
    public static int getOffset(int range) {
        return RANDOM.nextInt(range * 2 + 1) - range;
    }
}
