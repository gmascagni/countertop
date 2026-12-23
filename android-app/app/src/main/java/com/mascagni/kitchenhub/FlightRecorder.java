package com.mascagni.kitchenhub;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Debug;
import android.os.PowerManager;
import android.os.SystemClock;
import android.webkit.WebView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Persistent zero-ADB on-device flight recorder & crash forensics logger.
 * Works across Android 6 (API 23) through Android 14+ (API 34+):
 *  - Detects silent kernel LMK (SIGKILL) / native crashes via atomic 30s heartbeat checkpoints
 *  - Captures OS ApplicationExitInfo history on Android 11+ (API 30+)
 *  - Logs RAM (VmRSS, NativeHeap, JavaHeap, AvailMem), open FDs, OS threads, battery, screen, HTTP & JS state
 *  - Exposed over local Wi-Fi at http://<tablet-ip>:8080/diagnostics
 */
public class FlightRecorder {
    private static final long MAX_LOG_BYTES = 256L * 1024L;
    private static volatile FlightRecorder instance;

    private final Context appCtx;
    private final File logFile;
    private final File prevLogFile;
    private final File heartbeatFile;
    private final File metaFile;
    private final long bootElapsedMs;
    private final long bootWallMs;
    private final ExecutorService ioExec;
    private final Object fileLock = new Object();

    private volatile JSONObject lastUncleanExit = null;
    private volatile JSONArray osExitHistory = new JSONArray();
    private volatile String envSummary = "";
    private volatile String lastJsStateJson = "{}";
    private volatile int consoleLogsThisMin = 0;
    private final AtomicLong consoleWindowStartMs = new AtomicLong(0L);
    private final AtomicInteger bootNumber = new AtomicInteger(1);

