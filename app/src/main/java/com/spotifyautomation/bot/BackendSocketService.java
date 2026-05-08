package com.spotifyautomation.bot;

import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

public class BackendSocketService extends Service {
    private static final String TAG = "SpotifyBot";

    public enum ConnectionStatus {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        RECONNECTING,
        INVALID_SECRET,
        BIND_FAILED
    }

    private static volatile ConnectionStatus connectionStatus = ConnectionStatus.DISCONNECTED;

    public static ConnectionStatus getConnectionStatus() {
        return connectionStatus;
    }

    private static void setConnectionStatus(ConnectionStatus status) {
        connectionStatus = status;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final OkHttpClient client = new OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build();

    private WebSocket webSocket = null;
    private final AtomicBoolean destroyed = new AtomicBoolean(false);
    private long reconnectDelayMs = 1000L;
    private static final long MAX_RECONNECT_DELAY_MS = 30000L;
    private final AtomicBoolean helloAcked = new AtomicBoolean(false);

    private final Runnable reconnectRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed.get()) return;
            // Exponential backoff logic
            connectSocketInternal();
            reconnectDelayMs = Math.min(reconnectDelayMs * 2, MAX_RECONNECT_DELAY_MS);
        }
    };

    private final CommandQueue commandQueue = new CommandQueue();
    private final Handler heartbeatHandler = new Handler(Looper.getMainLooper());
    private final Runnable heartbeatRunnable = new Runnable() {
        @Override
        public void run() {
            if (webSocket != null && helloAcked.get()) {
                try {
                    webSocket.send(new JSONObject().put("type", "HEARTBEAT").toString());
                } catch (Exception ignored) {}
            }
            heartbeatHandler.postDelayed(this, 30000L);
        }
    };

    private String apkInstanceId;
    private String androidId;

    @Override
    public void onCreate() {
        super.onCreate();
        apkInstanceId = getOrCreateApkInstanceId();
        androidId = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
        if (androidId == null) androidId = "";
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        destroyed.set(false);
        reconnectDelayMs = 1000L;
        mainHandler.removeCallbacks(reconnectRunnable);
        
        if (helloAcked.get() && webSocket != null) {
            Log.i(TAG, "[WS] onStartCommand skipped; already connected");
            return START_STICKY;
        }
        
        connectSocketInternal();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        destroyed.set(true);
        mainHandler.removeCallbacks(reconnectRunnable);
        if (webSocket != null) {
            webSocket.close(1000, "service_destroyed");
            webSocket = null;
        }
        setConnectionStatus(ConnectionStatus.DISCONNECTED);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void scheduleReconnect(String reason) {
        if (destroyed.get()) return;
        mainHandler.removeCallbacks(reconnectRunnable);
        long delay = (long) (reconnectDelayMs * (0.8 + Math.random() * 0.4));
        delay = Math.max(delay, 200L);
        Log.w(TAG, "[WS_RECONNECT] reason=" + reason + " delay_ms=" + delay);
        mainHandler.postDelayed(reconnectRunnable, delay);
    }

    private void connectSocketInternal() {
        if (destroyed.get()) return;
        if (helloAcked.get() && webSocket != null) return;

        if (webSocket != null) {
            webSocket.close(1000, "client_reconnect");
            webSocket = null;
        }

        String host = BuildConfig.BACKEND_WS_HOST;
        int port = BuildConfig.BACKEND_WS_PORT;
        String secret = BuildConfig.DEVICE_SHARED_SECRET;

        if (host == null || host.isEmpty()) {
            Log.e(TAG, "[" + System.currentTimeMillis() + "] [WS_CONNECT] [FAILED] reason_code=CONFIG_MISSING");
            setConnectionStatus(ConnectionStatus.DISCONNECTED);
            scheduleReconnect("config_missing");
            return;
        }

        setConnectionStatus(ConnectionStatus.CONNECTING);
        String apkInstanceId = getOrCreateApkInstanceId();

        try {
            String encodedId = URLEncoder.encode(apkInstanceId, "UTF-8").replace("+", "%20");
            String wsUrl = "ws://" + host + ":" + port + "/ws/device/" + encodedId;
            Request request = new Request.Builder().url(wsUrl).build();
            helloAcked.set(false);
            heartbeatHandler.removeCallbacks(heartbeatRunnable);

            webSocket = client.newWebSocket(request, new WebSocketListener() {
                @Override
                public void onOpen(WebSocket webSocket, Response response) {
                    reconnectDelayMs = 1000L;
                    setConnectionStatus(ConnectionStatus.CONNECTING);
                    Log.i(TAG, "[" + System.currentTimeMillis() + "] [WS_OPEN] [SUCCESS]");
                    
                    try {
                        JSONObject hello = new JSONObject();
                        hello.put("type", "DEVICE_HELLO");
                        hello.put("apk_instance_id", apkInstanceId);
                        hello.put("device_id", apkInstanceId);
                        hello.put("android_id", androidId);
                        hello.put("manufacturer", Build.MANUFACTURER);
                        hello.put("model", Build.MODEL);
                        hello.put("shared_secret", secret);
                        webSocket.send(hello.toString());
                        Log.i(TAG, "[HELLO_SENT] android_id_present=" + !androidId.isEmpty());
                    } catch (Exception e) {
                        Log.e(TAG, "[HELLO_SEND_ERROR] " + e.getMessage());
                    }

                    mainHandler.postDelayed(() -> {
                        if (!helloAcked.get()) {
                            Log.e(TAG, "[" + System.currentTimeMillis() + "] [HELLO_ACK] [FAILED] reason_code=TIMEOUT");
                            webSocket.close(4000, "hello_ack_timeout");
                        }
                    }, 10000L);
                }

                @Override
                public void onMessage(WebSocket webSocket, String text) {
                    try {
                        JSONObject payload = new JSONObject(text);
                        String type = payload.optString("type");
                        if ("HELLO_ACK".equals(type)) {
                            helloAcked.set(true);
                            reconnectDelayMs = 1000L; // Reset backoff on successful handshake
                            setConnectionStatus(ConnectionStatus.CONNECTED);
                            Log.i(TAG, "[" + System.currentTimeMillis() + "] [HELLO_ACK] [SUCCESS]");
                            heartbeatHandler.postDelayed(heartbeatRunnable, 30000L);
                            processNextCommand(); // Check if there are pending commands
                        } else if ("DISPATCH_COMMAND".equals(type)) {
                            commandQueue.add(payload);
                            processNextCommand();
                        } else if ("STOP_SESSION".equals(type)) {
                            SpotifyUiAutomation.requestStopSession();
                        } else if ("SESSION_CONTROL".equals(type)) {
                            String action = payload.optString("action");
                            if (action != null) {
                                SpotifyUiAutomation.requestControlAction(action);
                            }
                        }
                    } catch (Exception e) {
                        Log.e(TAG, "[WS_MESSAGE_PARSE_ERROR] " + e.getMessage());
                    }
                }

                @Override
                public void onClosed(WebSocket webSocket, int code, String reason) {
                    helloAcked.set(false);
                    if (BackendSocketService.this.webSocket == webSocket) {
                        BackendSocketService.this.webSocket = null;
                    }
                    Log.w(TAG, "[WS_CLOSED] code=" + code + " reason=" + reason);
                    if (destroyed.get()) return;

                    if (code == 4001) {
                        setConnectionStatus(ConnectionStatus.INVALID_SECRET);
                    } else if (code == 1008 && reason.toLowerCase().contains("bind_failed")) {
                        setConnectionStatus(ConnectionStatus.BIND_FAILED);
                        scheduleReconnect("bind_failed");
                    } else {
                        setConnectionStatus(ConnectionStatus.RECONNECTING);
                        scheduleReconnect("closed");
                    }
                }

                @Override
                public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                    helloAcked.set(false);
                    if (BackendSocketService.this.webSocket == webSocket) {
                        BackendSocketService.this.webSocket = null;
                    }
                    if (!destroyed.get()) {
                        setConnectionStatus(ConnectionStatus.RECONNECTING);
                        Log.e(TAG, "[WS_FAILURE] message=" + t.getMessage());
                        scheduleReconnect("failure");
                    }
                }
            });
        } catch (Exception e) {
            Log.e(TAG, "[WS_URL_ERROR] " + e.getMessage());
            scheduleReconnect("url_error");
        }
    }

    private void processNextCommand() {
        if (webSocket == null || !helloAcked.get()) return;
        
        final JSONObject payload = commandQueue.next();
        if (payload == null) return;

        final String commandId = payload.optString("command_id", "");
        final String commandType = payload.optString("command_type", "");
        final String issuedAtRaw = payload.optString("issued_at", "");
        final int ttl = payload.optInt("ttl", 30);

        if (commandId.isEmpty() || commandType.isEmpty()) {
            Log.e(TAG, "[DISPATCH] [FAILED] reason_code=INVALID_PAYLOAD");
            commandQueue.completed();
            processNextCommand();
            return;
        }

        long issuedAtMs = parseIssuedAt(issuedAtRaw);

        try {
            webSocket.send(new JSONObject().put("type", "STEP_STARTED").put("command_id", commandId).toString());
            Log.i(TAG, "[STEP_STARTED] command_id=" + commandId);
        } catch (Exception e) {
            Log.e(TAG, "[STEP_STARTED] send_failed=" + e.getMessage());
            commandQueue.completed();
            return;
        }

        if (payload.optBoolean("is_session", false)) {
            Log.i(TAG, "[SESSION] Starting loop for cmd=" + commandId);
            SpotifyUiAutomation.executeSessionLoop(getApplicationContext(), payload, new SpotifyUiAutomation.ResultCallback() {
                @Override
                public void onDone(String cmdId, String devId, String outcome, String trackName, boolean alreadyLiked, String likeState, String reasonCode) {
                    try {
                        if (webSocket != null) {
                            JSONObject ok = new JSONObject().put("type", "SESSION_DONE").put("command_id", cmdId).put("outcome", outcome);
                            webSocket.send(ok.toString());
                        }
                    } catch (Exception ignored) {}
                    commandQueue.completed();
                    mainHandler.post(BackendSocketService.this::processNextCommand);
                }

                @Override
                public void onStep(String cmdId, String devId, String stepName, String message) {
                    try {
                        if (webSocket != null) {
                            JSONObject step = new JSONObject()
                                    .put("type", "STEP_LOG")
                                    .put("command_id", cmdId)
                                    .put("device_id", devId)
                                    .put("step_name", stepName)
                                    .put("message", message);
                            
                            // Important: If this is a track update, check for liked status suffix
                            if ("TRACK_UPDATE".equals(stepName)) {
                                if (message != null && message.contains("|LIKED=")) {
                                    String[] parts = message.split("\\|LIKED=");
                                    step.put("track_name", parts[0]);
                                    step.put("message", parts[0]);
                                    step.put("already_liked", Boolean.parseBoolean(parts[1]));
                                    step.put("like_state", Boolean.parseBoolean(parts[1]) ? "already_liked" : "");
                                } else {
                                    step.put("track_name", message);
                                }
                            }
                            
                            webSocket.send(step.toString());
                        }
                    } catch (Exception ignored) {}
                }
            });
            return;
        }

        SpotifyUiAutomation.runLikeDispatch(getApplicationContext(), payload, new SpotifyUiAutomation.ResultCallback() {
            @Override
            public void onDone(String cmdId, String devId, String outcome, String trackName, boolean alreadyLiked, String likeState, String reasonCode) {
                try {
                    if (webSocket != null) {
                        JSONObject ok = new JSONObject()
                                .put("type", "COMMAND_DONE")
                                .put("command_id", cmdId)
                                .put("device_id", devId)
                                .put("outcome", outcome)
                                .put("track_name", trackName != null ? trackName : "")
                                .put("already_liked", alreadyLiked)
                                .put("like_state", likeState != null ? likeState : "")
                                .put("reason_code", reasonCode != null ? reasonCode : "");
                        webSocket.send(ok.toString());
                    }
                } catch (Exception e) {
                    Log.e(TAG, "[DISPATCH_CALLBACK] error=" + e.getMessage());
                } finally {
                    commandQueue.completed();
                    mainHandler.post(BackendSocketService.this::processNextCommand);
                }
            }

            @Override
            public void onStep(String cmdId, String devId, String stepName, String message) {
                try {
                    if (webSocket != null) {
                        JSONObject step = new JSONObject()
                                .put("type", "STEP_LOG")
                                .put("command_id", cmdId)
                                .put("device_id", devId)
                                .put("step_name", stepName)
                                .put("message", message);
                        
                        if ("TRACK_UPDATE".equals(stepName)) {
                            if (message != null && message.contains("|LIKED=")) {
                                String[] parts = message.split("\\|LIKED=");
                                step.put("track_name", parts[0]);
                                step.put("message", parts[0]);
                                step.put("already_liked", Boolean.parseBoolean(parts[1]));
                                step.put("like_state", Boolean.parseBoolean(parts[1]) ? "already_liked" : "");
                            } else {
                                step.put("track_name", message);
                            }
                        }
                        
                        webSocket.send(step.toString());
                    }
                } catch (Exception e) {
                    Log.e(TAG, "[STEP_CALLBACK] error=" + e.getMessage());
                }
            }
        });
    }

    private void handleDispatch(WebSocket webSocket, JSONObject payload) {
        // Obsolete, replaced by commandQueue and processNextCommand
    }

    private void sendStepFailed(WebSocket webSocket, String commandId, String reason) {
        try {
            JSONObject msg = new JSONObject()
                    .put("type", "STEP_FAILED")
                    .put("command_id", commandId)
                    .put("reason_code", reason);
            webSocket.send(msg.toString());
            Log.e(TAG, "[" + System.currentTimeMillis() + "] [STEP_FAILED] [FAILED] reason_code=" + reason);
        } catch (Exception e) {
            Log.e(TAG, "[SEND_STEP_FAILED] " + e.getMessage());
        }
    }

    private long parseIssuedAt(String raw) {
        if (raw == null || raw.isEmpty()) return System.currentTimeMillis();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                return java.time.Instant.parse(raw).toEpochMilli();
            } else {
                // Simplistic fallback for old Android
                return System.currentTimeMillis();
            }
        } catch (Exception e) {
            return System.currentTimeMillis();
        }
    }

    private String getOrCreateApkInstanceId() {
        SharedPreferences prefs = getSharedPreferences("spotify_bot_ws", MODE_PRIVATE);
        String id = prefs.getString("apk_instance_id", null);
        if (id != null) return id;
        String generated = UUID.randomUUID().toString();
        prefs.edit().putString("apk_instance_id", generated).apply();
        return generated;
    }
}
