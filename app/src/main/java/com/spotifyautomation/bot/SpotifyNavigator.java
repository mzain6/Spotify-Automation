package com.spotifyautomation.bot;

import android.view.accessibility.AccessibilityNodeInfo;
import android.util.Log;
import android.content.Intent;
import android.os.SystemClock;
import java.util.List;

/**
 * Handles detection of the current Spotify screen and provides methods to navigate
 * between different parts of the app.
 */
public class SpotifyNavigator {
    private static final String TAG = "SpotifyBot";
    private static final String SPOTIFY_PACKAGE = "com.spotify.music";

    public static final String ID_SEARCH_TAB = "com.spotify.music:id/search_tab";
    public static final String ID_HOME_TAB = "com.spotify.music:id/home_tab";
    public static final String ID_SEARCH_INPUT_FIELD = "com.spotify.music:id/search_input_field";

    public enum Screen {
        UNKNOWN, HOME, SEARCH_MAIN, SEARCH_INPUT, ARTIST_PAGE, ALBUM_PAGE, NOW_PLAYING_FULL
    }

    public static Screen detectCurrentScreen(AccessibilityNodeInfo root) {
        if (root == null) return Screen.UNKNOWN;
        
        // 1. Are we ACTIVELY typing? (Editable box is found)
        if (findEditableNode(root) != null) return Screen.SEARCH_INPUT;
        
        // 2. Are we on the Search Page? (We see the search bar button or title)
        boolean hasSearchBar = !root.findAccessibilityNodeInfosByViewId(ID_SEARCH_INPUT_FIELD).isEmpty();
        boolean hasSearchTitle = !root.findAccessibilityNodeInfosByText("Search").isEmpty();
        if (hasSearchBar || hasSearchTitle) return Screen.SEARCH_MAIN;
        
        // 3. Home Page
        List<AccessibilityNodeInfo> homeTabs = root.findAccessibilityNodeInfosByViewId(ID_HOME_TAB);
        if (!homeTabs.isEmpty() && homeTabs.get(0).isSelected()) return Screen.HOME;
        
        return Screen.UNKNOWN;
    }

    public static boolean navigateToSearch(SpotifyAccessibilityService service) {
        if (service == null) return false;

        // 1. Force Launch Spotify to ensure it's in foreground
        try {
            Intent intent = service.getPackageManager().getLaunchIntentForPackage(SPOTIFY_PACKAGE);
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                service.startActivity(intent);
                Log.i(TAG, "[NAV] Triggered Spotify launch intent");
            }
        } catch (Exception e) {
            Log.e(TAG, "[NAV] Failed to launch Spotify: " + e.getMessage());
        }

        // 2. Wait and Poll for the Search button (up to 10 seconds)
        for (int i = 0; i < 20; i++) {
            SystemClock.sleep(500); // Wait 0.5s per poll
            
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root == null) continue;

            // Dismiss potential popups first
            dismissPopups(root);

            Screen current = detectCurrentScreen(root);
            if (current == Screen.SEARCH_INPUT) {
                Log.i(TAG, "[NAV] Search input already active. Backing out to reset...");
                service.performGlobalAction(SpotifyAccessibilityService.GLOBAL_ACTION_BACK);
                SystemClock.sleep(1200); 
                continue; 
            }

            if (current == Screen.SEARCH_MAIN) {
                Log.i(TAG, "[NAV] On Search page. Opening search box...");
                if (focusSearchInput(service)) return true;
            }

            // Try to find the search tab by multiple methods
            AccessibilityNodeInfo searchTab = findSearchTab(root);
            if (searchTab != null) {
                boolean clicked = performClick(searchTab);
                if (clicked) {
                    Log.i(TAG, "[NAV] Clicked Search tab successfully");
                    // Brief wait for screen transition
                    SystemClock.sleep(500);
                    return true;
                }
            }
        }

        Log.e(TAG, "[NAV] Navigation to Search timed out or failed");
        return false;
    }

    private static AccessibilityNodeInfo findSearchTab(AccessibilityNodeInfo root) {
        // Method A: By ID
        List<AccessibilityNodeInfo> byId = root.findAccessibilityNodeInfosByViewId(ID_SEARCH_TAB);
        if (!byId.isEmpty()) return byId.get(0);

        // Method B: By Content Description (Commonly "Search, tab")
        return findByContentDescription(root, "Search");
    }

    private static AccessibilityNodeInfo findByContentDescription(AccessibilityNodeInfo root, String text) {
        if (root == null) return null;
        if (root.getContentDescription() != null && root.getContentDescription().toString().toLowerCase().contains(text.toLowerCase())) {
            return root;
        }
        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo found = findByContentDescription(root.getChild(i), text);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean performClick(AccessibilityNodeInfo node) {
        if (node == null) return false;
        
        // Try clicking the node itself, then its parents up the chain
        AccessibilityNodeInfo current = node;
        while (current != null) {
            if (current.isClickable() && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }

    public static boolean focusSearchInput(SpotifyAccessibilityService service) {
        if (service == null) return false;
        
        for (int i = 0; i < 10; i++) {
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root == null) {
                SystemClock.sleep(200);
                continue;
            }

            // Look for the input field by ID or Content Description
            AccessibilityNodeInfo input = findSearchInput(root);
            if (input != null) {
                boolean clicked = performClick(input);
                if (clicked) {
                    Log.i(TAG, "[NAV] Focused search input field");
                    return true;
                }
            }
            SystemClock.sleep(300);
        }
        return false;
    }

    public static AccessibilityNodeInfo findEditableNode(AccessibilityNodeInfo root) {
        if (root == null) return null;
        // Search for any EditText or node with isEditable = true
        if (root.isEditable() && (root.getClassName() != null && root.getClassName().toString().contains("EditText"))) {
            return root;
        }
        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo found = findEditableNode(root.getChild(i));
            if (found != null) return found;
        }
        return null;
    }

    private static AccessibilityNodeInfo findSearchInput(AccessibilityNodeInfo root) {
        // 1. Try Universal Editable Finder (Most Robust)
        AccessibilityNodeInfo editable = findEditableNode(root);
        if (editable != null) return editable;

        // 2. Fallback to ID
        List<AccessibilityNodeInfo> byId = root.findAccessibilityNodeInfosByViewId(ID_SEARCH_INPUT_FIELD);
        if (!byId.isEmpty()) return byId.get(0);

        // 3. Fallback to Content Description
        return findByContentDescription(root, "Search artists");
    }

    private static void dismissPopups(AccessibilityNodeInfo root) {
        // Look for common "Not Now", "Close", or "Dismiss" buttons
        String[] dismissTexts = {"Not now", "Dismiss", "Close", "Maybe later"};
        for (String text : dismissTexts) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(text);
            for (AccessibilityNodeInfo node : nodes) {
                if (node.isClickable()) {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    Log.i(TAG, "[NAV] Dismissed popup using text: " + text);
                }
            }
        }
    }
}
