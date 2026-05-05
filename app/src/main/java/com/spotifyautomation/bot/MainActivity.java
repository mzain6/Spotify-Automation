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
        backendStatusDot = findViewById(R.id.backend_status_dot);
        a11yStatusDot = findViewById(R.id.a11y_status_dot);

        try {
            startService(Intent.parseUri("intent:#Intent;component=com.spotifyautomation.bot/.BackendSocketService;end", 0));
            // Standard startService in Java:
            startService(new Intent(this, BackendSocketService.class));
        } catch (Exception e) {
            Log.e(TAG, "[SERVICE_START] failed=" + e.getMessage());
        }

        mainHandler.post(statusUpdater);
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

        // Backend Status
        BackendSocketService.ConnectionStatus status = BackendSocketService.getConnectionStatus();
        backendStatusLabel.setText(getStatusLabel(status));
        backendStatusDot.setBackgroundResource(getStatusColorResource(status));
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
