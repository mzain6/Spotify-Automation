package com.spotifyautomation.bot;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

public class MainActivity extends AppCompatActivity {
    private static final String TAG = "SpotifyBot";
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private TextView backendStatusLabel;
    private TextView backendUrlLabel;
    private TextView a11yHintLabel;
    private TextView spotifyVersionLabel;
    private View backendStatusDot;
    private View a11yStatusDot;

    private final Runnable statusUpdater = new Runnable() {
        @Override
        public void run() {
            updateStatusUI();
            mainHandler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        backendStatusLabel = findViewById(R.id.backend_status_label);
        backendUrlLabel = findViewById(R.id.backend_url_label);
        a11yHintLabel = findViewById(R.id.a11y_hint_label);
        spotifyVersionLabel = findViewById(R.id.spotify_version_label);
        backendStatusDot = findViewById(R.id.backend_status_dot);
        a11yStatusDot = findViewById(R.id.a11y_status_dot);

        // Fetch Spotify Version
        updateSpotifyVersion();

        try {
            startService(new Intent(this, BackendSocketService.class));
        } catch (Exception e) {
            Log.e(TAG, "[SERVICE_START] failed=" + e.getMessage());
        }

        mainHandler.post(statusUpdater);
    }

    private void updateSpotifyVersion() {
        try {
            android.content.pm.PackageInfo pInfo = getPackageManager().getPackageInfo("com.spotify.music", 0);
            spotifyVersionLabel.setText("Spotify Version: " + pInfo.versionName);
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            spotifyVersionLabel.setText("Spotify Version: Not Installed");
            spotifyVersionLabel.setTextColor(getResources().getColor(R.color.status_red));
        }
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(statusUpdater);
        super.onDestroy();
    }

    private void updateStatusUI() {
        // Accessibility Status
        boolean isA11yOn = SpotifyAccessibilityService.isAccessibilityActive();
        a11yStatusDot.setBackgroundResource(isA11yOn ? R.drawable.status_dot_green : R.drawable.status_dot_red);
        a11yHintLabel.setText(isA11yOn ? "Service: Enabled" : "Service: Disabled (Grant in Settings)");
        a11yHintLabel.setTextColor(isA11yOn ? getResources().getColor(R.color.white) : getResources().getColor(R.color.text_gray));

        // Backend Status
        BackendSocketService.ConnectionStatus status = BackendSocketService.getConnectionStatus();
        backendStatusLabel.setText(getStatusLabel(status));
        backendStatusDot.setBackgroundResource(getStatusColorResource(status));
        
        // Dynamic URL (Assuming it's stored or we can get it from Service)
        // For now, using a placeholder or common local address
        backendUrlLabel.setText("ws://10.0.2.2:5000"); // Standard emulator loopback
    }

    private String getStatusLabel(BackendSocketService.ConnectionStatus status) {
        switch (status) {
            case CONNECTED: return "Backend";
            case CONNECTING: return "Backend...";
            case RECONNECTING: return "Reconnect";
            case BIND_FAILED: return "Bind failed";
            case INVALID_SECRET: return "Bad secret";
            default: return "Offline";
        }
    }

    private int getStatusColorResource(BackendSocketService.ConnectionStatus status) {
        switch (status) {
            case CONNECTED: return R.drawable.status_dot_green;
            case CONNECTING:
            case RECONNECTING:
            case BIND_FAILED: return R.drawable.status_dot_orange;
            case INVALID_SECRET:
            case DISCONNECTED:
            default: return R.drawable.status_dot_red;
        }
    }
}
