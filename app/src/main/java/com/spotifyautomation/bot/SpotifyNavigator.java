package com.spotifyautomation.bot;

import android.view.accessibility.AccessibilityNodeInfo;
import android.util.Log;
import android.util.DisplayMetrics;
import android.content.Context;
import android.content.Intent;
import android.app.ActivityManager;
import android.os.SystemClock;
import android.graphics.Path;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Handles detection of the current Spotify screen and provides methods to
 * navigate
 * between different parts of the app.
 */
public class SpotifyNavigator {
    private static final String TAG = "SpotifyBot";

    /**
     * Detects if the Now Playing screen is currently covering the UI.
     */
    public static boolean isNowPlayingVisible(AccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return false;
        
        // Check for multiple indicators of the full-screen player
        boolean hasCollapse = !root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/collapse_button").isEmpty();
        boolean hasNowPlayingPlay = !root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/nowplaying_elements_playpause_button").isEmpty();
        boolean hasProgressBar = !root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/progress_bar").isEmpty();
        
        return hasCollapse || (hasNowPlayingPlay && hasProgressBar);
    }

    /**
     * Logic to perform a physical swipe down gesture to collapse full-screen elements.
     */
    public static void swipeDown(AccessibilityService service) {
        DisplayMetrics displayMetrics = service.getResources().getDisplayMetrics();
        int height = displayMetrics.heightPixels;
        int width = displayMetrics.widthPixels;

        Path swipePath = new Path();
        // Start at 20% height (top) and move to 80% (bottom)
        swipePath.moveTo(width / 2f, height * 0.2f); 
        swipePath.lineTo(width / 2f, height * 0.8f); 

        GestureDescription.Builder builder = new GestureDescription.Builder();
        builder.addStroke(new GestureDescription.StrokeDescription(swipePath, 0, 400));
        
        Log.i(TAG, "[GESTURE] Dispatched swipe down from (" + (width/2) + "," + (int)(height*0.2) + ") to (" + (width/2) + "," + (int)(height*0.8) + ")");
        service.dispatchGesture(builder.build(), null, null);
        
        // Give the animation time to finish
        SystemClock.sleep(800); 
    }
    public static final String ID_HEART_BUTTON = "com.spotify.music:id/heart_button";
    public static final String ID_NPB_HEART_BUTTON = "com.spotify.music:id/now_playing_bar_heart_button";

    private static final String SPOTIFY_PACKAGE = "com.spotify.music";

    public static final String ID_SEARCH_TAB = "com.spotify.music:id/search_tab";
    public static final String ID_HOME_TAB = "com.spotify.music:id/home_tab";
    public static final String ID_SEARCH_INPUT_FIELD = "com.spotify.music:id/search_input_field";
    public static final String ID_BROWSE_SEARCH_BAR_CONTAINER = "com.spotify.music:id/browse_search_bar_container";
    public static final String ID_TRACK_TITLE = "com.spotify.music:id/track_info_view_title";
    public static final String ID_TRACK_ARTIST = "com.spotify.music:id/track_info_view_subtitle";
    public static final String ID_ROW_ROOT = "com.spotify.music:id/row_root";
    public static final String ID_TITLE = "com.spotify.music:id/title";
    public static final String ID_SUBTITLE = "com.spotify.music:id/subtitle";
    public static final String ID_MAIN_PLAY_BUTTON = "com.spotify.music:id/button_play_and_pause";
    public static final String ID_NOW_PLAYING_BAR = "com.spotify.music:id/now_playing_bar_layout";
    public static final String ID_MINI_PLAYER_TITLE = "com.spotify.music:id/title_text";
    public static final String ID_ALBUM_TITLE = "com.spotify.music:id/cwp_header_title";

    public enum Screen {
        UNKNOWN, HOME, SEARCH_MAIN, SEARCH_INPUT, ARTIST_PAGE, ALBUM_PAGE, NOW_PLAYING_FULL
    }

    public static Screen detectCurrentScreen(AccessibilityNodeInfo root) {
        if (root == null)
            return Screen.UNKNOWN;

        boolean hasSearchInput = !root.findAccessibilityNodeInfosByViewId(ID_SEARCH_INPUT_FIELD).isEmpty();

        // Use the smart finders for tabs
        AccessibilityNodeInfo searchTab = findSearchTab(root);
        AccessibilityNodeInfo homeTab = findHomeTab(root);

        // 1. Prioritize Search Input (if we see an EditText or the hint, we are typing)
        if (hasSearchInput || findEditableNode(root) != null
                || !root.findAccessibilityNodeInfosByText("What do you want to listen to?").isEmpty()) {
            // Only consider it the typing screen if we don't see the big categories list
            if (root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/browse_search_bar_container").isEmpty()
                    || hasSearchInput) {
                return Screen.SEARCH_INPUT;
            }
        }

        // 3. Search Main Page
        if (searchTab != null
                && (searchTab.isSelected() || !root.findAccessibilityNodeInfosByText("Search").isEmpty())) {
            return Screen.SEARCH_MAIN;
        }

        // 4. Now Playing Full Screen
        if (!root.findAccessibilityNodeInfosByViewId(ID_TRACK_TITLE).isEmpty() && searchTab == null) {
            return Screen.NOW_PLAYING_FULL;
        }

        // 5. Album Page
        if (!root.findAccessibilityNodeInfosByViewId(ID_ALBUM_TITLE).isEmpty()) {
            return Screen.ALBUM_PAGE;
        }

        // 6. Home Page
        if (homeTab != null && homeTab.isSelected()) {
            return Screen.HOME;
        }

        // 7. Check if we are in a 'Deep State' (Artist/Album profile)
        if (!root.findAccessibilityNodeInfosByViewId(ID_ALBUM_TITLE).isEmpty() || 
            !root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/artist_name").isEmpty()) {
            return Screen.UNKNOWN; // Will trigger back button in smartReset
        }

        return Screen.UNKNOWN;
    }

    public static boolean navigateToSearch(SpotifyAccessibilityService service) {
        if (service == null)
            return false;

        Log.i(TAG, "[NAV] --- Starting Smart Navigation ---");
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        
        // 1. Smart Launch: Check foreground status
        if (!isSpotifyInForeground(service)) {
            Log.i(TAG, "[NAV] Spotify not in foreground, launching...");
            Intent intent = service.getPackageManager().getLaunchIntentForPackage(SPOTIFY_PACKAGE);
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                service.startActivity(intent);
                SystemClock.sleep(3000); 
                root = service.getRootInActiveWindow();
            }
        }

        // 2. Smart Reset: If we are on a deep page, go back to main screen
        smartResetToMain(service);
        root = service.getRootInActiveWindow();

        // 3. Tab Navigation: FORCE Switch to Search Home
        Log.i(TAG, "[NAV] Force-clicking Search tab to ensure Global context.");
        clickSearchTab(service);
        SystemClock.sleep(1500); // Give it more time to load the search home
        root = service.getRootInActiveWindow();

