package com.mascagni.kitchenhub;

import android.Manifest;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class MainActivity extends Activity {
    private static final long WATCHDOG_INTERVAL_MS = 30_000L;
    private static final long HEARTBEAT_STALL_MS = 90_000L;
    private static final long MIN_UPTIME_FOR_REFRESH_SEC = 420L;      // Never refresh within first 7 min (anti-loop)
    private static final long PERIODIC_REFRESH_UPTIME_SEC = 2700L;    // Proactive clean process refresh every 45 min
    private static final long VM_PEAK_REFRESH_MB_32BIT = 1600L;       // Reclaim well before 2.06GB 32-bit wall!
    private static final long AVAIL_RAM_REFRESH_MB = 185L;            // Reclaim well before 140MB lowMem LMK cliff!
    private static volatile boolean crashHandlerInstalled = false;
    private static volatile long activityStartElapsedMs = 0L;

    private static final int SYSTEM_UI_FLAGS =
        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        | View.SYSTEM_UI_FLAG_FULLSCREEN
        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;

    private FlightRecorder diag;
    private FrameLayout rootContainer;
    private KitchenHttpServer server;
    private volatile int serverPort = 8080;
    private WebView webView;
    private MediaRecorder recorder;
    private volatile boolean isRecording = false;
    private volatile boolean activityResumed = false;
    private volatile boolean recoveringRenderer = false;
    private volatile boolean processRefreshStarted = false;
    private volatile boolean jsMediaBusy = false;
    private boolean is32BitAbi = false;
    private final AtomicInteger watchdogReloadAttempts = new AtomicInteger(0);
    private final AtomicLong lastJsHeartbeatMs = new AtomicLong(0L);
    private int watchdogTickCount = 0;
    private boolean powerReceiverRegistered = false;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable autoStopMic = this::stopNativeRecordingAndNotify;

    private final BroadcastReceiver powerScreenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || diag == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                diag.logSync("POWER", "SCREEN_OFF", "resumed=" + activityResumed);
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                diag.log("POWER", "SCREEN_ON", "resumed=" + activityResumed);
            } else if (Intent.ACTION_POWER_DISCONNECTED.equals(action)) {
                diag.log("POWER", "POWER_DISCONNECTED", "running on battery");
            } else if (Intent.ACTION_POWER_CONNECTED.equals(action)) {
                diag.log("POWER", "POWER_CONNECTED", "charging restored");
            } else if (Intent.ACTION_BATTERY_LOW.equals(action)) {
                diag.logSync("POWER", "BATTERY_LOW", "OS signaled low battery");
            }
        }
    };

    private final Runnable watchdogRunnable = new Runnable() {
        @Override
        public void run() {
            if (!activityResumed || isFinishing()) return;
            try {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                hideSystemUI();
                ensureServerRunning();

                int activeHttp = server != null ? server.getActiveWorkerCount() : 0;
                int queuedHttp = server != null ? server.getQueuedTaskCount() : 0;
                watchdogTickCount++;
                org.json.JSONObject snap = null;
                if (diag != null) {
                    snap = diag.collectMetrics(activeHttp, queuedHttp);
                    if (watchdogTickCount % 4 == 1) {
                        diag.logPeriodicSnapshot(activeHttp, queuedHttp);
                    } else {
                        diag.writeHeartbeatAsync(false, activeHttp, queuedHttp);
                    }
                }

                // Proactive Clean Process Refresh: reclaims 100% of 32-bit VmPeak, ION/Mali GPU buffers,
                // and Chromium 50 Stagefright handles BEFORE the kernel LMK / 2GB virtual-memory wall!
                if (snap != null && !processRefreshStarted && !isRecording) {
                    long upSec = snap.optLong("uptimeSec", 0L);
                    long vmPeak = snap.optLong("vmPeakMb", -1L);
                    long availMb = snap.optLong("availMb", 9999L);
                    boolean lowMem = snap.optBoolean("lowMem", false);
                    boolean emergencyMem = lowMem || (availMb > 0 && availMb <= 165L) || (is32BitAbi && vmPeak >= 1780L);
                    boolean routineMem = (is32BitAbi && vmPeak >= VM_PEAK_REFRESH_MB_32BIT)
                        || (availMb > 0 && availMb <= AVAIL_RAM_REFRESH_MB)
                        || upSec >= PERIODIC_REFRESH_UPTIME_SEC;
                    if (upSec >= MIN_UPTIME_FOR_REFRESH_SEC && (emergencyMem || (routineMem && !jsMediaBusy))) {
                        String reason = lowMem ? "lowMem"
                            : (is32BitAbi && vmPeak >= VM_PEAK_REFRESH_MB_32BIT) ? ("vmPeak=" + vmPeak + "MB")
                            : (availMb > 0 && availMb <= AVAIL_RAM_REFRESH_MB) ? ("avail=" + availMb + "MB")
                            : ("uptime=" + upSec + "s");
                        triggerCleanProcessRefresh(reason);
                        return;
                    }
                }

                long now = SystemClock.elapsedRealtime();
                long lastHb = lastJsHeartbeatMs.get();
                if (!recoveringRenderer && !processRefreshStarted && lastHb > 0 && (now - lastHb) > HEARTBEAT_STALL_MS) {
                    int attempt = watchdogReloadAttempts.incrementAndGet();
                    lastJsHeartbeatMs.set(now);
                    if (diag != null) {
                        diag.logSync("WEBVIEW", "WATCHDOG_STALL", "no JS heartbeat for " + ((now - lastHb) / 1000L) + "s attempt=" + attempt);
                    }
                    if (attempt <= 1) {
                        softReloadWebView("wd" + attempt);
                    } else {
                        triggerCleanProcessRefresh("watchdog_stall");
                        return;
                    }
                }
            } catch (Throwable t) {
                if (diag != null) diag.log("CRASH", "WATCHDOG_ERR", String.valueOf(t));
            }
            mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activityStartElapsedMs = SystemClock.elapsedRealtime();
        String primaryAbi = (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0) ? Build.SUPPORTED_ABIS[0] : "";
        is32BitAbi = !primaryAbi.contains("64");
        diag = FlightRecorder.get(this);
        diag.log("LIFECYCLE", "ON_CREATE", "savedState=" + (savedInstanceState != null));
        installCrashRecoveryHandler();

        try {
            if (Security.getProvider("Conscrypt") == null) {
                Security.insertProviderAt(Conscrypt.newProvider(), 1);
            }
        } catch (Throwable ignored) {}

        applyKeepAwakeFlags();
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        hideSystemUI();
        registerPowerReceiver();
        requestMediaPermissionsOnce();
        ensureServerRunning();

        rootContainer = new FrameLayout(this);
        rootContainer.setBackgroundColor(0xFF070C09);
        setContentView(rootContainer);

        createAndAttachWebView();
    }

    private void applyKeepAwakeFlags() {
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
    }

    private void registerPowerReceiver() {
        if (powerReceiverRegistered) return;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_OFF);
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_POWER_CONNECTED);
            f.addAction(Intent.ACTION_POWER_DISCONNECTED);
            f.addAction(Intent.ACTION_BATTERY_LOW);
            registerReceiver(powerScreenReceiver, f);
            powerReceiverRegistered = true;
        } catch (Throwable ignored) {}
    }

    private void requestMediaPermissionsOnce() {
        if (Build.VERSION.SDK_INT < 23) return;
        SharedPreferences prefs = getSharedPreferences("countertop_prefs", MODE_PRIVATE);
        if (prefs.getBoolean("media_perm_prompted_v16", false)) return;
        List<String> needed = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_IMAGES);
            }
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_VIDEO);
            }
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_AUDIO);
            }
        } else {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            }
        }
        prefs.edit().putBoolean("media_perm_prompted_v16", true).apply();
        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), 101);
        }
    }

    private void installCrashRecoveryHandler() {
        if (crashHandlerInstalled) return;
        crashHandlerInstalled = true;
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        final Context appCtx = getApplicationContext();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                FlightRecorder.get(appCtx).logExceptionSync("UNCAUGHT_JAVA_" + thread.getName(), throwable);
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
            try { Thread.sleep(150L); } catch (InterruptedException ignored) {}
        }
        int[] candidatePorts = {8080, 8081, 8082, 8083};
        for (int attempt = 0; attempt < 2; attempt++) {
            for (int p : candidatePorts) {
                KitchenHttpServer candidate = new KitchenHttpServer(this, p, diag);
                try {
                    candidate.start(15000, false);
                    server = candidate;
                    serverPort = p;
                    if (diag != null) diag.log("HTTP", "SERVER_STARTED", "port=" + p);
                    return;
                } catch (Exception e) {
                    try { candidate.stop(); } catch (Exception ignored) {}
                }
            }
            try { Thread.sleep(250L); } catch (InterruptedException ignored) {}
        }
        if (diag != null) diag.logSync("HTTP", "SERVER_BIND_FAILED", "could not bind 8080-8083");
    }

    private void triggerCleanProcessRefresh(String reason) {
        if (processRefreshStarted || isFinishing()) return;
        processRefreshStarted = true;
        mainHandler.removeCallbacks(watchdogRunnable);
        if (diag != null) {
            int a = server != null ? server.getActiveWorkerCount() : 0;
            int q = server != null ? server.getQueuedTaskCount() : 0;
            diag.logSync("LIFECYCLE", "PROCESS_REFRESH", "reason=" + reason + " " + diag.collectMetrics(a, q).toString());
            diag.writeHeartbeat(true, 0, 0);
        }
        // Release local HTTP port cleanly before relaunching fresh process
        if (server != null) {
            try { server.stop(); } catch (Throwable ignored) {}
            server = null;
        }
        try {
            Intent proxy = new Intent(MainActivity.this, RestartProxyActivity.class);
            proxy.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            proxy.putExtra(RestartProxyActivity.EXTRA_OLD_PID, android.os.Process.myPid());
            proxy.putExtra(RestartProxyActivity.EXTRA_REASON, reason);
            startActivity(proxy);
            overridePendingTransition(0, 0);
            finish();
            overridePendingTransition(0, 0);
            mainHandler.postDelayed(() -> android.os.Process.killProcess(android.os.Process.myPid()), 260L);
        } catch (Throwable t) {
            processRefreshStarted = false;
            if (diag != null) diag.logSync("CRASH", "PROCESS_REFRESH_ERR", String.valueOf(t));
            ensureServerRunning();
            mainHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS);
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
        if (diag != null) diag.log("WEBVIEW", "SOFT_RELOAD", "tag=" + tag);
        try {
            wv.clearCache(false);
            wv.onResume();
            wv.resumeTimers();
            wv.loadUrl("http://127.0.0.1:" + serverPort + "/?r=" + tag + "_" + System.currentTimeMillis());
        } catch (Throwable t) {
            if (diag != null) diag.log("WEBVIEW", "SOFT_RELOAD_ERR", String.valueOf(t));
        }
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
                lastJsHeartbeatMs.set(SystemClock.elapsedRealtime());
                watchdogReloadAttempts.set(0);
            }

            @JavascriptInterface
            public void heartbeatState(String jsonState) {
                lastJsHeartbeatMs.set(SystemClock.elapsedRealtime());
                watchdogReloadAttempts.set(0);
                if (jsonState != null) {
                    jsMediaBusy = jsonState.contains("\"busy\":true");
                }
                if (diag != null) diag.updateJsState(jsonState);
            }

            @JavascriptInterface
            public void logDiag(String category, String tag, String msg) {
                if (diag != null) diag.log(category != null ? category : "JS", tag != null ? tag : "EVENT", msg != null ? msg : "");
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
                runOnUiThread(() -> triggerCleanProcessRefresh("js_requested"));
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

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                if (cm != null && diag != null) {
                    ConsoleMessage.MessageLevel lvl = cm.messageLevel();
                    if (lvl == ConsoleMessage.MessageLevel.ERROR || lvl == ConsoleMessage.MessageLevel.WARNING) {
                        diag.logConsole(lvl.name(), cm.message(), cm.lineNumber());
                    }
                }
                return super.onConsoleMessage(cm);
            }
        });

        wv.setWebViewClient(new WebViewClient() {
            private void scheduleMainFrameRetry(WebView view, String reason) {
                if (diag != null) diag.log("WEBVIEW", "MAIN_FRAME_ERR", reason);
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
                lastJsHeartbeatMs.set(SystemClock.elapsedRealtime());
                if (diag != null) diag.log("WEBVIEW", "PAGE_FINISHED", url != null ? url : "");
            }

            @Override
            @TargetApi(Build.VERSION_CODES.M)
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request != null && request.isForMainFrame()) {
                    String desc = error != null ? (error.getErrorCode() + ":" + error.getDescription()) : "unknown";
                    scheduleMainFrameRetry(view, desc);
                }
            }

            @Override
            @TargetApi(Build.VERSION_CODES.O)
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                boolean didCrash = detail != null && detail.didCrash();
                int prio = detail != null ? detail.rendererPriorityAtExit() : -1;
                if (diag != null) {
                    diag.logSync("CRASH", "RENDER_PROCESS_GONE", "didCrash=" + didCrash + " priority=" + prio);
                }
                if (view == webView && !recoveringRenderer) {
                    recoveringRenderer = true;
                    destroyDeadWebViewOnly();
                    mainHandler.postDelayed(() -> {
                        recoveringRenderer = false;
                        if (!isFinishing()) {
                            createAndAttachWebView();
                            System.gc();
                        }
                    }, 450L);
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
        lastJsHeartbeatMs.set(SystemClock.elapsedRealtime());
        watchdogReloadAttempts.set(0);
        recoveringRenderer = false;
        wv.loadUrl("http://127.0.0.1:" + serverPort + "/");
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
            mainHandler.postDelayed(autoStopMic, 7000);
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
        if ((decor.getSystemUiVisibility() & SYSTEM_UI_FLAGS) != SYSTEM_UI_FLAGS) {
            decor.setSystemUiVisibility(SYSTEM_UI_FLAGS);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (diag != null) {
            diag.log("LIFECYCLE", "CONFIG_CHANGED", "uiMode=" + newConfig.uiMode + " orient=" + newConfig.orientation);
        }
        hideSystemUI();
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        applyKeepAwakeFlags();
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
        lastJsHeartbeatMs.set(SystemClock.elapsedRealtime());
        if (diag != null) diag.log("LIFECYCLE", "ON_RESUME", "port=" + serverPort);
        mainHandler.removeCallbacks(watchdogRunnable);
        mainHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS);
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        mainHandler.removeCallbacks(watchdogRunnable);
        stopRecorderOnly();
        isRecording = false;
        if (diag != null) {
            diag.log("LIFECYCLE", "ON_PAUSE", "isFinishing=" + isFinishing());
            int a = server != null ? server.getActiveWorkerCount() : 0;
            int q = server != null ? server.getQueuedTaskCount() : 0;
            diag.writeHeartbeatAsync(false, a, q);
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (diag != null) diag.log("LIFECYCLE", "ON_STOP", "isFinishing=" + isFinishing());
        super.onStop();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (diag != null) {
            int a = server != null ? server.getActiveWorkerCount() : 0;
            int q = server != null ? server.getQueuedTaskCount() : 0;
            diag.log("MEMORY", "ON_TRIM_MEMORY", FlightRecorder.trimLevelName(level) + " " + diag.collectMetrics(a, q).toString());
        }
        // NEVER trigger a peak-RAM page reload during low memory! Trim RAM in-place instead.
        if (webView != null && level >= TRIM_MEMORY_RUNNING_LOW) {
            runOnUiThread(() -> {
                try { if (webView != null) webView.clearCache(false); } catch (Throwable ignored) {}
            });
        }
        if (level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_COMPLETE) {
            evalJs("if(window.__khEmergencyTrim) window.__khEmergencyTrim();");
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        if (diag != null) {
            int a = server != null ? server.getActiveWorkerCount() : 0;
            int q = server != null ? server.getQueuedTaskCount() : 0;
            diag.logSync("MEMORY", "ON_LOW_MEMORY", diag.collectMetrics(a, q).toString());
        }
        if (webView != null) {
            runOnUiThread(() -> {
                try { if (webView != null) webView.clearCache(false); } catch (Throwable ignored) {}
            });
        }
        evalJs("if(window.__khEmergencyTrim) window.__khEmergencyTrim();");
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyKeepAwakeFlags();
            hideSystemUI();
        }
    }

    @Override
    protected void onDestroy() {
        activityResumed = false;
        mainHandler.removeCallbacksAndMessages(null);
        if (powerReceiverRegistered) {
            try { unregisterReceiver(powerScreenReceiver); } catch (Throwable ignored) {}
            powerReceiverRegistered = false;
        }
        stopRecorderOnly();
        destroyDeadWebViewOnly();
        if (diag != null) {
            diag.logSync("LIFECYCLE", "ON_DESTROY", "isFinishing=" + isFinishing());
            diag.writeHeartbeat(true, 0, 0);
        }
        if (server != null) {
            try { server.stop(); } catch (Throwable ignored) {}
            server = null;
        }
        super.onDestroy();
    }
}
