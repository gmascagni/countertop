package com.mascagni.kitchenhub;

import android.Manifest;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import org.conscrypt.Conscrypt;
import java.io.File;
import java.security.Security;

public class MainActivity extends Activity {
    private static final long WATCHDOG_INTERVAL_MS = 30_000L;
    private static final long HEARTBEAT_STALL_MS = 70_000L;
    private static final long MIN_RELOAD_GAP_MS = 30_000L;
    private static volatile boolean crashHandlerInstalled = false;

    private FrameLayout rootContainer;
    private KitchenHttpServer server;
    private int serverPort = 8080;
    private WebView webView;
    private MediaRecorder recorder;
    private boolean isRecording = false;
    private boolean activityResumed = false;
    private boolean recoveringRenderer = false;
    private int watchdogReloadAttempts = 0;
    private long activityStartElapsedMs = 0L;
    private long lastJsHeartbeatMs = 0L;
    private long lastSoftReloadMs = 0L;
    private PowerManager.WakeLock cpuWakeLock;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable autoStopMic = this::stopNativeRecordingAndNotify;
    private final Runnable watchdogRunnable = new Runnable() {
        @Override
        public void run() {
            if (!activityResumed || isFinishing()) return;
            try {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                hideSystemUI();
                ensureServerRunning();
                long now = SystemClock.elapsedRealtime();
                if (!recoveringRenderer && lastJsHeartbeatMs > 0 && (now - lastJsHeartbeatMs) > HEARTBEAT_STALL_MS) {
                    if (watchdogReloadAttempts < 2) {
                        watchdogReloadAttempts++;
                        lastJsHeartbeatMs = now;
                        softReloadWebView("wd" + watchdogReloadAttempts);
                    } else {
                        // Escalate cleanly via official Activity lifecycle so Android rebuilds Window + GPU surface safely
                        watchdogReloadAttempts = 0;
                        recreate();
                        return;
                    }
                }
            } catch (Throwable ignored) {}
            mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activityStartElapsedMs = SystemClock.elapsedRealtime();
        installCrashRecoveryHandler();

        try {
            Security.insertProviderAt(Conscrypt.newProvider(), 1);
        } catch (Throwable ignored) {}

        getWindow().addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        );
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        hideSystemUI();

        // Request Mic & SD Card Storage permissions once on Android 6+
        if (Build.VERSION.SDK_INT >= 23) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.READ_EXTERNAL_STORAGE
                }, 101);
            }
        }

        ensureServerRunning();

        rootContainer = new FrameLayout(this);
        rootContainer.setBackgroundColor(0xFF070C09);
        setContentView(rootContainer);

        createAndAttachWebView();
    }

    private void installCrashRecoveryHandler() {
        if (crashHandlerInstalled) return;
        crashHandlerInstalled = true;
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        final Context appCtx = getApplicationContext();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                // Only auto-relaunch if the app survived past initial boot (> 8s) to avoid boot loops
                if (SystemClock.elapsedRealtime() - activityStartElapsedMs > 8_000L) {
                    Intent relaunch = new Intent(appCtx, MainActivity.class);
                    relaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    int flags = PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_CANCEL_CURRENT;
                    if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
                    PendingIntent pi = PendingIntent.getActivity(appCtx, 4242, relaunch, flags);
                    AlarmManager am = (AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
                    if (am != null) {
                        am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 1500L, pi);
                    }
                }
            } catch (Throwable ignored) {}
            if (prev != null) {
                prev.uncaughtException(thread, throwable);
            } else {
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        });
    }

    private synchronized void ensureServerRunning() {
        if (server != null && server.isAlive()) return;
        if (server != null) {
            try { server.stop(); } catch (Throwable ignored) {}
            server = null;
        }
        int[] candidatePorts = {serverPort, 8080, 8081, 8082, 8083};
        for (int p : candidatePorts) {
            if (p <= 0) continue;
            KitchenHttpServer candidate = new KitchenHttpServer(this, p);
            try {
                candidate.start(15000, false);
                server = candidate;
                serverPort = p;
                return;
            } catch (Exception e) {
                try { candidate.stop(); } catch (Exception ignored) {}
            }
        }
    }

    private void softReloadWebView(String tag) {
        if (isFinishing() || recoveringRenderer) return;
        ensureServerRunning();
        WebView wv = webView;
        if (wv == null) {
            createAndAttachWebView();
            return;
        }
        lastSoftReloadMs = SystemClock.elapsedRealtime();
        try {
            // Top-level navigation inside the EXISTING WebView flushes DOM, JS heap, decoded images,
            // and WebMediaPlayers cleanly WITHOUT destroying the Android WebView GPU compositor surface!
            wv.clearCache(true);
            wv.onResume();
            wv.resumeTimers();
            wv.loadUrl("http://127.0.0.1:" + serverPort + "/?r=" + tag + "_" + System.currentTimeMillis());
        } catch (Throwable ignored) {}
    }

    private void destroyDeadWebViewOnly() {
        WebView old = webView;
        webView = null;
        if (old == null) return;
        try {
            old.stopLoading();
            old.setWebChromeClient(null);
            old.setWebViewClient(new WebViewClient());
            old.removeJavascriptInterface("AndroidHub");
            ViewGroup parent = (ViewGroup) old.getParent();
            if (parent != null) parent.removeView(old);
            old.removeAllViews();
            old.destroy();
        } catch (Throwable ignored) {}
    }

    private void createAndAttachWebView() {
        if (isFinishing() || rootContainer == null) return;
        ensureServerRunning();

        WebView wv = new WebView(this);
        wv.setBackgroundColor(0xFF070C09);
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(true);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);

        wv.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void openSettings() {
                runOnUiThread(() -> {
                    try { startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (Exception ignored) {}
                });
            }

            @JavascriptInterface
            public void heartbeat() {
                lastJsHeartbeatMs = SystemClock.elapsedRealtime();
                watchdogReloadAttempts = 0;
            }

            @JavascriptInterface
            public void flushMemory() {
                runOnUiThread(() -> {
                    try {
                        if (webView != null) webView.clearCache(false);
                    } catch (Throwable ignored) {}
                });
            }

            @JavascriptInterface
            public void softReload() {
                runOnUiThread(() -> softReloadWebView("js"));
            }

            @JavascriptInterface
            public void recycleWebView() {
                // Safe alias: never synchronously destroy/recreate WebView during normal playback
                runOnUiThread(() -> softReloadWebView("cyc"));
            }

            @JavascriptInterface
            public boolean toggleNativeMic() {
                if (isRecording) {
                    runOnUiThread(MainActivity.this::stopNativeRecordingAndNotify);
                    return false;
                } else {
                    if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        runOnUiThread(() -> {
                            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 102);
                            evalJs("if(window.onNativeMicError) window.onNativeMicError('Tap Allow for Microphone permission, then tap Mic again.');");
                        });
                        return false;
                    }
                    runOnUiThread(MainActivity.this::startNativeRecording);
                    return true;
                }
            }
        }, "AndroidHub");

        wv.setWebChromeClient(new WebChromeClient());
        wv.setWebViewClient(new WebViewClient() {
            private void scheduleMainFrameRetry(WebView view) {
                mainHandler.postDelayed(() -> {
                    if (isFinishing() || view != webView) return;
                    ensureServerRunning();
                    try {
                        view.loadUrl("http://127.0.0.1:" + serverPort + "/?retry=" + System.currentTimeMillis());
                    } catch (Throwable ignored) {}
                }, 1500L);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                lastJsHeartbeatMs = SystemClock.elapsedRealtime();
            }

            @Override
            @SuppressWarnings("deprecation")
            public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
                if (failingUrl != null && failingUrl.contains("127.0.0.1:" + serverPort + "/")) {
                    scheduleMainFrameRetry(view);
                }
            }

            @Override
            @TargetApi(Build.VERSION_CODES.M)
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request != null && request.isForMainFrame()) {
                    scheduleMainFrameRetry(view);
                }
            }

            @Override
            @TargetApi(Build.VERSION_CODES.O)
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // Only used when Android actually killed the out-of-process WebView renderer (API 26+)
                if (view == webView && !recoveringRenderer) {
                    recoveringRenderer = true;
                    destroyDeadWebViewOnly();
                    // Wait 400ms on a separate frame before attaching a new WebView so compositor resets cleanly
                    mainHandler.postDelayed(() -> {
                        recoveringRenderer = false;
                        if (!isFinishing()) {
                            createAndAttachWebView();
                            System.gc();
                        }
                    }, 400L);
                }
                return true;
            }
        });

        rootContainer.removeAllViews();
        rootContainer.addView(wv, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));
        webView = wv;
        try {
            wv.onResume();
            wv.resumeTimers();
        } catch (Throwable ignored) {}
        lastJsHeartbeatMs = SystemClock.elapsedRealtime();
        watchdogReloadAttempts = 0;
        recoveringRenderer = false;
        wv.loadUrl("http://127.0.0.1:" + serverPort + "/");
    }

    private void acquireWakeLock() {
        try {
            if (cpuWakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Countertop:KeepAlive");
                    cpuWakeLock.setReferenceCounted(false);
                }
            }
            if (cpuWakeLock != null && !cpuWakeLock.isHeld()) {
                cpuWakeLock.acquire();
            }
        } catch (Throwable ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (cpuWakeLock != null && cpuWakeLock.isHeld()) {
                cpuWakeLock.release();
            }
        } catch (Throwable ignored) {}
    }

    private void startNativeRecording() {
        try {
            stopRecorderOnly();
            File outFile = new File(getCacheDir(), "voice_query.m4a");
            if (outFile.exists()) outFile.delete();
            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioSamplingRate(16000);
            recorder.setAudioEncodingBitRate(32000);
            recorder.setOutputFile(outFile.getAbsolutePath());
            recorder.prepare();
            recorder.start();
            isRecording = true;
            mainHandler.removeCallbacks(autoStopMic);
            mainHandler.postDelayed(autoStopMic, 7000); // Auto-send after 7 seconds
        } catch (Exception e) {
            isRecording = false;
            stopRecorderOnly();
            evalJs("if(window.onNativeMicError) window.onNativeMicError('Could not start tablet mic.');");
        }
    }

    private void stopNativeRecordingAndNotify() {
        mainHandler.removeCallbacks(autoStopMic);
        if (!isRecording) return;
        isRecording = false;
        stopRecorderOnly();
        evalJs("if(window.onNativeAudioReady) window.onNativeAudioReady();");
    }

    private void stopRecorderOnly() {
        if (recorder != null) {
            try { recorder.stop(); } catch (Exception ignored) {}
            try { recorder.release(); } catch (Exception ignored) {}
            recorder = null;
        }
    }

    private void evalJs(String js) {
        WebView wv = webView;
        if (wv != null) {
            wv.post(() -> {
                try { wv.evaluateJavascript(js, null); } catch (Throwable ignored) {}
            });
        }
    }

    private void hideSystemUI() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        );
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        acquireWakeLock();
        hideSystemUI();
        ensureServerRunning();
        if (webView == null) {
            createAndAttachWebView();
        } else {
            try {
                webView.onResume();
                webView.resumeTimers();
            } catch (Throwable ignored) {}
        }
        lastJsHeartbeatMs = SystemClock.elapsedRealtime();
        mainHandler.removeCallbacks(watchdogRunnable);
        mainHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS);
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        mainHandler.removeCallbacks(watchdogRunnable);
        releaseWakeLock();
        super.onPause();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (webView != null && level >= TRIM_MEMORY_RUNNING_LOW) {
            runOnUiThread(() -> {
                try { if (webView != null) webView.clearCache(level >= TRIM_MEMORY_RUNNING_CRITICAL); } catch (Throwable ignored) {}
            });
        }
        if ((level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_COMPLETE) && activityResumed) {
            long now = SystemClock.elapsedRealtime();
            if ((now - lastSoftReloadMs) > MIN_RELOAD_GAP_MS) {
                evalJs("window.__khSoftReloadRequested = true;");
            }
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        if (webView != null) {
            runOnUiThread(() -> {
                try { if (webView != null) webView.clearCache(true); } catch (Throwable ignored) {}
            });
        }
        if (activityResumed && (SystemClock.elapsedRealtime() - lastSoftReloadMs) > MIN_RELOAD_GAP_MS) {
            evalJs("window.__khSoftReloadRequested = true;");
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            hideSystemUI();
        }
    }

    @Override
    protected void onDestroy() {
        activityResumed = false;
        mainHandler.removeCallbacksAndMessages(null);
        releaseWakeLock();
        stopRecorderOnly();
        destroyDeadWebViewOnly();
        if (server != null) {
            try { server.stop(); } catch (Throwable ignored) {}
            server = null;
        }
        super.onDestroy();
    }
}