        // 4. Clear existing query using "X" button
        clearSearchQuery(service);

        // 5. Final check/Focus
        if (detectCurrentScreen(service.getRootInActiveWindow()) != Screen.SEARCH_INPUT) {
            focusSearchInput(service);
        }

        return true;
    }

    public static void smartResetToMain(SpotifyAccessibilityService service) {
        for (int i = 0; i < 3; i++) {
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root == null) break;

            // If we see the bottom tabs, we are at a "Main" level
            if (findSearchTab(root) != null) {
                Log.i(TAG, "[NAV] Main navigation visible, reset complete.");
                return;
            }

            Log.i(TAG, "[NAV] Deep page detected, pressing BACK (Attempt " + (i+1) + ")");
            service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
            SystemClock.sleep(1000);
        }
    }

    public static void clearSearchQuery(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return;

        // The "X" button is inside the search bar container
        // content-desc="Clear search query" or "Cancel"
        AccessibilityNodeInfo clearBtn = findByContentDescription(root, "Clear search query");
        if (clearBtn == null) clearBtn = findByContentDescription(root, "Cancel");

        if (clearBtn != null) {
            Log.i(TAG, "[NAV] Found 'X' button, resetting search bar.");
            performClick(clearBtn);
            SystemClock.sleep(800);
        }
    }

    public static boolean isSpotifyInForeground(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningAppProcessInfo> processes = am.getRunningAppProcesses();
            if (processes != null && !processes.isEmpty()) {
                ActivityManager.RunningAppProcessInfo top = processes.get(0);
                if (top.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                    for (String pkg : top.pkgList) {
                        if (SPOTIFY_PACKAGE.equals(pkg)) {
                            return true;
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "[NAV] Error checking foreground status: " + e.getMessage());
        }
        return false;
    }

    /**
     * Launches Spotify without forcing any specific tab.
     */
    public static void launchSpotify(Context context) {
        Intent launchIntent = context.getPackageManager().getLaunchIntentForPackage(SPOTIFY_PACKAGE);
        if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(launchIntent);
        }
    }

    public static void forceStopSpotify(Context context) {
        try {
            Log.i(TAG, "[NAV] Force stopping Spotify...");
            Runtime.getRuntime().exec("am force-stop " + SPOTIFY_PACKAGE);
        } catch (Exception e) {
            Log.e(TAG, "[NAV] Could not force-stop Spotify: " + e.getMessage());
        }
    }

    public static boolean clickNodeByDesc(AccessibilityNodeInfo root, String desc) {
        AccessibilityNodeInfo node = findNodeByDescRecursive(root, desc);
        if (node != null) {
            AccessibilityNodeInfo clickable = node;
            // Walk up via getParent() until it finds a node where isClickable() == true
            while (clickable != null && !clickable.isClickable()) {
                clickable = clickable.getParent();
            }
            if (clickable != null) {
                Log.i(TAG, "[NAV] Precise click on: " + desc);
                return clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
        }
        return false;
    }

    private static AccessibilityNodeInfo findNodeByDescRecursive(AccessibilityNodeInfo node, String desc) {
        if (node == null)
            return null;
        if (desc.equals(String.valueOf(node.getContentDescription()))) {
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findNodeByDescRecursive(node.getChild(i), desc);
            if (found != null)
                return found;
        }
        return null;
    }

    private static void findAllTextNodes(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> results) {
        if (node == null)
            return;
        if (node.getText() != null || node.getContentDescription() != null) {
            results.add(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            findAllTextNodes(node.getChild(i), results);
        }
    }

    public static AccessibilityNodeInfo findNodeByIdAndChild(AccessibilityNodeInfo root, String parentId,
            String childClass, int childIndex) {
        if (root == null)
            return null;
        List<AccessibilityNodeInfo> parents = root.findAccessibilityNodeInfosByViewId(parentId);
        if (parents.isEmpty())
            return null;

        AccessibilityNodeInfo parent = parents.get(0);
        return findChildByClass(parent, childClass, childIndex);
    }

    private static AccessibilityNodeInfo findChildByClass(AccessibilityNodeInfo parent, String className,
            int targetIndex) {
        int count = 0;
        for (int i = 0; i < parent.getChildCount(); i++) {
            AccessibilityNodeInfo child = parent.getChild(i);
            if (child == null)
                continue;

            if (child.getClassName() != null && child.getClassName().toString().contains(className)) {
                if (count == targetIndex)
                    return child;
                count++;
            }
            // Optional: Recursive search within child
            AccessibilityNodeInfo found = findChildByClass(child, className, targetIndex - count);
            if (found != null)
                return found;
        }
        return null;
    }

    public static AccessibilityNodeInfo findFollowButton(AccessibilityNodeInfo root) {
        if (root == null)
            return null;

        // 1. High-Precision Target: Use the specific container identified in uiauto.dev
        List<AccessibilityNodeInfo> containers = root
                .findAccessibilityNodeInfosByViewId("com.spotify.music:id/compose_view_container");
        if (!containers.isEmpty()) {
            // Search for "Follow" or "Following" text inside this specific container
            String[] targets = { "follow", "following" };
            for (String target : targets) {
                List<AccessibilityNodeInfo> nodes = containers.get(0).findAccessibilityNodeInfosByText(target);
                for (AccessibilityNodeInfo node : nodes) {
                    if (node.isClickable() || (node.getParent() != null && node.getParent().isClickable())) {
                        Log.i(TAG, "[NAV] Found Follow button in targeted container: " + target);
                        return node;
                    }
                }
            }
        }

        // 2. Fallback: Search for nodes containing "Follow" globally (case-insensitive)
        String[] targets = { "follow", "following" };
        for (String target : targets) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(target);
            for (AccessibilityNodeInfo node : nodes) {
                if (node.getText() != null) {
                    String text = node.getText().toString().toLowerCase();
                    if (text.contains(target)) {
                        Log.i(TAG, "[NAV] Found Follow/Following text: " + text);
                        return node;
                    }
                }
                if (node.getContentDescription() != null) {
                    String desc = node.getContentDescription().toString().toLowerCase();
                    if (desc.contains(target)) {
                        Log.i(TAG, "[NAV] Found Follow/Following description: " + desc);
                        return node;
                    }
                }
            }
        }

        // 3. Fallback: Manual tree crawl
        return findNodeByTextRecursive(root, "follow");
    }

    private static AccessibilityNodeInfo findNodeByTextRecursive(AccessibilityNodeInfo node, String target) {
        if (node == null)
            return null;
        if (node.getText() != null && node.getText().toString().toLowerCase().contains(target.toLowerCase()))
            return node;
        if (node.getContentDescription() != null
                && node.getContentDescription().toString().toLowerCase().contains(target.toLowerCase()))
            return node;

        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findNodeByTextRecursive(node.getChild(i), target);
            if (found != null)
                return found;
        }
        return null;
    }

    public static boolean clickFollowButton(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        AccessibilityNodeInfo followBtn = findFollowButton(root);

        if (followBtn != null) {
            if (followBtn.getText() != null && followBtn.getText().toString().equalsIgnoreCase("Following")) {
                Log.i(TAG, "[NAV] Already following this artist.");
                return true; // Consider success
            }
            Log.i(TAG, "[NAV] Clicking Follow button...");
            return performClick(followBtn);
        }
        return false;
    }

    public static AccessibilityNodeInfo findScrollableNode(AccessibilityNodeInfo root) {
        if (root == null)
            return null;

        // 1. SHIELDING: Skip containers that should NEVER be scrolled
        if (root.getViewIdResourceName() != null) {
            String id = root.getViewIdResourceName();
            if (id.contains("navigation_bar") || id.contains("action_bar")) {
                return null;
            }
        }

        // 2. TARGETING: Only return actual content scrollables
        if (root.isScrollable() && root.getChildCount() > 0) {
            // Ensure it's not the top-level decor view or root frame
            if (root.getParent() != null) {
                return root;
            }
        }

        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo child = root.getChild(i);
            AccessibilityNodeInfo found = findScrollableNode(child);
            if (found != null)
                return found;
        }
        return null;
    }

    private static boolean waitForHomeScreen(SpotifyAccessibilityService service) {
        Log.i(TAG, "[NAV] Waiting for UI to stabilize...");
        for (int i = 0; i < 40; i++) { // Poll for 8 seconds
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root != null) {
                if (findHomeTab(root) != null || findSearchTab(root) != null) {
                    return true;
                }
            }
            SystemClock.sleep(200);
        }
        return false;
    }

    public static boolean clickSearchTab(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null)
            return false;
        AccessibilityNodeInfo tab = findSearchTab(root);
        if (tab != null) {
            Log.i(TAG, "[NAV] Clicking Search tab...");
            return performClick(tab);
        }
        return false;
    }

    public static boolean applySearchFilter(SpotifyAccessibilityService service, String filterName) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null)
            return false;

        // 1. Look for the "Content filters" container from uiauto.dev
        AccessibilityNodeInfo filterBar = findByContentDescription(root, "Content filters");
        if (filterBar != null) {
            List<AccessibilityNodeInfo> chips = filterBar.findAccessibilityNodeInfosByText(filterName);
            for (AccessibilityNodeInfo chip : chips) {
                if (chip.getText() != null && chip.getText().toString().equalsIgnoreCase(filterName)) {
                    Log.i(TAG, "[NAV] Applying filter chip: " + filterName);
                    return performClick(chip);
                }
            }
        }

        // 2. Fallback to global text search
        List<AccessibilityNodeInfo> filters = root.findAccessibilityNodeInfosByText(filterName);
        for (AccessibilityNodeInfo filter : filters) {
            if (filter.getText() != null && filter.getText().toString().equalsIgnoreCase(filterName)) {
                Log.i(TAG, "[NAV] Applying filter via fallback search: " + filterName);
                return performClick(filter);
            }
        }
        return false;
    }

    private static void clickHomeTab(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null)
            return;
        AccessibilityNodeInfo tab = findHomeTab(root);
        if (tab != null) {
            performClick(tab);
        }
    }

    private static AccessibilityNodeInfo findSearchTab(AccessibilityNodeInfo root) {
        if (root == null)
            return null;

        // SURGICAL: Search inside the navigation bar first
        List<AccessibilityNodeInfo> navBars = root
                .findAccessibilityNodeInfosByViewId("com.spotify.music:id/navigation_bar");
        if (!navBars.isEmpty()) {
            AccessibilityNodeInfo tab = findByContentDescription(navBars.get(0), "Search, Tab 2 of 4");
            if (tab != null)
                return tab;
        }

        // FALLBACK: Global precise description
        AccessibilityNodeInfo fallback = findByContentDescription(root, "Search, Tab 2 of 4");
        if (fallback != null)
            return fallback;

        // LEGACY: Old ID/Text fallback
        List<AccessibilityNodeInfo> byId = root.findAccessibilityNodeInfosByViewId(ID_SEARCH_TAB);
        if (!byId.isEmpty())
            return byId.get(0);
        return findByContentDescription(root, "Search");
    }

    private static AccessibilityNodeInfo findHomeTab(AccessibilityNodeInfo root) {
        if (root == null)
            return null;

        // SURGICAL: Search inside the navigation bar first
        List<AccessibilityNodeInfo> navBars = root
                .findAccessibilityNodeInfosByViewId("com.spotify.music:id/navigation_bar");
        if (!navBars.isEmpty()) {
            AccessibilityNodeInfo tab = findByContentDescription(navBars.get(0), "Home, Tab 1 of 4");
            if (tab != null)
                return tab;
        }

        // FALLBACK: Global precise description
        AccessibilityNodeInfo fallback = findByContentDescription(root, "Home, Tab 1 of 4");
        if (fallback != null)
            return fallback;

        List<AccessibilityNodeInfo> byId = root.findAccessibilityNodeInfosByViewId(ID_HOME_TAB);
        if (!byId.isEmpty())
            return byId.get(0);
        return findByContentDescription(root, "Home");
    }

    private static AccessibilityNodeInfo findByContentDescription(AccessibilityNodeInfo root, String text) {
        if (root == null)
            return null;
        // Strict match for "Tab X of Y" style strings to avoid false positives
        if (root.getContentDescription() != null) {
            String desc = root.getContentDescription().toString();
            if (desc.equalsIgnoreCase(text) || desc.toLowerCase().contains(text.toLowerCase())) {
                return root;
            }
        }
        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo found = findByContentDescription(root.getChild(i), text);
            if (found != null)
                return found;
        }
        return null;
    }

    public static boolean performClick(AccessibilityNodeInfo node) {
        if (node == null) return false;

        String nodeInfo = "ID=" + node.getViewIdResourceName() + ", Class=" + node.getClassName();

        // 1. ANCESTOR CLIMB: Climb up to 5 levels to find a clickable box
        AccessibilityNodeInfo current = node;
        int depth = 0;
        while (current != null && depth < 5) {
            if (current.isClickable()) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    Log.i(TAG, "[NAV] Clicked node (Depth " + depth + "): " + nodeInfo);
                    return true;
                }
            }
            current = current.getParent();
            depth++;
        }

        // 2. CHILD CLICK: If children are clickable, try them
        if (clickFirstClickableChild(node)) {
            Log.i(TAG, "[NAV] Successfully clicked child of: " + nodeInfo);
            return true;
        }

        Log.w(TAG, "[NAV] Failed to click node hierarchy: " + nodeInfo);
        return false;
    }

    private static boolean clickFirstClickableChild(AccessibilityNodeInfo node) {
        if (node == null)
            return false;
        if (node.isClickable() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (clickFirstClickableChild(node.getChild(i)))
                return true;
        }
        return false;
    }

    public static boolean focusSearchInput(SpotifyAccessibilityService service) {
        if (service == null)
            return false;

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
                    Log.i(TAG, "[NAV] Focused search input field. Waiting for transition...");
                    SystemClock.sleep(1200); // IMPORTANT: Wait for keyboard/input to stabilize
                    return true;
                }
            }
            SystemClock.sleep(500);
        }
        return false;
    }

    public static AccessibilityNodeInfo findEditableNode(AccessibilityNodeInfo root) {
        if (root == null)
            return null;
        // Search for any EditText (some might not have isEditable set correctly but
        // still work)
        if (root.getClassName() != null && root.getClassName().toString().contains("EditText")) {
            return root;
        }
        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo found = findEditableNode(root.getChild(i));
            if (found != null)
                return found;
        }
        return null;
    }

    private static AccessibilityNodeInfo findSearchInput(AccessibilityNodeInfo root) {
        // 1. Try Universal Editable Finder (Most Robust)
        AccessibilityNodeInfo editable = findEditableNode(root);
        if (editable != null) {
            Log.i(TAG, "[NAV] findSearchInput: Found editable field");
            return editable;
        }

        // 2. Fallback to IDs
        String[] ids = { ID_SEARCH_INPUT_FIELD, ID_BROWSE_SEARCH_BAR_CONTAINER };
        for (String id : ids) {
            List<AccessibilityNodeInfo> byId = root.findAccessibilityNodeInfosByViewId(id);
            if (!byId.isEmpty()) {
                Log.i(TAG, "[NAV] findSearchInput: Found by ID: " + id);
                return byId.get(0);
            }
        }

        // 3. Fallback to Content Description or Text
        AccessibilityNodeInfo fallback = findByContentDescription(root, "Search artists");
        if (fallback == null)
            fallback = findByContentDescription(root, "Search");
        if (fallback == null) {
            // New fallback: common hint text in Spotify
            List<AccessibilityNodeInfo> byHint = root
                    .findAccessibilityNodeInfosByText("What do you want to listen to?");
            if (!byHint.isEmpty())
                fallback = byHint.get(0);
        }

        if (fallback == null) {
            List<AccessibilityNodeInfo> byText = root.findAccessibilityNodeInfosByText("Search");
            for (AccessibilityNodeInfo node : byText) {
                // Ignore the big "Search" header (usually it's a huge TextView)
                if (node.getText() != null && node.getText().toString().equals("Search")) {
                    if (node.isClickable() || (node.getParent() != null && node.getParent().isClickable())) {
                        Log.i(TAG, "[NAV] findSearchInput: Found by text 'Search'");
                        return node;
                    }
                }
            }
        }

        return fallback;
    }

    public static AccessibilityNodeInfo findResultByType(AccessibilityNodeInfo root, String type) {
        if (root == null)
            return null;

        Log.i(TAG, "[NAV] Searching for result type: " + type);

        // 1. If searching for an Artist, look for the literal labels anywhere on screen
        if (type.equalsIgnoreCase("ARTIST")) {
            String[] labels = { "Artist", "Verified Artist", "ARTIST" };
            for (String label : labels) {
                List<AccessibilityNodeInfo> candidates = root.findAccessibilityNodeInfosByText(label);
                for (AccessibilityNodeInfo node : candidates) {
                    if (node.getText() != null && node.getText().toString().equalsIgnoreCase(label)) {
                        // Found the "Artist" label. The name is usually a sibling or in the same
                        // container.
                        // We want to click the TEXT of the Name, not the whole card.
                        AccessibilityNodeInfo parent = node.getParent();
                        if (parent != null) {
                            for (int j = 0; j < parent.getChildCount(); j++) {
                                AccessibilityNodeInfo child = parent.getChild(j);
                                if (child != null && child.getText() != null
                                        && !child.getText().toString().equalsIgnoreCase(label)) {
                                    Log.i(TAG, "[NAV] Found Artist Name text: " + child.getText()
                                            + ". Clicking it to OPEN profile.");
                                    return child; // Return the specific text node
                                }
                            }
                        }
                        return node; // Fallback to clicking the label itself
                    }
                }
            }
        }

        // 2. Fallback to Row-based scanning for Songs/Playlists
        List<AccessibilityNodeInfo> rows = root.findAccessibilityNodeInfosByViewId(ID_ROW_ROOT);
        if (rows.isEmpty()) {
            rows = root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/container"); // Alternative ID
        }

        for (AccessibilityNodeInfo row : rows) {
            List<AccessibilityNodeInfo> subtitles = row.findAccessibilityNodeInfosByViewId(ID_SUBTITLE);
            if (!subtitles.isEmpty() && subtitles.get(0).getText() != null) {
                String subText = subtitles.get(0).getText().toString().trim();

                if (type.equalsIgnoreCase("ARTIST")) {
                    if (subText.equalsIgnoreCase("Artist") || subText.equalsIgnoreCase("Verified Artist")) {
                        return row;
                    }
                } else if (type.equalsIgnoreCase("PLAYLIST") || type.equalsIgnoreCase("ALBUM")) {
                    if (subText.toLowerCase().contains("playlist") || subText.toLowerCase().contains("album"))
                        return row;
                } else {
                    // Default to first non-artist/non-playlist/non-album row for SONG
                    if (!subText.equalsIgnoreCase("Artist") &&
                            !subText.toLowerCase().contains("playlist") &&
                            !subText.toLowerCase().contains("album")) {
                        return row;
                    }
                }
            }
        }

        // 3. Final desperation: just return the first row if we're looking for a song
        if (type.equalsIgnoreCase("SONG") && !rows.isEmpty())
            return rows.get(0);

        return null;
    }

    public static boolean clickArtistMode(SpotifyAccessibilityService service, String mode, String artistName) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null)
            return false;

        switch (mode.toUpperCase()) {
            case "CATALOG":
                // Look for the main play/shuffle button (often
                // com.spotify.music:id/button_play_and_pause)
                List<AccessibilityNodeInfo> playBtns = root
                        .findAccessibilityNodeInfosByViewId("com.spotify.music:id/button_play_and_pause");
                if (!playBtns.isEmpty())
                    return performClick(playBtns.get(0));
                break;

            case "THIS_IS":
                return scrollAndFind(service, "This Is " + artistName);

            case "RADIO":
                // 1. Click 3 dots (More Options) using Neighbor Discovery
                // We find the stable Follow button first, then look for the Button next to it
                AccessibilityNodeInfo followBtn = findFollowButton(root);
                AccessibilityNodeInfo moreBtn = null;

                if (followBtn != null && followBtn.getParent() != null) {
                    AccessibilityNodeInfo parent = followBtn.getParent();
                    for (int i = 0; i < parent.getChildCount(); i++) {
                        AccessibilityNodeInfo child = parent.getChild(i);
                        if (child != null && "android.widget.Button".equals(String.valueOf(child.getClassName()))) {
                            String desc = String.valueOf(child.getContentDescription());
                            if (desc.toLowerCase().contains("more")) {
                                moreBtn = child;
                                break;
                            }
                        }
                    }
                }

                // Fallback to global search if neighbor search failed
                if (moreBtn == null)
                    moreBtn = findByContentDescription(root, "More options");

                if (moreBtn != null && performClick(moreBtn)) {
                    SystemClock.sleep(1200);
                    // 2. Find and Click "Go to artist radio" using the specific helper + threading
                    final CountDownLatch latch = new CountDownLatch(1);
                    final boolean[] success = { false };

                    new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                        try {
                            AccessibilityNodeInfo currentRoot = service.getRootInActiveWindow();
                            success[0] = clickNodeByDesc(currentRoot, "Go to artist radio");
                        } finally {
                            latch.countDown();
                        }
                    });

                    try {
                        latch.await(3, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Log.e(TAG, "Latch interrupted: " + e.getMessage());
                    }

                    if (success[0]) {
                        Log.i(TAG, "[NAV] Successfully clicked Go to artist radio");
                        SystemClock.sleep(2500);
                        // 3. Play the radio
                        findAndClickMainPlay(service);
                        return true;
                    } else {
                        Log.e(TAG, "[NAV] Failed to find 'Go to artist radio' safely in menu");
                    }
                }
                break;
        }
        return false;
    }

    private static boolean scrollAndFind(SpotifyAccessibilityService service, String targetText) {
        for (int i = 0; i < 5; i++) { // Max 5 scrolls
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            List<AccessibilityNodeInfo> target = root.findAccessibilityNodeInfosByText(targetText);
            if (!target.isEmpty()) {
                return performClick(target.get(0));
            }
            // Swipe down logic (Simplified for accessibility service)
            service.performGlobalAction(android.accessibilityservice.AccessibilityService.GESTURE_SWIPE_UP); // Needs
                                                                                                             // Gesture
                                                                                                             // support
                                                                                                             // or click
                                                                                                             // bottom
            SystemClock.sleep(1000);
        }
        return false;
    }

    public static boolean pausePlayback(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return false;

        // 1. Search for a button specifically labeled "Pause" (Most accurate)
        AccessibilityNodeInfo pauseBtn = findByContentDescription(root, "Pause");
        if (pauseBtn != null) {
            Log.i(TAG, "[NAV] Found button with 'Pause' description. Clicking...");
            return performClick(pauseBtn);
        }

        // 2. Fallback: Find the main play/pause button and check its state
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(ID_MAIN_PLAY_BUTTON);
        for (AccessibilityNodeInfo node : nodes) {
            String desc = node.getContentDescription() != null ? node.getContentDescription().toString().toLowerCase() : "";
            if (desc.contains("pause")) {
                Log.i(TAG, "[NAV] Found main button in Pause state. Clicking...");
                return performClick(node);
            }
        }
        
        Log.i(TAG, "[NAV] No active Pause button found. Music might already be stopped.");
        return false;
    }

    public static boolean findAndClickMainPlay(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null)
            return false;

        // 1. Try known Spotify Play Button IDs first (High Precision)
        String[] playIds = {
                ID_MAIN_PLAY_BUTTON,
                "com.spotify.music:id/play_button",
                "com.spotify.music:id/button_play",
                "com.spotify.music:id/compose_view" // Radio / New Layout Container
        };

        for (String id : playIds) {
            List<AccessibilityNodeInfo> playBtns = root.findAccessibilityNodeInfosByViewId(id);
            if (!playBtns.isEmpty()) {
                for (AccessibilityNodeInfo btn : playBtns) {
                    CharSequence descRaw = btn.getContentDescription();
                    String desc = (descRaw != null) ? descRaw.toString().toLowerCase() : "";

                    // SMART CHECK: If it says 'pause', it's already playing. Don't click!
                    if (desc.contains("pause")) {
                        Log.i(TAG, "[NAV] Playlist already playing (detected 'pause' state). Skipping click.");
                        return true; // Consider it a success
                    }

                    // Specific check for 'Play playlist' description on Radio pages
                    if (desc.equals("play playlist") || desc.contains("shuffle play")) {
                        Log.i(TAG, "[NAV] Found play trigger (" + desc + "). Clicking...");
                        return performClick(btn);
                    }

                    if (btn.isClickable() || (btn.getParent() != null && btn.getParent().isClickable())) {
                        Log.i(TAG, "[NAV] Found play button via ID (" + id + "). Clicking...");
                        return performClick(btn);
                    }
                }
            }
        }

        // 2. FALLBACK: Pure Data Discovery (No Coordinates)
        List<AccessibilityNodeInfo> allNodes = new java.util.ArrayList<>();
        findAllTextNodes(root, allNodes);

        // Prioritized target list
        String[] primaryTargets = { "play playlist", "shuffle play", "shuffle", "play" };
        String[] secondaryTargets = { "play artist", "play" };

        for (String target : primaryTargets) {
            for (AccessibilityNodeInfo node : allNodes) {
                String desc = node.getContentDescription() != null
                        ? node.getContentDescription().toString().toLowerCase()
                        : "";
                String text = node.getText() != null ? node.getText().toString().toLowerCase() : "";

                // RULE 1: EXCLUSION - Skip anything that is clearly a search/find tool
                if (desc.contains("find") || desc.contains("search") || text.contains("find")
                        || text.contains("search")) {
                    continue;
                }

                // RULE 2: STRICT MATCHING - Only click if it's a high-confidence match
                if (desc.equals(target) || text.equals(target)) {
                    Log.i(TAG, "[NAV] Found real Play button via strict data match: " + target);
                    return performClick(node);
                }
            }
        }

        // Final attempt with fuzzy matching but still excluding "find/search"
        for (AccessibilityNodeInfo node : allNodes) {
            String desc = node.getContentDescription() != null ? node.getContentDescription().toString().toLowerCase()
                    : "";
            if ((desc.contains("play") || desc.contains("shuffle")) &&
                    !desc.contains("find") && !desc.contains("search")) {
                Log.i(TAG, "[NAV] Found play button via fuzzy data match: " + desc);
                return performClick(node);
            }
        }

        return false;
    }

    public static boolean openArtistRadio(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null)
            return false;

        // 1. Find and click the "More Options" (3-dots) button
        String[] moreDesc = { "More options", "More options for Atif Aslam", "More" };
        AccessibilityNodeInfo moreBtn = null;
        for (String desc : moreDesc) {
            moreBtn = findByContentDescription(root, desc);
            if (moreBtn != null)
                break;
        }

        if (moreBtn != null && performClick(moreBtn)) {
            Log.i(TAG, "[NAV] Opened More Options menu. Searching for Radio...");
            SystemClock.sleep(1500); // Wait for menu

            // 2. High-Precision Search inside the Bottom Sheet container
            for (int i = 0; i < 3; i++) { // Try 3 times with small scrolls
                AccessibilityNodeInfo menuRoot = service.getRootInActiveWindow();
                if (menuRoot == null)
                    continue;

                // Targeted search by content description as shown in uiauto.dev
                AccessibilityNodeInfo radioItem = findByContentDescription(menuRoot, "Go to artist radio");
                if (radioItem == null) {
                    // Fallback to text search if content-desc is missing
                    List<AccessibilityNodeInfo> byText = menuRoot.findAccessibilityNodeInfosByText("artist radio");
                    if (!byText.isEmpty())
                        radioItem = byText.get(0);
                }

                if (radioItem != null) {
                    Log.i(TAG, "[NAV] Found Artist Radio item. Clicking...");
                    if (performClick(radioItem)) {
                        SystemClock.sleep(2500); // Wait for Radio Page to load
                        return findAndClickMainPlay(service); // Start playback on Radio page
                    }
                }

                // Scroll the menu container if it exists
                List<AccessibilityNodeInfo> containers = menuRoot
                        .findAccessibilityNodeInfosByViewId("com.spotify.music:id/content");
                if (!containers.isEmpty()) {
                    containers.get(0).performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
                    SystemClock.sleep(800);
                }
            }
        }
        return false;
    }

    public static boolean findAndPlayThisIsPlaylist(SpotifyAccessibilityService service, String artistName) {
        Log.i(TAG, "[NAV] Browsing Artist Page for Featured section: " + artistName);

        for (int i = 0; i < 6; i++) {
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root == null)
                continue;

            // 1. Try to find the playlist card using the uiauto.dev Subtitle ID
            List<AccessibilityNodeInfo> subtitles = root.findAccessibilityNodeInfosByViewId(ID_SUBTITLE);
            for (AccessibilityNodeInfo subtitle : subtitles) {
                if (subtitle.getText() != null) {
                    String text = subtitle.getText().toString();
                    if (text.contains("This is " + artistName) || text.contains("essential tracks")) {
                        Log.i(TAG, "[NAV] Found Featured playlist card. Targeting specifically...");

                        // Fix: Don't just click the parent blindly.
                        // Try to find a clickable child or use a targeted click.
                        if (subtitle.isClickable() && performClick(subtitle)) {
                            SystemClock.sleep(2500);
                            return findAndClickMainPlay(service);
                        }

                        AccessibilityNodeInfo parent = subtitle.getParent();
                        if (parent != null) {
                            // Ensure we click the card but NOT any search icons nearby
                            if (performClick(parent)) {
                                SystemClock.sleep(2500);
                                return findAndClickMainPlay(service);
                            }
                        }
                    }
                }
            }

            // 2. Scroll the specific scrollable container, not the root
            AccessibilityNodeInfo scrollable = findScrollableNode(root);
            if (scrollable != null) {
                Log.i(TAG, "[NAV] Scrolling container (" + (i + 1) + "/6)...");
                scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
                SystemClock.sleep(1200);
            } else {
                Log.w(TAG, "[NAV] No scrollable container found! Trying root fallback...");
                root.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
                SystemClock.sleep(1000);
            }
        }
        return false;
    }

    public static AccessibilityNodeInfo findBestFuzzyMatch(AccessibilityNodeInfo root, String target, String type) {
        List<AccessibilityNodeInfo> rows = root.findAccessibilityNodeInfosByViewId(ID_ROW_ROOT);
        if (rows.isEmpty())
            rows = root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/container");

        AccessibilityNodeInfo bestMatch = null;
        double bestScore = 0;

        for (AccessibilityNodeInfo row : rows) {
            // NEW: Direct Subtitle Matching (Priority 1)
            if (type != null) {
                List<AccessibilityNodeInfo> subs = row.findAccessibilityNodeInfosByViewId(ID_SUBTITLE);
                if (!subs.isEmpty() && subs.get(0).getText() != null) {
                    String subText = subs.get(0).getText().toString().toLowerCase();
                    if (subText.contains(type.toLowerCase())) {
                        Log.i(TAG, "[NAV] Direct Match found by category: " + type);
                        return row; // Immediately return the first row that matches the type!
                    }
                }
            }

            // Fallback: Fuzzy matching (Priority 2)
            List<AccessibilityNodeInfo> titles = row.findAccessibilityNodeInfosByViewId(ID_TITLE);
            if (!titles.isEmpty() && titles.get(0).getText() != null) {
                String title = titles.get(0).getText().toString();
                double score = calculateFuzzyScore(target.toLowerCase(), title.toLowerCase());
                if (score > bestScore && score > 0.6) { // 60% match threshold
                    bestScore = score;
                    bestMatch = row;
                }
            }
        }
        return bestMatch;
    }

    public static AccessibilityNodeInfo scrollAndFuzzyMatch(SpotifyAccessibilityService service, String target,
            String type) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null)
            return null;

        AccessibilityNodeInfo match = findBestFuzzyMatch(root, target, type);
        if (match != null) {
            Log.i(TAG, "[NAV] Found best match for " + target + " (Type: " + type + ") on first screen.");
            return match;
        }

        Log.w(TAG, "[NAV] No high-confidence match found on the first screen for: " + target);
        return null;
    }

    private static double calculateFuzzyScore(String s1, String s2) {
        if (s1.contains(s2) || s2.contains(s1))
            return 0.9;
        // Simple overlap score
        int matches = 0;
        String[] words = s1.split(" ");
        for (String word : words) {
            if (s2.contains(word))
                matches++;
        }
        return (double) matches / words.length;
    }

    public static String getCurrentTrackInfo(AccessibilityNodeInfo root) {
        if (root == null)
            return "Unknown Track";

        // 1. Try Mini-Player (Now Playing Bar)
        List<AccessibilityNodeInfo> miniPlayer = root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/now_playing_bar_layout");
        if (!miniPlayer.isEmpty()) {
            AccessibilityNodeInfo bar = miniPlayer.get(0);
            String title = findTextByIdRecursive(bar, "com.spotify.music:id/title");
            if (title == null) title = findTextByIdRecursive(bar, "com.spotify.music:id/track_name");
            
            String artist = findTextByIdRecursive(bar, "com.spotify.music:id/artist_name");
            if (artist == null) artist = findTextByIdRecursive(bar, "com.spotify.music:id/subtitle");

            if (title != null) {
                return (artist != null) ? title + " - " + artist : title;
            }
        }

        // 2. Fallback to Full-Player IDs
        String title = "Unknown";
        String artist = "";

        List<AccessibilityNodeInfo> titleNodes = root.findAccessibilityNodeInfosByViewId(ID_TRACK_TITLE);
        if (!titleNodes.isEmpty() && titleNodes.get(0).getText() != null) {
            title = titleNodes.get(0).getText().toString();
        }

        List<AccessibilityNodeInfo> artistNodes = root.findAccessibilityNodeInfosByViewId(ID_TRACK_ARTIST);
        if (!artistNodes.isEmpty() && artistNodes.get(0).getText() != null) {
            artist = artistNodes.get(0).getText().toString();
        }

        return artist.isEmpty() ? title : title + " - " + artist;
    }

    private static String findTextByIdRecursive(AccessibilityNodeInfo node, String id) {
        if (node == null) return null;
        List<AccessibilityNodeInfo> targets = node.findAccessibilityNodeInfosByViewId(id);
        if (!targets.isEmpty() && targets.get(0).getText() != null) {
            return targets.get(0).getText().toString();
        }
        return null;
    }

    private static void dismissPopups(AccessibilityNodeInfo root) {
        // Look for common "Not Now", "Close", or "Dismiss" buttons
        String[] dismissTexts = { "Not now", "Dismiss", "Close", "Maybe later" };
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

    /**
     * Pauses the current track. Works from Now Playing or Mini Player.
     */
    public static void pauseTrack(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return;
        
        // Use all known play/pause IDs (full player and mini player)
        String[] playbackIds = {
            "com.spotify.music:id/nowplaying_elements_playpause_button", // Full Player
            "com.spotify.music:id/button_play_and_pause",               // Mini Player
            "com.spotify.music:id/play_pause_button"                    // Alternate
        };

        for (String id : playbackIds) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
            if (!nodes.isEmpty()) {
                if (performClick(nodes.get(0))) {
                    Log.i(TAG, "[NAV] Toggled playback via ID: " + id);
                    return;
                }
            }
        }
        Log.w(TAG, "[NAV] Could not find any playback toggle button on screen");
    }

    /**
     * Resumes playback.
     */
    public static void playTrack(SpotifyAccessibilityService service) {
        pauseTrack(service); // Toggles the same button
    }

    /**
     * Ensures the full Now Playing screen is open.
     */
    public static boolean expandNowPlaying(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return false;

        if (detectCurrentScreen(root) == Screen.NOW_PLAYING_FULL) return true;

        Log.i(TAG, "[NAV] Attempting to expand player...");
        String[] triggers = {
            "com.spotify.music:id/now_playing_view_container", // Artist/Playlist trigger
            "com.spotify.music:id/encore_list_row_content_root", // User suggested ID
            "com.spotify.music:id/now_playing_bar_layout" // Standard mini player
        };

        for (String id : triggers) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
            if (!nodes.isEmpty()) {
                AccessibilityNodeInfo target = (id.contains("encore_list_row") && nodes.size() > 3) ? nodes.get(3) : nodes.get(0);
                if (performClick(target)) {
                    SystemClock.sleep(1000);
                    return true;
                }
            }
        }
        return false;
    }

    public static void skipTrack(SpotifyAccessibilityService service) {
        Log.i(TAG, "[NAV] Attempting to skip track via deep player navigation...");
        
        // 1. Ensure Player is expanded
        if (expandNowPlaying(service)) {
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root == null) return;

            // 2. Search for Next button in playback controls container
            List<AccessibilityNodeInfo> containers = root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/playback_controls_container");
            if (!containers.isEmpty()) {
                AccessibilityNodeInfo nextBtn = findByContentDescription(containers.get(0), "Next");
                if (nextBtn != null && performClick(nextBtn)) {
                    Log.i(TAG, "[NAV] Skipped track via container Next button");
                    return;
                }
            }

            // 3. Last fallback: Global search for Next button
            AccessibilityNodeInfo globalNext = findByContentDescription(root, "Next");
            if (globalNext != null && performClick(globalNext)) {
                Log.i(TAG, "[NAV] Skipped track via global Next button");
            }
        }
    }

    public static String findAndClickLike(SpotifyAccessibilityService service) {
        Log.i(TAG, "[NAV] Attempting to like current track...");
        
        // 1. Ensure Player is expanded for precision Like
        if (expandNowPlaying(service)) {
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root == null) return "FAILED";

            if (isCurrentTrackLiked(service)) {
                Log.i(TAG, "[NAV] Track already liked.");
                return "ALREADY_LIKED";
            }

            // 2. Targeted click inside feedback_buttons_container
            List<AccessibilityNodeInfo> containers = root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/feedback_buttons_container");
            if (!containers.isEmpty()) {
                // Check for "Add item" description first (user's precise path)
                AccessibilityNodeInfo heart = findByContentDescription(containers.get(0), "Add item");
                if (heart != null && performClick(heart)) {
                    Log.i(TAG, "[NAV] Clicked 'Add item' button inside container");
                    return "LIKED";
                }

                // Find heart/add button inside the container (fallback IDs)
                String[] likeIds = {"com.spotify.music:id/button_add", "com.spotify.music:id/button_heart", "com.spotify.music:id/heart_button"};
                for (String id : likeIds) {
                    List<AccessibilityNodeInfo> nodes = containers.get(0).findAccessibilityNodeInfosByViewId(id);
                    if (!nodes.isEmpty() && performClick(nodes.get(0))) {
                        Log.i(TAG, "[NAV] Clicked like button inside container: " + id);
                        return "LIKED";
                    }
                }
            }

            // 3. Fallback to global search
            String[] fallbackIds = {"com.spotify.music:id/button_add", "com.spotify.music:id/button_heart", "com.spotify.music:id/heart_button"};
            for (String id : fallbackIds) {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (!nodes.isEmpty() && performClick(nodes.get(0))) {
                    Log.i(TAG, "[NAV] Clicked like button via global fallback: " + id);
                    return "LIKED";
                }
            }
        }
        return "FAILED";
    }

    /**
     * Checks if the artist is already followed.
     */
    public static boolean isArtistFollowed(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return false;
        
        // Following buttons usually have text "FOLLOWING" or "Following"
        return findNodeByTextRecursive(root, "FOLLOWING") != null;
    }

    /**
     * Tries to click the Follow button. Collapses player first if needed.
     */
    public static String clickFollowOnArtistPage(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return "FAILED";

        // 1. Collapse player if we are in Now Playing (to see Artist page)
        if (detectCurrentScreen(root) == Screen.NOW_PLAYING_FULL) {
            Log.i(TAG, "[NAV] Collapsing player for Follow...");
            List<AccessibilityNodeInfo> headers = root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/player_overlay_header");
            if (!headers.isEmpty()) {
                // Try clicking the header itself or its first child
                if (!performClick(headers.get(0))) {
                    clickFirstClickableChild(headers.get(0));
                }
                SystemClock.sleep(1000);
                root = service.getRootInActiveWindow();
            }
        }

        if (isArtistFollowed(service)) {
            return "ALREADY_FOLLOWING";
        }

        if (findAndClickByTextRecursive(root, "FOLLOW", false)) {
            return "FOLLOWED";
        }
        return "FAILED";
    }

    public static boolean clickCreateTab(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return false;

        // More fuzzy search: look for any node containing "Create" in description/text
        AccessibilityNodeInfo tab = findNodeByTextRecursive(root, "Create");
        if (tab != null && performClick(tab)) {
            Log.i("SpotifyBot", "[NAV] Navigated via Create tab (Fuzzy)");
            return true;
        }
        return false;
    }

    /**
     * Navigates to the "Your Library" tab at the bottom.
     */
    public static boolean navigateToLibrary(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return false;
        
        // 1. Surgical Discovery: Search inside the navigation bar first
        List<AccessibilityNodeInfo> navBars = root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/navigation_bar");
        if (!navBars.isEmpty()) {
            // Find any child that has "Library" in content description
            AccessibilityNodeInfo tab = findNodeByTextRecursive(navBars.get(0), "Library");
            if (tab != null && performClick(tab)) {
                Log.i("SpotifyBot", "[NAV] Navigated to Library via precise nav bar container");
                return true;
            }
        }

        // 2. Fallback: Search globally for "Library"
        AccessibilityNodeInfo fallback = findNodeByTextRecursive(root, "Library");
        if (fallback != null && performClick(fallback)) {
            Log.i("SpotifyBot", "[NAV] Navigated to Library via global fallback");
            return true;
        }
        return false;
    }

    /**
     * Clicks the Create (+) icon in the Library screen.
     */
    public static boolean clickCreatePlaylistIcon(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return false;

        // Use the specific resource ID provided: com.spotify.music:id/button_create_container
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/button_create_container");
        if (!nodes.isEmpty() && performClick(nodes.get(0))) {
            Log.i("SpotifyBot", "[AUTO] Clicked Create Playlist container");
            return true;
        }
        return false;
    }

    public static boolean clickCreatePlaylistOption(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return false;
        
        // 1. Try specific descriptive text inside compose_view
        List<AccessibilityNodeInfo> composeViews = root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/compose_view");
        if (!composeViews.isEmpty()) {
            if (findAndClickByTextRecursive(composeViews.get(0), "Playlist", true)) {
                Log.i(TAG, "[NAV] Clicked 'Playlist' inside compose_view");
                return true;
            }
            if (findAndClickByTextRecursive(composeViews.get(0), "Create a playlist with songs or episodes", true)) {
                Log.i(TAG, "[NAV] Clicked descriptive text inside compose_view");
                return true;
            }
        }
        
        // 2. Global fallback
        if (findAndClickByTextRecursive(root, "Create a playlist with songs or episodes", true)) {
            Log.i(TAG, "[NAV] Clicked Create Playlist option via global descriptive text");
            return true;
        }
        
        return findAndClickByTextRecursive(root, "Playlist", true);
    }

    /**
     * Clicks the "Add playlist to Your Library" button.
     * Collapses the player if the Now Playing screen is blocking the view.
     */
    public static boolean clickAddToLibrary(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return false;

        // 1. If Now Playing is visible, collapse it using the reliable button click (used in Follow logic)
        if (isNowPlayingVisible(service)) {
            Log.i(TAG, "[NAV] Now Playing is visible, collapsing player before Add to Library...");
            
            boolean collapsed = false;
            // Try specific collapse button by ID
            List<AccessibilityNodeInfo> collapseBtns = root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/collapse_button");
            if (!collapseBtns.isEmpty() && performClick(collapseBtns.get(0))) {
                collapsed = true;
            } 
            
            // Try by description "Collapse"
            if (!collapsed) {
                AccessibilityNodeInfo collapseByDesc = findByContentDescription(root, "Collapse");
                if (collapseByDesc != null && performClick(collapseByDesc)) {
                    collapsed = true;
                }
            }

            // Fallback to header click (same as Follow logic)
            if (!collapsed) {
                List<AccessibilityNodeInfo> headers = root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/player_overlay_header");
                if (!headers.isEmpty()) {
                    if (!performClick(headers.get(0))) {
                        clickFirstClickableChild(headers.get(0));
                    }
                }
            }
            
            SystemClock.sleep(1000); // Wait for transition
            root = service.getRootInActiveWindow();
            if (root == null) return false;
        }

        // 2. Try global search by content description
        if (clickNodeByDesc(root, "Add playlist to Your Library")) {
            Log.i(TAG, "[NAV] Clicked Add to Library via description");
            return true;
        }

        // 3. Fallback: Search inside compose_view
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId("com.spotify.music:id/compose_view");
        for (AccessibilityNodeInfo node : nodes) {
            CharSequence desc = node.getContentDescription();
            if (desc != null && desc.toString().equalsIgnoreCase("Add playlist to Your Library")) {
                if (performClick(node)) {
                    Log.i(TAG, "[NAV] Clicked Add to Library inside compose_view");
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean isCurrentTrackLiked(SpotifyAccessibilityService service) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return false;

        String[] likeIds = {
            ID_HEART_BUTTON,
            ID_NPB_HEART_BUTTON,
            "com.spotify.music:id/button_add",
            "com.spotify.music:id/button_heart"
        };

        for (String id : likeIds) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
            if (nodes != null) {
                for (AccessibilityNodeInfo node : nodes) {
                    CharSequence desc = node.getContentDescription();
                    if (desc != null) {
                        String d = desc.toString().toLowerCase();
                        Log.d(TAG, "[LIKE_CHECK] ID=" + id + " DESC=" + d);
                        // Expanded keywords for "Liked" state (User confirmed "Item added")
                        if (d.contains("remove") || d.contains("liked") || d.contains("added") || 
                            d.contains("library") || d.contains("save") || d.contains("item")) {
                            Log.i(TAG, "[LIKE_MATCH] Found liked state with desc: " + d);
                            for (AccessibilityNodeInfo n : nodes) n.recycle();
                            return true;
                        }
                    }
                }
                for (AccessibilityNodeInfo n : nodes) n.recycle();
            }
        }

        // Final fallback: Look for ANY node that might be a heart button based on ID contains
        return checkFuzzyLikeState(root);
    }

    private static boolean checkFuzzyLikeState(AccessibilityNodeInfo root) {
        if (root == null) return false;
        
        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo child = root.getChild(i);
            if (child == null) continue;

            CharSequence desc = child.getContentDescription();
            if (desc != null) {
                String d = desc.toString().toLowerCase();
                // Extremely broad check for the "Liked" state
                if (d.contains("item added") || (d.contains("remove") && d.contains("liked"))) {
                    Log.i(TAG, "[LIKE_MATCH] Fuzzy matched via global desc: " + d);
                    return true;
                }
            }
            
            if (checkFuzzyLikeState(child)) return true;
        }
        return false;
    }

    public static boolean findAndClickByTextRecursive(AccessibilityNodeInfo node, String text, boolean exact) {
        if (node == null) return false;
        
        CharSequence contentDescription = node.getContentDescription();
        CharSequence nodeText = node.getText();
        
        boolean match = false;
        if (exact) {
            match = (contentDescription != null && text.equalsIgnoreCase(contentDescription.toString())) ||
                    (nodeText != null && text.equalsIgnoreCase(nodeText.toString()));
        } else {
            match = (contentDescription != null && contentDescription.toString().toUpperCase().contains(text.toUpperCase())) ||
                    (nodeText != null && nodeText.toString().toUpperCase().contains(text.toUpperCase()));
        }

        if (match) {
            if (performClick(node)) {
                Log.i(TAG, "[NAV] Clicked element with text: " + text);
                return true;
            }
        }

        for (int i = 0; i < node.getChildCount(); i++) {
            if (findAndClickByTextRecursive(node.getChild(i), text, exact)) return true;
        }
        return false;
    }
}
