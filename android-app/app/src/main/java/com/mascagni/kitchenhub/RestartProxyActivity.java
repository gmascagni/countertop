package com.mascagni.kitchenhub;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.view.View;
import android.view.WindowManager;

/**
 * Lightweight dark-screen relaunch proxy running in an isolated ":relaunch" process.
 * Allows MainActivity (foreground) to cleanly terminate its own Linux process so the kernel
 * reclaims 100% of 32-bit VmPeak address space, Mali GPU/ION graphic buffers, Stagefright
 * MediaCodec bindings, and Chromium 50 WebView arenas, then immediately relaunches a fresh
 * MainActivity with zero home-screen flash and full compatibility across Android 6-14+.
 */
public class RestartProxyActivity extends Activity {
    public static final String EXTRA_OLD_PID = "extra_old_pid";
    public static final String EXTRA_REASON = "extra_reason";

    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overridePendingTransition(0, 0);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            @SuppressWarnings("deprecation")
            int legacyFlags = WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON;
            getWindow().addFlags(legacyFlags);
        }

        View dark = new View(this);
        dark.setBackgroundColor(0xFF070C09);
        setContentView(dark);
        dark.setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        );

        final int oldPid = getIntent() != null ? getIntent().getIntExtra(EXTRA_OLD_PID, -1) : -1;

        // Ensure the old MainActivity process has fully terminated so kernel frees all VmPeak + ION GPU buffers
        handler.postDelayed(() -> {
            if (oldPid > 0 && oldPid != Process.myPid()) {
                try { Process.killProcess(oldPid); } catch (Throwable ignored) {}
            }
        }, 180L);

        // Relaunch a brand-new MainActivity process cleanly from this foreground Activity (no BAL block!)
        handler.postDelayed(() -> {
            try {
                Intent relaunch = new Intent(RestartProxyActivity.this, MainActivity.class);
                relaunch.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TASK
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION
                );
                startActivity(relaunch);
                overridePendingTransition(0, 0);
            } catch (Throwable ignored) {}
            finish();
            overridePendingTransition(0, 0);
            handler.postDelayed(() -> Process.killProcess(Process.myPid()), 450L);
        }, 850L);
    }

    @Override
    public void onBackPressed() {
        // Ignore back presses during the ~1s dark transition
    }
}
