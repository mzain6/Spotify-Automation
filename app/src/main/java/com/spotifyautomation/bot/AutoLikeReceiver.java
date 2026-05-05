package com.spotifyautomation.bot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class AutoLikeReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        LikeFlowCoordinator.triggerLikeFlow(context, "adb_broadcast");
    }
}
