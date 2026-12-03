package com.picapico.audioshare;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "AudioShareBootReceiver";
    private static final int ANDROID_15_API = 35;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                || (Build.VERSION.SDK_INT >= ANDROID_15_API
                    && context.getApplicationInfo().targetSdkVersion >= ANDROID_15_API)) {
            // Target-35+ media playback foreground services cannot be started by BOOT_COMPLETED.
            // The receiver remains available after the user opens the visible app.
            return;
        }
        try {
            context.startService(new Intent(context, TcpService.class));
        } catch (IllegalStateException | SecurityException e) {
            // A device background policy may also deny the allowed older-OS boot attempt.
            Log.i(TAG, "Receiver will start when AudioShare is opened", e);
        }
    }
}