    private FlightRecorder(Context context) {
        this.appCtx = context.getApplicationContext();
        File dir = this.appCtx.getFilesDir();
        this.logFile = new File(dir, "diag_log.txt");
        this.prevLogFile = new File(dir, "diag_log.prev.txt");
        this.heartbeatFile = new File(dir, "diag_heartbeat.json");
        this.metaFile = new File(dir, "diag_meta.json");
        this.bootElapsedMs = SystemClock.elapsedRealtime();
        this.bootWallMs = System.currentTimeMillis();
        this.ioExec = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "FlightRecorderIO");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            }
        });
        runBootForensics();
    }

    public static FlightRecorder get(Context context) {
        FlightRecorder cur = instance;
        if (cur == null) {
            synchronized (FlightRecorder.class) {
                cur = instance;
                if (cur == null) {
                    cur = new FlightRecorder(context);
                    instance = cur;
                }
            }
        }
        return cur;
    }

    private String nowStamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
    }

    private long uptimeSec() {
        return Math.max(0L, (SystemClock.elapsedRealtime() - bootElapsedMs) / 1000L);
    }

    private void runBootForensics() {
        synchronized (fileLock) {
            long lastSeenExitTs = 0L;
            int prevBoots = 0;
            try {
                if (metaFile.exists()) {
                    JSONObject meta = new JSONObject(readSmallText(metaFile));
                    prevBoots = meta.optInt("bootCount", 0);
                    lastSeenExitTs = meta.optLong("lastOsExitTs", 0L);
                }
            } catch (Throwable ignored) {}
            int curBoot = prevBoots + 1;
            bootNumber.set(curBoot);

            // 1. Check previous heartbeat checkpoint for unclean exit (works on ALL APIs 23+, even LMK SIGKILL!)
            try {
                if (heartbeatFile.exists()) {
                    JSONObject prevHb = new JSONObject(readSmallText(heartbeatFile));
                    if (!prevHb.optBoolean("cleanExit", true)) {
                        long lastWall = prevHb.optLong("wallMs", 0L);
                        long deadGapSec = lastWall > 0 ? Math.max(0L, (bootWallMs - lastWall) / 1000L) : -1L;
                        prevHb.put("deadGapSec", deadGapSec);
                        lastUncleanExit = prevHb;
                        appendLineLocked("CRASH", "UNCLEAN_EXIT_DETECTED",
                            "prevBoot=#" + prevHb.optInt("boot", 0)
                            + " uptime=" + prevHb.optLong("uptimeSec", 0) + "s"
                            + " deadGap=" + deadGapSec + "s"
                            + " vmRss=" + prevHb.optLong("vmRssMb", -1) + "MB"
                            + " native=" + prevHb.optLong("nativeMb", -1) + "MB"
                            + " java=" + prevHb.optLong("javaMb", -1) + "MB"
                            + " avail=" + prevHb.optLong("availMb", -1) + "MB"
                            + " lowMem=" + prevHb.optBoolean("lowMem", false)
                            + " fds=" + prevHb.optInt("fds", -1)
                            + " threads=" + prevHb.optInt("threads", -1)
                            + " batt=" + prevHb.optInt("battPct", -1) + "%(" + prevHb.optString("plugged", "?") + "," + prevHb.optDouble("battTempC", -1) + "C)"
                            + " screenOn=" + prevHb.optBoolean("screenOn", true)
                            + " js=" + prevHb.optString("jsState", "{}"), true);
                    }
                }
            } catch (Throwable ignored) {}

            // 2. Gather Android 11+ OS Historical Process Exit Reasons (ApplicationExitInfo)
            long newestExitTs = lastSeenExitTs;
            JSONArray exitArr = new JSONArray();
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    ActivityManager am = (ActivityManager) appCtx.getSystemService(Context.ACTIVITY_SERVICE);
                    if (am != null) {
                        List<ApplicationExitInfo> infos = am.getHistoricalProcessExitReasons(appCtx.getPackageName(), 0, 10);
                        if (infos != null) {
                            for (ApplicationExitInfo info : infos) {
                                JSONObject o = new JSONObject();
                                long ts = info.getTimestamp();
                                o.put("ts", ts);
                                o.put("time", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(ts)));
                                o.put("reasonCode", info.getReason());
                                o.put("reason", exitReasonName(info.getReason()));
                                o.put("status", info.getStatus());
                                o.put("importance", info.getImportance());
                                o.put("pssMb", info.getPss() / 1024L);
                                o.put("rssMb", info.getRss() / 1024L);
                                o.put("description", info.getDescription() != null ? info.getDescription() : "");
                                exitArr.put(o);
                                if (ts > lastSeenExitTs) {
                                    if (ts > newestExitTs) newestExitTs = ts;
                                    appendLineLocked("CRASH", "OS_EXIT_INFO",
                                        "at=" + o.optString("time")
                                        + " reason=" + o.optString("reason")
                                        + " status=" + info.getStatus()
                                        + " pss=" + (info.getPss() / 1024L) + "MB"
                                        + " rss=" + (info.getRss() / 1024L) + "MB"
                                        + " desc=" + o.optString("description"), true);
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
            osExitHistory = exitArr;

            // 3. Record environment header
            envSummary = buildEnvironmentSummary(curBoot);
            appendLineLocked("LIFECYCLE", "BOOT", envSummary, true);

            // Persist updated meta
            try {
                JSONObject meta = new JSONObject();
                meta.put("bootCount", curBoot);
                meta.put("lastOsExitTs", newestExitTs);
                writeAtomicText(metaFile, meta.toString());
            } catch (Throwable ignored) {}
        }
        writeHeartbeat(false, 0, 0);
    }

    private String buildEnvironmentSummary(int curBoot) {
        StringBuilder sb = new StringBuilder();
        sb.append("boot=#").append(curBoot);
        sb.append(" app=").append(getAppVersion());
        sb.append(" device=").append(Build.MANUFACTURER).append(" ").append(Build.MODEL);
        sb.append(" android=").append(Build.VERSION.RELEASE).append("(API ").append(Build.VERSION.SDK_INT).append(")");
        sb.append(" abi=").append(Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?");
        try {
            ActivityManager am = (ActivityManager) appCtx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                sb.append(" totalRam=").append(mi.totalMem / (1024L * 1024L)).append("MB");
                sb.append(" lowRamDev=").append(am.isLowRamDevice());
            }
        } catch (Throwable ignored) {}
        sb.append(" webView=").append(getWebViewVersion());
        sb.append(" ignoreBattOpt=").append(isIgnoringBatteryOptimizations());
        return sb.toString();
    }

    private String getAppVersion() {
        try {
            PackageInfo pi = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0);
            return pi.versionName + "(" + pi.versionCode + ")";
        } catch (Throwable e) {
            return "?";
        }
    }

    private String getWebViewVersion() {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                PackageInfo pi = WebView.getCurrentWebViewPackage();
                if (pi != null) return pi.packageName + "/" + pi.versionName;
            }
            String[] pkgs = {"com.google.android.webview", "com.android.webview", "com.android.chrome"};
            PackageManager pm = appCtx.getPackageManager();
            for (String p : pkgs) {
                try {
                    PackageInfo pi = pm.getPackageInfo(p, 0);
                    if (pi != null) return p + "/" + pi.versionName;
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return "unknown";
    }

    public boolean isIgnoringBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(appCtx.getPackageName());
        } catch (Throwable e) {
            return false;
        }
    }

    private static String exitReasonName(int reason) {
        switch (reason) {
            case 1: return "EXIT_SELF";
            case 2: return "SIGNALED";
            case 3: return "LOW_MEMORY(LMK)";
            case 4: return "CRASH_JAVA";
            case 5: return "CRASH_NATIVE";
            case 6: return "ANR";
            case 7: return "INITIALIZATION_FAILURE";
            case 8: return "PERMISSION_CHANGE";
            case 9: return "EXCESSIVE_RESOURCE_USAGE";
            case 10: return "USER_REQUESTED";
            case 11: return "USER_STOPPED";
            case 12: return "DEPENDENCY_DIED";
            case 13: return "OTHER";
            case 14: return "FREEZER";
            default: return "REASON_" + reason;
        }
    }

    public static String trimLevelName(int level) {
        switch (level) {
            case 5: return "RUNNING_MODERATE(5)";
            case 10: return "RUNNING_LOW(10)";
            case 15: return "RUNNING_CRITICAL(15)";
            case 20: return "UI_HIDDEN(20)";
            case 40: return "BACKGROUND(40)";
            case 60: return "MODERATE(60)";
            case 80: return "COMPLETE(80)";
            default: return "LEVEL_" + level;
        }
    }

    public void updateJsState(String jsonState) {
        if (jsonState != null && jsonState.length() < 1024) {
            lastJsStateJson = jsonState;
        }
    }

    public void log(final String category, final String tag, final String message) {
        ioExec.execute(() -> {
            synchronized (fileLock) {
                appendLineLocked(category, tag, message, false);
            }
        });
    }

    public void logSync(final String category, final String tag, final String message) {
        synchronized (fileLock) {
            appendLineLocked(category, tag, message, true);
        }
    }

    public void logConsole(String level, String msg, int lineNum) {
        long now = SystemClock.elapsedRealtime();
        long win = consoleWindowStartMs.get();
        if (now - win > 60_000L) {
            consoleWindowStartMs.set(now);
            consoleLogsThisMin = 0;
        }
        if (consoleLogsThisMin >= 25) return;
        consoleLogsThisMin++;
        log("WEBVIEW", "CONSOLE_" + level, "L" + lineNum + ": " + sanitize(msg, 280));
    }

    public void logExceptionSync(String tag, Throwable t) {
        StringWriter sw = new StringWriter();
        if (t != null) t.printStackTrace(new PrintWriter(sw));
        String stack = sw.toString();
        if (stack.length() > 2400) stack = stack.substring(0, 2400) + "...";
        JSONObject snap = collectMetrics(0, 0);
        logSync("CRASH", tag, "snap=" + snap.toString() + " | " + stack.replace('\n', ' '));
    }

    public void writeHeartbeatAsync(final boolean cleanExit, final int httpActive, final int httpQueued) {
        ioExec.execute(() -> writeHeartbeat(cleanExit, httpActive, httpQueued));
    }

    public void writeHeartbeat(boolean cleanExit, int httpActive, int httpQueued) {
        try {
            JSONObject snap = collectMetrics(httpActive, httpQueued);
            snap.put("cleanExit", cleanExit);
            synchronized (fileLock) {
                writeAtomicText(heartbeatFile, snap.toString());
            }
        } catch (Throwable ignored) {}
    }

    public void logPeriodicSnapshot(int httpActive, int httpQueued) {
        ioExec.execute(() -> {
            try {
                JSONObject snap = collectMetrics(httpActive, httpQueued);
                snap.put("cleanExit", false);
                synchronized (fileLock) {
                    writeAtomicText(heartbeatFile, snap.toString());
                    appendLineLocked("HEALTH", "SNAPSHOT",
                        "rss=" + snap.optLong("vmRssMb", -1) + "MB"
                        + " peak=" + snap.optLong("vmPeakMb", -1) + "MB"
                        + " native=" + snap.optLong("nativeMb", -1) + "MB"
                        + " java=" + snap.optLong("javaMb", -1) + "/" + snap.optLong("javaMaxMb", -1) + "MB"
                        + " avail=" + snap.optLong("availMb", -1) + "MB"
                        + " lowMem=" + snap.optBoolean("lowMem", false)
                        + " fds=" + snap.optInt("fds", -1) + "/" + snap.optInt("fdLimit", -1)
                        + " threads=" + snap.optInt("threads", -1)
                        + " http=" + httpActive + "a/" + httpQueued + "q"
                        + " batt=" + snap.optInt("battPct", -1) + "%(" + snap.optString("plugged", "?") + "," + snap.optDouble("battTempC", -1) + "C)"
                        + " screen=" + snap.optBoolean("screenOn", true)
                        + " js=" + lastJsStateJson, false);
                }
            } catch (Throwable ignored) {}
        });
    }

    public JSONObject collectMetrics(int httpActive, int httpQueued) {
        JSONObject o = new JSONObject();
        try {
            o.put("boot", bootNumber.get());
            o.put("wallMs", System.currentTimeMillis());
            o.put("time", nowStamp());
            o.put("uptimeSec", uptimeSec());

            // Java heap
            Runtime rt = Runtime.getRuntime();
            long javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
            long javaMaxMb = rt.maxMemory() / (1024L * 1024L);
            o.put("javaMb", javaUsedMb);
            o.put("javaMaxMb", javaMaxMb);
            o.put("nativeMb", Debug.getNativeHeapAllocatedSize() / (1024L * 1024L));

            // System RAM
            ActivityManager am = (ActivityManager) appCtx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                o.put("availMb", mi.availMem / (1024L * 1024L));
                o.put("totalRamMb", mi.totalMem / (1024L * 1024L));
                o.put("lowMem", mi.lowMemory);
                o.put("lowRamDevice", am.isLowRamDevice());
            }

            // /proc/self/status -> VmRSS, VmPeak, Threads
            long vmRssKb = -1, vmPeakKb = -1;
            int threads = -1;
            try (BufferedReader br = new BufferedReader(new FileReader("/proc/self/status"))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("VmRSS:")) vmRssKb = parseFirstLong(line);
                    else if (line.startsWith("VmPeak:")) vmPeakKb = parseFirstLong(line);
                    else if (line.startsWith("Threads:")) threads = (int) parseFirstLong(line);
                }
            } catch (Throwable ignored) {}
            o.put("vmRssMb", vmRssKb >= 0 ? vmRssKb / 1024L : -1);
            o.put("vmPeakMb", vmPeakKb >= 0 ? vmPeakKb / 1024L : -1);
            o.put("threads", threads);

            // Open FDs + limit
            int fdCount = -1;
            try {
                File[] fds = new File("/proc/self/fd").listFiles();
                if (fds != null) fdCount = fds.length;
            } catch (Throwable ignored) {}
            o.put("fds", fdCount);
            o.put("fdLimit", readFdSoftLimit());

            // Battery & charging
            int battPct = -1;
            double tempC = -1;
            String plugged = "unknown";
            try {
                Intent b = appCtx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (b != null) {
                    int lvl = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                    int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                    if (lvl >= 0 && scale > 0) battPct = (lvl * 100) / scale;
                    int tempTenths = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1000);
                    if (tempTenths > -500) tempC = Math.round(tempTenths) / 10.0;
                    int pl = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                    plugged = pl == BatteryManager.BATTERY_PLUGGED_AC ? "AC"
                        : pl == BatteryManager.BATTERY_PLUGGED_USB ? "USB"
                        : pl == BatteryManager.BATTERY_PLUGGED_WIRELESS ? "WIRELESS" : "BATTERY";
                }
            } catch (Throwable ignored) {}
            o.put("battPct", battPct);
            o.put("battTempC", tempC);
            o.put("plugged", plugged);

            // Screen interactive
            boolean screenOn = true;
            try {
                PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
                if (pm != null) screenOn = pm.isInteractive();
            } catch (Throwable ignored) {}
            o.put("screenOn", screenOn);
            o.put("ignoreBattOpt", isIgnoringBatteryOptimizations());
            o.put("httpActive", httpActive);
            o.put("httpQueued", httpQueued);
            o.put("jsState", lastJsStateJson);
        } catch (Throwable ignored) {}
        return o;
    }

    public JSONObject buildDiagnosticsPayload(int httpActive, int httpQueued) {
        JSONObject out = new JSONObject();
        try {
            out.put("env", envSummary);
            out.put("live", collectMetrics(httpActive, httpQueued));
            out.put("lastUncleanExit", lastUncleanExit != null ? lastUncleanExit : JSONObject.NULL);
            out.put("osExitHistory", osExitHistory);
            JSONArray lines = new JSONArray();
            List<String> recent = readRecentLines(250);
            for (String s : recent) lines.put(s);
            out.put("events", lines);
        } catch (Throwable ignored) {}
        return out;
    }

    public String readRawLogs() {
        StringBuilder sb = new StringBuilder();
        synchronized (fileLock) {
            if (prevLogFile.exists()) {
                sb.append("=== PREVIOUS LOG ===\n");
                sb.append(readSmallText(prevLogFile)).append("\n");
            }
            sb.append("=== CURRENT LOG ===\n");
            if (logFile.exists()) sb.append(readSmallText(logFile));
        }
        return sb.toString();
    }

    public void clearLogs() {
        synchronized (fileLock) {
            try { if (prevLogFile.exists()) prevLogFile.delete(); } catch (Throwable ignored) {}
            try { if (logFile.exists()) logFile.delete(); } catch (Throwable ignored) {}
            lastUncleanExit = null;
            appendLineLocked("LIFECYCLE", "LOGS_CLEARED", envSummary, true);
        }
    }

    private List<String> readRecentLines(int maxLines) {
        List<String> all = new ArrayList<>();
        synchronized (fileLock) {
            appendFileLines(prevLogFile, all);
            appendFileLines(logFile, all);
        }
        if (all.size() <= maxLines) return all;
        return all.subList(all.size() - maxLines, all.size());
    }

    private void appendFileLines(File f, List<String> dest) {
        if (!f.exists()) return;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) dest.add(line);
        } catch (Throwable ignored) {}
    }

    private void appendLineLocked(String category, String tag, String msg, boolean fsync) {
        try {
            if (logFile.exists() && logFile.length() >= MAX_LOG_BYTES) {
                try { if (prevLogFile.exists()) prevLogFile.delete(); } catch (Throwable ignored) {}
                logFile.renameTo(prevLogFile);
            }
            String line = nowStamp() + " [+" + uptimeSec() + "s] [" + category + "] [" + tag + "] " + sanitize(msg, 1200) + "\n";
            try (FileOutputStream fos = new FileOutputStream(logFile, true);
                 OutputStreamWriter osw = new OutputStreamWriter(fos, "UTF-8")) {
                osw.write(line);
                osw.flush();
                if (fsync) {
                    try { fos.getFD().sync(); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    private void writeAtomicText(File target, String content) {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(content.getBytes("UTF-8"));
            fos.flush();
        } catch (Throwable e) {
            return;
        }
        if (!tmp.renameTo(target)) {
            try { target.delete(); tmp.renameTo(target); } catch (Throwable ignored) {}
        }
    }

    private String readSmallText(File f) {
        if (!f.exists()) return "";
        StringBuilder sb = new StringBuilder();
        try (InputStream is = new FileInputStream(f);
             BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"))) {
            char[] buf = new char[4096];
            int n;
            while ((n = br.read(buf)) != -1) sb.append(buf, 0, n);
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    private static int readFdSoftLimit() {
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/self/limits"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("Max open files")) {
                    return (int) parseFirstLong(line);
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static long parseFirstLong(String s) {
        if (s == null) return -1L;
        int i = 0, len = s.length();
        while (i < len && !Character.isDigit(s.charAt(i))) i++;
        if (i >= len) return -1L;
        long val = 0;
        while (i < len && Character.isDigit(s.charAt(i))) {
            val = val * 10 + (s.charAt(i) - '0');
            i++;
        }
        return val;
    }

    private static String sanitize(String s, int maxLen) {
        if (s == null) return "";
        String clean = s.replace('\r', ' ').replace('\n', ' ').trim();
        return clean.length() > maxLen ? clean.substring(0, maxLen) + "..." : clean;
    }
}
