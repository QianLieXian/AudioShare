package com.picapico.audioshare;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.PowerManager;
import android.util.Log;

import androidx.core.content.ContextCompat;

public class WakeLockManager {
    private static final String TAG = "AudioShareWakeLock";
    private final Context context;
    private PowerManager.WakeLock wakeLock;

    public WakeLockManager(Context context) {
        this.context = context.getApplicationContext();
    }

    public boolean hasWakeLockPermission() {
        return ContextCompat.checkSelfPermission(context, android.Manifest.permission.WAKE_LOCK)
                == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressLint("WakelockTimeout") // Held only while receiving audio; released on disconnect.
    public synchronized void acquireWakeLock() {
        if (!hasWakeLockPermission() || (wakeLock != null && wakeLock.isHeld())) return;
        PowerManager power = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (power == null) return;
        PowerManager.WakeLock next = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                "AudioShare:streaming");
        next.setReferenceCounted(false);
        try {
            next.acquire();
            wakeLock = next;
        } catch (SecurityException e) {
            Log.w(TAG, "Device denied the playback wake lock", e);
        }
    }

    public synchronized void releaseWakeLock() {
        PowerManager.WakeLock held = wakeLock;
        wakeLock = null;
        if (held != null && held.isHeld()) held.release();
    }
}
