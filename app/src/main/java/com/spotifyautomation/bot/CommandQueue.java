package com.spotifyautomation.bot;

import org.json.JSONObject;
import java.util.LinkedList;
import java.util.Queue;

/**
 * Thread-safe FIFO queue for Spotify automation commands.
 * Ensures that commands are processed one-by-one to prevent UI automation collisions.
 */
public class CommandQueue {
    private final Queue<JSONObject> queue = new LinkedList<>();
    private boolean processing = false;

    public synchronized void add(JSONObject command) {
        queue.add(command);
    }

    public synchronized JSONObject next() {
        if (processing || queue.isEmpty()) {
            return null;
        }
        processing = true;
        return queue.poll();
    }

    public synchronized void completed() {
        processing = false;
    }

    public synchronized void clear() {
        queue.clear();
        processing = false;
    }

    public synchronized int size() {
        return queue.size();
    }

    public synchronized boolean isProcessing() {
        return processing;
    }
}
