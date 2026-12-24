package com.mascagni.kitchenhub;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.os.SystemClock;
import android.util.Base64;
import fi.iki.elonen.NanoHTTPD;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Provider;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Collection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.conscrypt.Conscrypt;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class KitchenHttpServer extends NanoHTTPD {
    private static volatile OkHttpClient sharedBaseHttp = null;
    private static final Object HTTP_INIT_LOCK = new Object();

    private final Context ctx;
    private final AssetManager assets;
    private final FlightRecorder diag;
    private final OkHttpClient http;
    private final OkHttpClient streamHttp;
    private final File ttsCacheDir;
    private final File parksCacheDir;
    private final File scaledPhotosCacheDir;
    private final File userPhotosDir;
    private String geminiApiKey = "";
    private final Map<String, int[]> photoDimCache = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor httpPool;
    private final AtomicReference<Closeable> activeStreamRef = new AtomicReference<>(null);

    private final Object weatherLock = new Object();
    private volatile long weatherTs = 0;
    private volatile String weatherJson = null;

    private static final String[] SOMA_HOSTS = {
        "ice6.somafm.com", "ice4.somafm.com", "ice2.somafm.com", "ice5.somafm.com"
    };
    private static final Map<String, String> SOMA_SLUGS = new HashMap<>();
    static {
        SOMA_SLUGS.put("holiday", "christmas-128-mp3");
        SOMA_SLUGS.put("rock", "indiepop-128-mp3");
        SOMA_SLUGS.put("eighties", "poptron-128-mp3");
        SOMA_SLUGS.put("alt80s", "u80s-128-mp3");
        SOMA_SLUGS.put("lofi", "groovesalad-128-mp3");
        SOMA_SLUGS.put("jazz", "sonicuniverse-128-mp3");
        SOMA_SLUGS.put("acoustic", "folkfwd-128-mp3");
    }

    private static final String[][] NATIONAL_PARKS = {
        {"Grand Canyon", "https://upload.wikimedia.org/wikipedia/commons/thumb/3/31/Canyon_River_Tree_%28165872763%29.jpeg/1280px-Canyon_River_Tree_%28165872763%29.jpeg"},
        {"Yosemite", "https://upload.wikimedia.org/wikipedia/commons/thumb/1/13/Tunnel_View%2C_Yosemite_Valley%2C_Yosemite_NP_-_Diliff.jpg/1280px-Tunnel_View%2C_Yosemite_Valley%2C_Yosemite_NP_-_Diliff.jpg"},
        {"Mount Rushmore", "https://upload.wikimedia.org/wikipedia/commons/thumb/8/87/Mount_Rushmore_detail_view_%28100MP%29.jpg/1280px-Mount_Rushmore_detail_view_%28100MP%29.jpg"},
        {"Yellowstone", "https://upload.wikimedia.org/wikipedia/commons/thumb/8/89/Grand_Prismatic_Spring_2013.jpg/1280px-Grand_Prismatic_Spring_2013.jpg"},
        {"Zion", "https://upload.wikimedia.org/wikipedia/commons/thumb/1/10/Zion_angels_landing_view.jpg/1280px-Zion_angels_landing_view.jpg"},
        {"Glacier", "https://upload.wikimedia.org/wikipedia/commons/thumb/5/51/St._Mary_Lake%2C_Glacier_National_Park%2C_Montana.jpg/1280px-St._Mary_Lake%2C_Glacier_National_Park%2C_Montana.jpg"},
        {"Grand Teton", "https://upload.wikimedia.org/wikipedia/commons/thumb/d/d0/Barns_grand_tetons.jpg/1280px-Barns_grand_tetons.jpg"},
        {"Arches", "https://upload.wikimedia.org/wikipedia/commons/thumb/f/f0/Delicate_Arch_La_Sal_Mountains.jpg/1280px-Delicate_Arch_La_Sal_Mountains.jpg"},
        {"Bryce Canyon", "https://upload.wikimedia.org/wikipedia/commons/thumb/c/c3/Bryce_Canyon_Hoodoos_Amphitheater.jpg/1280px-Bryce_Canyon_Hoodoos_Amphitheater.jpg"},
        {"Acadia", "https://upload.wikimedia.org/wikipedia/commons/thumb/9/93/Bass_Harbor_Head_Light_Station_2016.jpg/1280px-Bass_Harbor_Head_Light_Station_2016.jpg"},
        {"Rocky Mountain", "https://upload.wikimedia.org/wikipedia/commons/thumb/1/1b/Bierstadt_Lake_Rocky_Mountain_National_Park.jpg/1280px-Bierstadt_Lake_Rocky_Mountain_National_Park.jpg"},
        {"Great Smoky Mountains", "https://upload.wikimedia.org/wikipedia/commons/thumb/f/f1/Clingmans_Dome_View.jpg/1280px-Clingmans_Dome_View.jpg"},
        {"Sequoia", "https://upload.wikimedia.org/wikipedia/commons/thumb/2/2c/General_Sherman_Tree_2013.jpg/1280px-General_Sherman_Tree_2013.jpg"},
        {"Olympic", "https://upload.wikimedia.org/wikipedia/commons/thumb/a/a8/Hoh_Rain_Forest_Maple_Grove.jpg/1280px-Hoh_Rain_Forest_Maple_Grove.jpg"}
    };

    private X509TrustManager loadModernTrustManager() {
        try (InputStream is = assets.open("roots.pem")) {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certs = cf.generateCertificates(is);
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            int idx = 0;
            for (Certificate c : certs) {
                ks.setCertificateEntry("ca_" + (idx++), c);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager) return (X509TrustManager) tm;
            }
        } catch (Throwable ignored) {}
        try {
            return Conscrypt.getDefaultX509TrustManager();
        } catch (Throwable ignored) {}
        return null;
    }

    private OkHttpClient getSharedBaseHttp() {
        OkHttpClient existing = sharedBaseHttp;
        if (existing != null) return existing;
        synchronized (HTTP_INIT_LOCK) {
            existing = sharedBaseHttp;
            if (existing != null) return existing;
            OkHttpClient.Builder b = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true);
            try {
                X509TrustManager tm = loadModernTrustManager();
                if (tm != null) {
                    Provider p = Conscrypt.newProvider();
                    SSLContext sc = SSLContext.getInstance("TLS", p);
                    sc.init(null, new TrustManager[]{tm}, null);
                    b.sslSocketFactory(sc.getSocketFactory(), tm);
                }
            } catch (Throwable ignored) {}
            existing = b.build();
            sharedBaseHttp = existing;
            return existing;
        }
    }

    public KitchenHttpServer(Context context, int port) {
        this(context, port, FlightRecorder.get(context));
    }

    public KitchenHttpServer(Context context, int port, FlightRecorder diag) {
        super(port);
        this.ctx = context.getApplicationContext();
        this.assets = this.ctx.getAssets();
        this.diag = diag != null ? diag : FlightRecorder.get(this.ctx);
        this.http = getSharedBaseHttp();
        // Share connection pool & dispatcher with base client; enforce 20s readTimeout so dead radio streams never pin threads forever
        this.streamHttp = this.http.newBuilder().readTimeout(20, TimeUnit.SECONDS).build();

        this.ttsCacheDir = new File(ctx.getCacheDir(), "tts");
        this.parksCacheDir = new File(ctx.getCacheDir(), "parks");
        this.scaledPhotosCacheDir = new File(ctx.getCacheDir(), "photo_scaled");
        this.userPhotosDir = new File(ctx.getFilesDir(), "user_photos");
        ttsCacheDir.mkdirs();
        parksCacheDir.mkdirs();
        scaledPhotosCacheDir.mkdirs();
        userPhotosDir.mkdirs();

        // 16 core / 48 max daemon threads with tiny queue (16) so workers scale immediately and NEVER freeze the accept thread!
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
            16, 48, 30L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(16),
            new ThreadFactory() {
                private int idx = 0;
                @Override public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "KitchenHttp-" + (++idx));
                    t.setDaemon(true);
                    return t;
                }
            },
            new RejectedExecutionHandler() {
                @Override public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
                    if (KitchenHttpServer.this.diag != null) {
                        KitchenHttpServer.this.diag.log("HTTP", "POOL_REJECTED",
                            "active=" + executor.getActiveCount() + " queued=" + executor.getQueue().size());
                    }
                    if (r instanceof ClientHandler) {
                        try { ((ClientHandler) r).close(); } catch (Throwable ignored) {}
                    }
                }
            }
        );
        pool.allowCoreThreadTimeOut(true);
        this.httpPool = pool;
        final Set<ClientHandler> running = Collections.newSetFromMap(new ConcurrentHashMap<ClientHandler, Boolean>());
        setAsyncRunner(new AsyncRunner() {
            @Override
            public void closeAll() {
                for (ClientHandler ch : running) {
                    try { ch.close(); } catch (Throwable ignored) {}
                }
                running.clear();
            }
            @Override
            public void closed(ClientHandler clientHandler) {
                running.remove(clientHandler);
            }
            @Override
            public void exec(ClientHandler code) {
                running.add(code);
                try {
                    httpPool.execute(code);
                } catch (Throwable t) {
                    running.remove(code);
                    try { code.close(); } catch (Throwable ignored) {}
                }
            }
        });

        loadConfig();
        // Pre-warm bundled photo header dimensions in background so /api/photos returns in <20ms on first load
        Thread warmThread = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String[] bundled = assets.list("photos");
                    if (bundled != null) {
                        for (String n : bundled) {
                            readImageDimsFromAsset(n, "a:" + n);
                        }
                    }
                } catch (Throwable ignored) {}
            }
        }, "PhotoDimPrewarm");
        warmThread.setDaemon(true);
        warmThread.setPriority(Thread.MIN_PRIORITY);
        warmThread.start();
    }

    public int getActiveWorkerCount() {
        return httpPool != null ? httpPool.getActiveCount() : 0;
    }

    public int getQueuedTaskCount() {
        return httpPool != null ? httpPool.getQueue().size() : 0;
    }

    private void cancelActiveStream() {
        Closeable prev = activeStreamRef.getAndSet(null);
        if (prev != null) {
            try { prev.close(); } catch (Throwable ignored) {}
        }
    }

    @Override
    public void stop() {
        cancelActiveStream();
        super.stop();
        try { httpPool.shutdownNow(); } catch (Throwable ignored) {}
        try { http.dispatcher().cancelAll(); } catch (Throwable ignored) {}
        try { http.connectionPool().evictAll(); } catch (Throwable ignored) {}
    }

    private void loadConfig() {
        try (InputStream is = assets.open("config.json")) {
            JSONObject obj = new JSONObject(readAllText(is));
            geminiApiKey = obj.optString("GEMINI_API_KEY", "");
        } catch (Exception ignored) {}
    }

    @Override
    public Response serve(IHTTPSession session) {
        String uri = session.getUri();
        if (uri == null) uri = "/";
        Method method = session.getMethod();
        Map<String, String> params = session.getParms();

        long t0 = SystemClock.elapsedRealtime();
        try {
            if (method == Method.GET && uri.equals("/api/health")) return jsonResponse(Response.Status.OK, "{\"ok\":true}");
            if (method == Method.GET && (uri.equals("/diagnostics") || uri.equals("/diagnostics.html"))) return serveAsset("web/diagnostics.html");
            if (method == Method.GET && uri.equals("/api/diagnostics")) return jsonResponse(Response.Status.OK, diag.buildDiagnosticsPayload(getActiveWorkerCount(), getQueuedTaskCount()).toString());
            if (method == Method.GET && uri.equals("/api/diagnostics/raw")) {
                Response r = newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", diag.readRawLogs());
                r.addHeader("Content-Disposition", "attachment; filename=\"countertop-diag.txt\"");
                r.addHeader("Cache-Control", "no-store");
                r.setKeepAlive(false);
                return r;
            }
            if (method == Method.POST && uri.equals("/api/diagnostics/clear")) {
                diag.clearLogs();
                return jsonResponse(Response.Status.OK, "{\"ok\":true}");
            }
            if (method == Method.GET && uri.equals("/api/weather")) return handleWeather();
            if (uri.equals("/api/stream/stop")) {
                cancelActiveStream();
                return jsonResponse(Response.Status.OK, "{\"ok\":true}");
            }
            if (method == Method.GET && uri.equals("/api/stream")) return handleStream(params.get("ch"));
            if (method == Method.GET && uri.equals("/api/tts")) return handleTts(session, params.get("text"));
            if (method == Method.POST && uri.equals("/api/ask")) return handleAsk(session, false);
            if (method == Method.POST && uri.equals("/api/ask-audio")) return handleAsk(session, true);
            if (method == Method.GET && uri.equals("/api/park-bg")) return handleParkBg();
            if (method == Method.GET && uri.equals("/api/theme-bg")) return handleThemeBg(params.get("name"));
            if (method == Method.GET && uri.equals("/api/weather-bg")) return handleWeatherBg(params.get("type"));
            if (method == Method.GET && uri.equals("/api/photos")) return handlePhotosList();
            if (method == Method.POST && uri.equals("/api/upload-photo")) return handleUploadPhoto(session, params.get("name"));
            if (method == Method.POST && uri.equals("/api/remove-photo")) return handleRemovePhoto(session);
            if (method == Method.GET && uri.equals("/api/device-info")) return handleDeviceInfo();
            if (method == Method.GET && uri.startsWith("/photos/")) return handlePhotoFile(session, uri.substring("/photos/".length()));
            if (method == Method.GET && uri.equals("/api/local-music")) return handleLocalMusicList();
            if (method == Method.GET && uri.startsWith("/local-music/")) return handleLocalMusicFile(session, uri.substring("/local-music/".length()));
            if (method == Method.GET && uri.equals("/api/news")) return handleNews();

            String assetPath = uri.equals("/") ? "web/index.html" : "web/" + uri.replaceFirst("^/+", "");
            return serveAsset(assetPath);
        } catch (Exception e) {
            if (diag != null) diag.log("HTTP", "SERVE_ERR", uri + " -> " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return jsonResponse(Response.Status.INTERNAL_ERROR, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        } finally {
            long dur = SystemClock.elapsedRealtime() - t0;
            if (dur > 5000L && !uri.equals("/api/stream") && diag != null) {
                diag.log("HTTP", "SLOW_REQ", uri + " took " + dur + "ms");
            }
        }
    }

    private Response handleWeather() {
        if (weatherJson != null && System.currentTimeMillis() - weatherTs < 10 * 60 * 1000) {
            return jsonResponse(Response.Status.OK, weatherJson);
        }
        synchronized (weatherLock) {
            if (weatherJson != null && System.currentTimeMillis() - weatherTs < 10 * 60 * 1000) {
                return jsonResponse(Response.Status.OK, weatherJson);
            }
            return fetchWeatherLocked();
        }
    }

    private Response fetchWeatherLocked() {
        try {
            String wUrl = "https://api.open-meteo.com/v1/forecast?latitude=34.0754&longitude=-84.2941&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m,is_day&daily=temperature_2m_max,temperature_2m_min,sunrise,sunset&temperature_unit=fahrenheit&wind_speed_unit=mph&timezone=America%2FNew_York";
            String aqUrl = "https://air-quality-api.open-meteo.com/v1/air-quality?latitude=34.0754&longitude=-84.2941&current=us_aqi";
            JSONObject w = new JSONObject(fetchText(wUrl));
            JSONObject cur = w.getJSONObject("current");
            JSONObject daily = w.getJSONObject("daily");
            int code = cur.optInt("weather_code", 0);

            String aqiLabel = "Good";
            try {
                JSONObject aq = new JSONObject(fetchText(aqUrl));
                int aqi = aq.getJSONObject("current").optInt("us_aqi", -1);
                if (aqi >= 0) {
                    aqiLabel = aqi <= 50 ? "Good (" + aqi + ")" : aqi <= 100 ? "Moderate (" + aqi + ")" : "Poor (" + aqi + ")";
                }
            } catch (Exception ignored) {}

            JSONArray alertsArr = new JSONArray();
            try {
                String nwsRaw = fetchText("https://api.weather.gov/alerts/active?point=34.0754,-84.2941");
                JSONObject nws = new JSONObject(nwsRaw);
                JSONArray feats = nws.optJSONArray("features");
                if (feats != null) {
                    for (int i = 0; i < Math.min(4, feats.length()); i++) {
                        JSONObject props = feats.getJSONObject(i).optJSONObject("properties");
                        if (props == null) continue;
                        JSONObject aObj = new JSONObject();
                        aObj.put("event", props.optString("event", "Weather Alert"));
                        aObj.put("severity", props.optString("severity", "Moderate"));
                        aObj.put("headline", props.optString("headline", props.optString("event", "")));
                        alertsArr.put(aObj);
                    }
                }
            } catch (Exception ignored) {}

            JSONArray wNewsArr = new JSONArray();
            try {
                String rss = fetchText("https://news.google.com/rss/search?q=(weather+OR+storm+OR+freeze+OR+winter+storm+OR+forecast)+(Atlanta+OR+Georgia+OR+US)&hl=en-US&gl=US&ceid=US:en");
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("<item>[\\s\\S]*?<title>(?:<!\\[CDATA\\[)?([\\s\\S]*?)(?:\\]\\]>)?<\\/title>", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(rss);
                while (m.find() && wNewsArr.length() < 5) {
                    String title = decodeEntities(m.group(1)).replaceAll("\\s+", " ").trim();
                    if (!title.isEmpty()) wNewsArr.put(title);
                }
            } catch (Exception ignored) {}

            JSONObject out = new JSONObject();
            out.put("city", "Alpharetta, GA");
            out.put("temp", Math.round(cur.optDouble("temperature_2m", 70)));
            out.put("high", Math.round(daily.getJSONArray("temperature_2m_max").optDouble(0, 75)));
            out.put("low", Math.round(daily.getJSONArray("temperature_2m_min").optDouble(0, 60)));
            out.put("wind", Math.round(cur.optDouble("wind_speed_10m", 0)));
            out.put("humidity", Math.round(cur.optDouble("relative_humidity_2m", 0)));
            out.put("aqi", aqiLabel);
            out.put("condition", weatherDesc(code));
            out.put("code", code);
            out.put("isDay", cur.optInt("is_day", 1));
            out.put("sunrise", daily.has("sunrise") ? daily.getJSONArray("sunrise").optString(0, "") : "");
            out.put("sunset", daily.has("sunset") ? daily.getJSONArray("sunset").optString(0, "") : "");
            out.put("alerts", alertsArr);
            out.put("weatherNews", wNewsArr);

            weatherJson = out.toString();
            weatherTs = System.currentTimeMillis();
            return jsonResponse(Response.Status.OK, weatherJson);
        } catch (Exception e) {
            if (weatherJson != null) return jsonResponse(Response.Status.OK, weatherJson);
            return jsonResponse(Response.Status.OK, "{\"city\":\"Alpharetta, GA\",\"temp\":\"--\",\"high\":\"--\",\"low\":\"--\",\"wind\":\"--\",\"humidity\":\"--\",\"aqi\":\"--\",\"condition\":\"Offline\",\"code\":0}");
        }
    }

    private String weatherDesc(int c) {
        switch (c) {
            case 0: return "Clear";
            case 1: return "Mostly Clear";
            case 2: return "Partly Cloudy";
            case 3: return "Overcast";
            case 45: case 48: return "Foggy";
            case 51: case 53: case 55: return "Drizzle";
            case 61: case 63: case 65: return "Rain";
            case 71: case 73: case 75: return "Snow";
            case 80: case 81: case 82: return "Showers";
            case 95: case 96: case 99: return "Storm";
            default: return "Fair";
        }
    }

    private static String decodeEntities(String s) {
        if (s == null) return "";
        return s.replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&#39;", "'")
                .replace("&#x27;", "'")
                .replace("&#X27;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&ndash;", "\u2013")
                .replace("&mdash;", "\u2014")
                .trim();
    }

    private final Object newsLock = new Object();
    private volatile long newsTs = 0;
    private volatile String newsJson = null;

    private Response handleNews() {
        if (newsJson != null && System.currentTimeMillis() - newsTs < 15 * 60 * 1000) {
            return jsonResponse(Response.Status.OK, newsJson);
        }
        synchronized (newsLock) {
            if (newsJson != null && System.currentTimeMillis() - newsTs < 15 * 60 * 1000) {
                return jsonResponse(Response.Status.OK, newsJson);
            }
            return fetchNewsLocked();
        }
    }

    private Response fetchNewsLocked() {
        try {
            String xml = fetchText("https://news.google.com/rss?hl=en-US&gl=US&ceid=US:en");
            JSONArray items = new JSONArray();
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("<item>[\\s\\S]*?<title>(?:<!\\[CDATA\\[)?([\\s\\S]*?)(?:\\]\\]>)?<\\/title>", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(xml);
            while (m.find() && items.length() < 10) {
                String title = decodeEntities(m.group(1)).replaceAll("\\s+", " ").trim();
                if (!title.isEmpty()) items.put(title);
            }
            JSONObject out = new JSONObject();
            out.put("headlines", items);
            newsJson = out.toString();
            newsTs = System.currentTimeMillis();
            return jsonResponse(Response.Status.OK, newsJson);
        } catch (Exception e) {
            if (newsJson != null) return jsonResponse(Response.Status.OK, newsJson);
            return jsonResponse(Response.Status.OK, "{\"headlines\":[]}");
        }
    }

    private volatile long techMp3Ts = 0;
    private volatile String techMp3Url = null;

    private String resolveLatestTechMp3() {
        if (techMp3Url != null && System.currentTimeMillis() - techMp3Ts < 30 * 60 * 1000) return techMp3Url;
        String[] feeds = {
            "https://video-api.wsj.com/podcast/rss/wsj/tech-news-briefing",
            "https://feeds.feedburner.com/DailyTechNewsShow",
            "https://feeds.twit.tv/twit.xml"
        };
        for (String feed : feeds) {
            try {
                String xml = fetchText(feed);
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("enclosure[^>]+url=\"([^\"]+)\"", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(xml);
                if (m.find()) {
                    techMp3Url = m.group(1).replace("&amp;", "&");
                    techMp3Ts = System.currentTimeMillis();
                    return techMp3Url;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private Response handleStream(String ch) {
        if (ch == null) ch = "lofi";
        String[] urls;
        if ("emergency".equals(ch)) {
            urls = new String[]{"https://wxradio.org/GA-Atlanta-KEC80"};
        } else if ("news".equals(ch)) {
            urls = new String[]{
                "https://playerservices.streamtheworld.com/api/livestream-redirect/WABEFM_HD1_SC.mp3",
                "https://playerservices.streamtheworld.com/api/livestream-redirect/WTOPFM.mp3"
            };
        } else if ("national".equals(ch)) {
            urls = new String[]{
                "https://playerservices.streamtheworld.com/api/livestream-redirect/WTOPFM.mp3",
                "https://live.amperwave.net/direct/audacy-winsammp3-imc"
            };
        } else if ("intl".equals(ch)) {
            urls = new String[]{"https://stream.live.vc.bbcmedia.co.uk/bbc_world_service"};
        } else if ("tech".equals(ch)) {
            String mp3 = resolveLatestTechMp3();
            urls = mp3 != null ? new String[]{mp3} : new String[]{"https://stream.live.vc.bbcmedia.co.uk/bbc_world_service"};
        } else {
            String slug = SOMA_SLUGS.containsKey(ch) ? SOMA_SLUGS.get(ch) : "groovesalad-128-mp3";
            urls = new String[SOMA_HOSTS.length];
            for (int i = 0; i < SOMA_HOSTS.length; i++) urls[i] = "https://" + SOMA_HOSTS[i] + "/" + slug;
        }

        // Abort any previously playing upstream stream immediately so old audio cannot bleed through
        cancelActiveStream();

        for (String target : urls) {
            try {
                Request req = new Request.Builder()
                    .url(target)
                    .header("User-Agent", "VLC/3.0.20 LibVLC/3.0.20")
                    .build();
                final Call call = streamHttp.newCall(req);
                final Closeable pendingCloser = new Closeable() {
                    @Override public void close() {
                        try { call.cancel(); } catch (Throwable ignored) {}
                    }
                };
                activeStreamRef.set(pendingCloser);
                final okhttp3.Response resp = call.execute();
                if (call.isCanceled()) {
                    try { resp.close(); } catch (Throwable ignored) {}
                    return newFixedLengthResponse(Response.Status.OK, "text/plain", "Stopped");
                }
                if (resp.isSuccessful() && resp.body() != null) {
                    String ct = resp.header("Content-Type", "audio/mpeg");
                    final AtomicBoolean closed = new AtomicBoolean(false);
                    final InputStream rawStream = resp.body().byteStream();
                    final Closeable streamCloser = new Closeable() {
                        @Override public void close() {
                            if (closed.compareAndSet(false, true)) {
                                try { call.cancel(); } catch (Throwable ignored) {}
                                try { rawStream.close(); } catch (Throwable ignored) {}
                                try { resp.close(); } catch (Throwable ignored) {}
                            }
                        }
                    };
                    if (!activeStreamRef.compareAndSet(pendingCloser, streamCloser)) {
                        // A newer stop or channel switch arrived while connecting
                        streamCloser.close();
                        return newFixedLengthResponse(Response.Status.OK, "text/plain", "Stopped");
                    }
                    InputStream wrapped = new FilterInputStream(rawStream) {
                        @Override public void close() throws IOException {
                            activeStreamRef.compareAndSet(streamCloser, null);
                            streamCloser.close();
                            try { super.close(); } catch (Throwable ignored) {}
                        }
                    };
                    Response r = newChunkedResponse(Response.Status.OK, ct, wrapped);
                    r.addHeader("Cache-Control", "no-store");
                    r.setKeepAlive(false);
                    return r;
                }
                activeStreamRef.compareAndSet(pendingCloser, null);
                resp.close();
            } catch (Exception ignored) {}
        }
        return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "Stream unavailable");
    }

    private Response handleTts(IHTTPSession session, String text) {
        if (text == null) text = "";
        String clean = text.replaceAll("\\s+", " ").trim();
        if (clean.length() > 190) clean = clean.substring(0, 190);
        if (clean.isEmpty()) return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "Empty");

        String key = md5("en-GB:" + clean);
        File f = new File(ttsCacheDir, key + ".mp3");
        try {
            byte[] data;
            if (f.exists() && f.length() > 0) {
                data = readFileBytes(f);
            } else {
                String url = "https://translate.google.com/translate_tts?ie=UTF-8&tl=en-GB&client=tw-ob&q=" + URLEncoder.encode(clean, "UTF-8");
                Request req = new Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                    .build();
                try (okhttp3.Response resp = http.newCall(req).execute()) {
                    if (!resp.isSuccessful() || resp.body() == null) {
                        return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "TTS error");
                    }
                    data = resp.body().bytes();
                }
                try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(data); }
            }
            return serveByteArrayWithRange(session, data, "audio/mpeg");
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "TTS error");
        }
    }

    private Response handleAsk(IHTTPSession session, boolean isAudio) {
        if (geminiApiKey == null || geminiApiKey.isEmpty()) {
            return jsonResponse(Response.Status.BAD_REQUEST, "{\"reply\":\"Gemini API key missing.\"}");
        }
        try {
            JSONArray userParts = new JSONArray();
            if (isAudio) {
                File voiceFile = new File(ctx.getCacheDir(), "voice_query.m4a");
                if (!voiceFile.exists() || voiceFile.length() < 500) {
                    return jsonResponse(Response.Status.BAD_REQUEST, "{\"reply\":\"I did not hear anything. Please tap Mic and speak.\"}");
                }
                String b64 = Base64.encodeToString(readFileBytes(voiceFile), Base64.NO_WRAP);
                userParts.put(new JSONObject().put("inline_data", new JSONObject().put("mime_type", "audio/mp4").put("data", b64)));
                userParts.put(new JSONObject().put("text", "Listen to the user's spoken request and answer concisely using the required JSON schema."));
            } else {
                Map<String, String> bodyMap = new HashMap<>();
                session.parseBody(bodyMap);
                String postData = bodyMap.get("postData");
                JSONObject reqObj = new JSONObject(postData != null ? postData : "{}");
                String prompt = reqObj.optString("prompt", "").trim();
                if (prompt.isEmpty()) return jsonResponse(Response.Status.BAD_REQUEST, "{\"reply\":\"Please ask a question.\"}");
                userParts.put(new JSONObject().put("text", prompt));
            }

            Calendar cal = Calendar.getInstance();
            String todayStr = new SimpleDateFormat("MMMM d, yyyy", Locale.US).format(cal.getTime());
            cal.add(Calendar.YEAR, -100);
            String hundredAgo = new SimpleDateFormat("MMMM d, yyyy", Locale.US).format(cal.getTime());

            String sys = "You are a crisp, polite British Kitchen Display Assistant. Today is " + todayStr + ".\n"
                + "Always respond with valid JSON matching this exact schema (no markdown fences):\n"
                + "{\"reply\":\"Short direct answer. Never repeat yourself or add unsolicited suggestions.\",\"timers\":[{\"label\":\"Pasta\",\"seconds\":480}],\"stopwatch\":null,\"recipe\":{\"title\":\"Name\",\"ingredients\":[\"...\"],\"steps\":[\"...\"]},\"story\":{\"title\":\"Title\",\"body\":\"Complete 3-5 sentence story.\"}}\n"
                + "Rules:\n"
                + "- If asked for a recipe, put the COMPLETE recipe in recipe and set reply to a brief 1-sentence confirmation.\n"
                + "- If asked for 100 years ago today (" + hundredAgo + "), Word of the Day, or a story/fact, put it in story AND reply.\n"
                + "- Only include timers/stopwatch if explicitly requested; otherwise [] and null.";

            String[] models = {"gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite-preview"};
            String lastErr = "Service unavailable";
            for (String model : models) {
                try {
                    JSONObject payload = new JSONObject();
                    payload.put("system_instruction", new JSONObject().put("parts", new JSONArray().put(new JSONObject().put("text", sys))));
                    payload.put("contents", new JSONArray().put(new JSONObject().put("role", "user").put("parts", userParts)));
                    payload.put("generationConfig", new JSONObject().put("responseMimeType", "application/json").put("temperature", 0.4));

                    String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent?key=" + URLEncoder.encode(geminiApiKey, "UTF-8");
                    Request req = new Request.Builder()
                        .url(url)
                        .post(RequestBody.create(payload.toString(), MediaType.parse("application/json; charset=utf-8")))
                        .build();
                    try (okhttp3.Response resp = http.newCall(req).execute()) {
                        String raw = resp.body() != null ? resp.body().string() : "";
                        if (resp.isSuccessful()) {
                            JSONObject data = new JSONObject(raw);
                            String text = data.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).optString("text", "");
                            JSONObject parsed;
                            try { parsed = new JSONObject(text); } catch (Exception ex) { parsed = new JSONObject().put("reply", text); }
                            JSONObject out = new JSONObject();
                            out.put("reply", parsed.optString("reply", "Done."));
                            out.put("timers", parsed.optJSONArray("timers") != null ? parsed.optJSONArray("timers") : new JSONArray());
                            out.put("stopwatch", parsed.isNull("stopwatch") ? JSONObject.NULL : parsed.optString("stopwatch", null));
                            out.put("recipe", parsed.isNull("recipe") ? JSONObject.NULL : parsed.optJSONObject("recipe"));
                            out.put("story", parsed.isNull("story") ? JSONObject.NULL : parsed.optJSONObject("story"));
                            return jsonResponse(Response.Status.OK, out.toString());
                        }
                        lastErr = "HTTP " + resp.code();
                    }
                } catch (Exception ex) {
                    lastErr = ex.getMessage();
                }
            }
            return jsonResponse(Response.Status.INTERNAL_ERROR, "{\"reply\":\"Gemini error: " + escapeJson(lastErr) + "\"}");
        } catch (Exception e) {
            return jsonResponse(Response.Status.BAD_REQUEST, "{\"reply\":\"Invalid request\"}");
        }
    }

    private Response handleParkBg() {
        int day = Calendar.getInstance().get(Calendar.DAY_OF_YEAR);
        String[] park = NATIONAL_PARKS[day % NATIONAL_PARKS.length];
        File f = new File(parksCacheDir, "park_" + (day % NATIONAL_PARKS.length) + ".jpg");
        try {
            if (f.exists() && f.length() > 1000) {
                return newFixedLengthResponse(Response.Status.OK, "image/jpeg", new FileInputStream(f), f.length());
            }
            Request req = new Request.Builder().url(park[1]).header("User-Agent", "KitchenHub/2.0").build();
            try (okhttp3.Response resp = http.newCall(req).execute()) {
                if (resp.isSuccessful() && resp.body() != null) {
                    byte[] bytes = resp.body().bytes();
                    try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(bytes); }
                    return newFixedLengthResponse(Response.Status.OK, "image/jpeg", new ByteArrayInputStream(bytes), bytes.length);
                }
            }
        } catch (Exception ignored) {}
        return serveAsset("web/assets/weather_cloudy.jpg");
    }

    private Response handleThemeBg(String name) {
        if (name != null) {
            String safe = name.toLowerCase(Locale.US).replaceAll("[^a-z0-9]", "");
            if (!safe.isEmpty() && !"parks".equals(safe)) {
                Response r = serveAsset("web/assets/bg_" + safe + ".jpg");
                if (r.getStatus() == Response.Status.OK) return r;
            }
        }
        return handleParkBg();
    }

    private Response handleWeatherBg(String type) {
        String safe = ("sunny".equals(type) || "rain".equals(type) || "snow".equals(type)
                || "night_clear".equals(type) || "night_cloudy".equals(type) || "twilight".equals(type))
                ? type : "cloudy";
        return serveAsset("web/assets/weather_" + safe + ".jpg");
    }

    // Auto-discover microSD card & internal storage roots on Android 6
    private java.util.List<File> getStorageRoots() {
        java.util.List<File> roots = new java.util.ArrayList<>();
        File storageDir = new File("/storage");
        File[] mounts = storageDir.listFiles();
        if (mounts != null) {
            for (File m : mounts) {
                if (m.isDirectory() && !m.getName().equals("self") && m.canRead()) {
                    roots.add(m);
                }
            }
        }
        File extSd = new File("/mnt/external_sd");
        if (extSd.isDirectory() && extSd.canRead()) roots.add(extSd);
        return roots;
    }

    private volatile Map<String, File> sdPhotoMap = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Map<String, File> sdMusicMap = new java.util.concurrent.ConcurrentHashMap<>();

    private boolean isMediaFile(String n) {
        String l = n.toLowerCase(Locale.US);
        return l.endsWith(".jpg") || l.endsWith(".jpeg") || l.endsWith(".png") || l.endsWith(".webp") || l.endsWith(".mp4");
    }

    private boolean isAudioFile(String n) {
        String l = n.toLowerCase(Locale.US);
        return l.endsWith(".mp3") || l.endsWith(".m4a") || l.endsWith(".wav") || l.endsWith(".ogg");
    }

    private void scanDirMedia(File dir, boolean audio, Map<String, File> targetMap) {
        if (dir == null || !dir.isDirectory() || !dir.canRead()) return;
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isFile() && f.length() > 0) {
                if (audio ? isAudioFile(f.getName()) : isMediaFile(f.getName())) {
                    targetMap.put("sd_" + f.getName(), f);
                }
            }
        }
    }

    private int[] readImageDimsFromFile(File f, String cacheKey) {
        int[] cached = photoDimCache.get(cacheKey);
        if (cached != null) return cached;
        if (f == null || !f.isFile()) return null;
        String lower = f.getName().toLowerCase(Locale.US);
        if (lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".webm") || lower.endsWith(".m4v")) return null;
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
            if (opts.outWidth > 0 && opts.outHeight > 0) {
                int w = opts.outWidth;
                int h = opts.outHeight;
                if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
                    try {
                        ExifInterface exif = new ExifInterface(f.getAbsolutePath());
                        int orient = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                        if (orient == ExifInterface.ORIENTATION_ROTATE_90 || orient == ExifInterface.ORIENTATION_ROTATE_270
                                || orient == ExifInterface.ORIENTATION_TRANSPOSE || orient == ExifInterface.ORIENTATION_TRANSVERSE) {
                            int tmp = w; w = h; h = tmp;
                        }
                    } catch (Throwable ignored) {}
                }
                int[] dims = new int[]{w, h};
                photoDimCache.put(cacheKey, dims);
                return dims;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private int[] readImageDimsFromAsset(String assetName, String cacheKey) {
        int[] cached = photoDimCache.get(cacheKey);
        if (cached != null) return cached;
        String lower = assetName.toLowerCase(Locale.US);
        if (lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".webm") || lower.endsWith(".m4v")) return null;
        try (InputStream is = assets.open("photos/" + assetName)) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(is, null, opts);
            if (opts.outWidth > 0 && opts.outHeight > 0) {
                int[] dims = new int[]{opts.outWidth, opts.outHeight};
                photoDimCache.put(cacheKey, dims);
                return dims;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void putDimJson(JSONObject dimsObj, String url, int[] d) {
        if (d == null || d.length < 2) return;
        try {
            JSONObject o = new JSONObject();
            o.put("w", d[0]);
            o.put("h", d[1]);
            o.put("portrait", d[1] > d[0] * 1.05);
            dimsObj.put(url, o);
        } catch (Exception ignored) {}
    }

    private Response handlePhotosList() {
        JSONArray arr = new JSONArray();
        JSONObject dimsObj = new JSONObject();
        Set<String> seenNames = new java.util.HashSet<>();
        // 1. Phone Wi-Fi uploaded photos (stored in userPhotosDir, newest first)
        try {
            File[] uploaded = userPhotosDir.listFiles();
            if (uploaded != null) {
                java.util.Arrays.sort(uploaded, new java.util.Comparator<File>() {
                    @Override public int compare(File a, File b) { return Long.compare(b.lastModified(), a.lastModified()); }
                });
                for (File f : uploaded) {
                    if (f.isFile() && f.length() > 0) {
                        String norm = f.getName().toLowerCase(Locale.US);
                        String stripped = norm.startsWith("wifi_") ? norm.substring(5) : norm;
                        if (!seenNames.add(norm)) continue;
                        seenNames.add(stripped);
                        String url = "/photos/" + URLEncoder.encode(f.getName(), "UTF-8").replace("+", "%20");
                        arr.put(url);
                        putDimJson(dimsObj, url, readImageDimsFromFile(f, "u:" + f.getName() + ":" + f.lastModified()));
                    }
                }
            }
        } catch (Exception ignored) {}

        // 2. Bundled APK family photos
        try {
            String[] bundled = assets.list("photos");
            if (bundled != null) {
                for (String n : bundled) {
                    String norm = n.toLowerCase(Locale.US);
                    if (!seenNames.add(norm)) continue;
                    String url = "/photos/" + URLEncoder.encode(n, "UTF-8").replace("+", "%20");
                    arr.put(url);
                    putDimJson(dimsObj, url, readImageDimsFromAsset(n, "a:" + n));
                }
            }
        } catch (Exception ignored) {}

        // Also scan SD card folders (KitchenHub/Photos, Photos, Pictures, root)
        Map<String, File> freshSdPhotos = new java.util.concurrent.ConcurrentHashMap<>();
        String[] subPaths = {"KitchenHub/Photos", "KitchenHub/photos", "Photos", "Pictures", ""};
        for (File root : getStorageRoots()) {
            // Skip internal emulated root to avoid random app caches unless inside KitchenHub/Photos
            boolean isEmulated = root.getName().equals("emulated");
            if (isEmulated) {
                scanDirMedia(new File(root, "0/KitchenHub/Photos"), false, freshSdPhotos);
                continue;
            }
            for (String sub : subPaths) {
                File dir = sub.isEmpty() ? root : new File(root, sub);
                scanDirMedia(dir, false, freshSdPhotos);
            }
        }
        sdPhotoMap = freshSdPhotos;
        for (Map.Entry<String, File> entry : freshSdPhotos.entrySet()) {
            try {
                File sf = entry.getValue();
                if (sf == null || !seenNames.add(sf.getName().toLowerCase(Locale.US))) continue;
                String url = "/photos/" + URLEncoder.encode(entry.getKey(), "UTF-8").replace("+", "%20");
                arr.put(url);
                putDimJson(dimsObj, url, readImageDimsFromFile(sf, "s:" + entry.getKey() + ":" + sf.lastModified()));
            } catch (Exception ignored) {}
        }

        try {
            JSONObject resp = new JSONObject();
            resp.put("photos", arr);
            resp.put("dims", dimsObj);
            return jsonResponse(Response.Status.OK, resp.toString());
        } catch (Exception e) {
            return jsonResponse(Response.Status.OK, "{\"photos\":[]}");
        }
    }

    private String getDeviceLanIp() {
        String best = null;
        int bestScore = -999;
        try {
            java.util.Enumeration<java.net.NetworkInterface> nics = java.net.NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                java.net.NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) continue;
                String nName = nic.getName() != null ? nic.getName().toLowerCase(Locale.US) : "";
                java.util.Enumeration<java.net.InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress addr = addrs.nextElement();
                    if (addr instanceof java.net.Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (ip == null || ip.startsWith("169.254.")) continue;
                        int score = 10;
                        if (nName.startsWith("wlan")) score += 20;
                        if (ip.startsWith("192.168.")) score += 10;
                        else if (ip.startsWith("10.")) score += 5;
                        if (score > bestScore) { bestScore = score; best = ip; }
                    }
                }
            }
        } catch (Exception ignored) {}
        return best != null ? best : "127.0.0.1";
    }

    private Response handleDeviceInfo() {
        try {
            String ip = getDeviceLanIp();
            int port = getListeningPort();
            if (port <= 0) port = 8080;
            JSONObject obj = new JSONObject();
            obj.put("ip", ip);
            obj.put("port", port);
            obj.put("uploadUrl", "http://" + ip + ":" + port + "/upload.html");
            obj.put("diagnosticsUrl", "http://" + ip + ":" + port + "/diagnostics");
            return jsonResponse(Response.Status.OK, obj.toString());
        } catch (Exception e) {
            return jsonResponse(Response.Status.OK, "{\"ip\":\"127.0.0.1\",\"port\":8080,\"uploadUrl\":\"http://127.0.0.1:8080/upload.html\"}");
        }
    }

    private Response handleUploadPhoto(IHTTPSession session, String rawName) {
        try {
            String baseRaw = (rawName != null && !rawName.isEmpty()) ? new File(rawName).getName() : "photo.jpg";
            String cleaned = baseRaw.replaceAll("[^a-zA-Z0-9._-]", "_");
            int dot = cleaned.lastIndexOf('.');
            String ext = (dot >= 0 ? cleaned.substring(dot) : ".jpg").toLowerCase(Locale.US);
            if (!ext.equals(".jpg") && !ext.equals(".jpeg") && !ext.equals(".png") && !ext.equals(".webp")
                    && !ext.equals(".gif") && !ext.equals(".mp4") && !ext.equals(".mov") && !ext.equals(".webm") && !ext.equals(".m4v")) {
                return jsonResponse(Response.Status.BAD_REQUEST, "{\"ok\":false,\"error\":\"Unsupported file type\"}");
            }
            String stem = (dot > 0 ? cleaned.substring(0, dot) : "photo");
            if (stem.length() > 60) stem = stem.substring(0, 60);
            String finalName = stem + ext;
            File dest = new File(userPhotosDir, finalName);
            if (dest.exists()) {
                finalName = stem + "_" + Long.toString(System.currentTimeMillis(), 36) + ext;
                dest = new File(userPhotosDir, finalName);
            }

            long contentLen = -1;
            String clHeader = session.getHeaders().get("content-length");
            if (clHeader != null) {
                try { contentLen = Long.parseLong(clHeader.trim()); } catch (Exception ignored) {}
            }
            long maxBytes = 40L * 1024L * 1024L;
            if (contentLen <= 0) {
                return jsonResponse(Response.Status.BAD_REQUEST, "{\"ok\":false,\"error\":\"Missing Content-Length\"}");
            }
            if (contentLen > maxBytes) {
                return jsonResponse(Response.Status.BAD_REQUEST, "{\"ok\":false,\"error\":\"File exceeds 40 MB limit\"}");
            }

            InputStream in = session.getInputStream();
            long written = 0;
            byte[] buf = new byte[16384];
            try (FileOutputStream fos = new FileOutputStream(dest)) {
                while (written < contentLen) {
                    int toRead = (int) Math.min(buf.length, contentLen - written);
                    int r = in.read(buf, 0, toRead);
                    if (r <= 0) break;
                    written += r;
                    if (written > maxBytes) {
                        throw new IOException("File exceeds 40 MB limit");
                    }
                    fos.write(buf, 0, r);
                }
            } catch (Exception uploadEx) {
                try { dest.delete(); } catch (Throwable ignored) {}
                throw uploadEx;
            }
            if (written == 0) {
                dest.delete();
                return jsonResponse(Response.Status.BAD_REQUEST, "{\"ok\":false,\"error\":\"Empty upload\"}");
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("file", finalName);
            out.put("url", "/photos/" + URLEncoder.encode(finalName, "UTF-8").replace("+", "%20"));
            out.put("size", written);
            return jsonResponse(Response.Status.OK, out.toString());
        } catch (Exception e) {
            return jsonResponse(Response.Status.BAD_REQUEST, "{\"ok\":false,\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    private Response handleRemovePhoto(IHTTPSession session) {
        try {
            Map<String, String> bodyMap = new HashMap<>();
            session.parseBody(bodyMap);
            String postData = bodyMap.get("postData");
            JSONObject reqObj = new JSONObject(postData != null ? postData : "{}");
            String raw = reqObj.optString("url", reqObj.optString("name", ""));
            String decoded = URLDecoder.decode(raw.replaceFirst("^/photos/", ""), "UTF-8");
            String safe = new File(decoded).getName();
            int removed = 0;
            if (safe != null && !safe.isEmpty() && !safe.equals(".") && !safe.equals("..")) {
                File uf = new File(userPhotosDir, safe);
                if (uf.exists() && uf.delete()) removed++;
                File sf = sdPhotoMap.get(safe);
                if (sf != null && sf.exists() && sf.delete()) {
                    sdPhotoMap.remove(safe);
                    removed++;
                }
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("removed", removed);
            out.put("name", safe);
            return jsonResponse(Response.Status.OK, out.toString());
        } catch (Exception e) {
            return jsonResponse(Response.Status.BAD_REQUEST, "{\"ok\":false,\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    private Response handleLocalMusicList() {
        Map<String, File> freshSdMusic = new java.util.concurrent.ConcurrentHashMap<>();
        String[] subPaths = {"KitchenHub/Music", "KitchenHub/music", "Music", ""};
        for (File root : getStorageRoots()) {
            if (root.getName().equals("emulated")) {
                scanDirMedia(new File(root, "0/KitchenHub/Music"), true, freshSdMusic);
                scanDirMedia(new File(root, "0/Music"), true, freshSdMusic);
                continue;
            }
            for (String sub : subPaths) {
                File dir = sub.isEmpty() ? root : new File(root, sub);
                scanDirMedia(dir, true, freshSdMusic);
            }
        }
        sdMusicMap = freshSdMusic;
        JSONArray arr = new JSONArray();
        for (Map.Entry<String, File> e : freshSdMusic.entrySet()) {
            try {
                String cleanTitle = e.getValue().getName().replaceFirst("\\.[^.]+$", "");
                arr.put(new JSONObject()
                    .put("title", cleanTitle)
                    .put("url", "/local-music/" + URLEncoder.encode(e.getKey(), "UTF-8").replace("+", "%20")));
            } catch (Exception ignored) {}
        }
        try {
            return jsonResponse(Response.Status.OK, new JSONObject().put("tracks", arr).toString());
        } catch (Exception e) {
            return jsonResponse(Response.Status.OK, "{\"tracks\":[]}");
        }
    }

    private Response handleLocalMusicFile(IHTTPSession session, String rawName) {
        try {
            String key = URLDecoder.decode(rawName, "UTF-8");
            File f = sdMusicMap.get(key);
            if (f != null && f.exists() && f.isFile()) {
                FileInputStream fis = new FileInputStream(f);
                try {
                    Response r = serveStreamWithRange(session, fis, f.length(), guessMime(f.getName()));
                    r.addHeader("Connection", "close");
                    return r;
                } catch (Exception ex) {
                    try { fis.close(); } catch (Exception ignored) {}
                    throw ex;
                }
            }
        } catch (Exception ignored) {}
        return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Track not found");
    }

    /**
     * Downscale oversized user/SD photos (>1920px edge) to prevent 12-48MP phone uploads from
     * allocating 48-192MB of raw RGBA GPU texture memory inside WebView and triggering LMK SIGKILL.
     */
    private File maybeDownscalePhoto(File src) {
        if (src == null || !src.isFile()) return src;
        String lower = src.getName().toLowerCase(Locale.US);
        if (!(lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp"))) {
            return src;
        }
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(src.getAbsolutePath(), bounds);
            int maxEdge = Math.max(bounds.outWidth, bounds.outHeight);
            if (maxEdge <= 1920 || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return src;
            }
            String cacheKey = md5(src.getAbsolutePath() + ":" + src.length() + ":" + src.lastModified());
            File cached = new File(scaledPhotosCacheDir, cacheKey + ".jpg");
            if (cached.exists() && cached.length() > 1000) return cached;

            int inSample = 1;
            while ((maxEdge / (inSample * 2)) >= 1400) inSample *= 2;
            BitmapFactory.Options dec = new BitmapFactory.Options();
            dec.inSampleSize = inSample;
            dec.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap bmp = BitmapFactory.decodeFile(src.getAbsolutePath(), dec);
            if (bmp == null) return src;
            try {
                // Respect EXIF orientation if JPEG
                if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
                    try {
                        ExifInterface exif = new ExifInterface(src.getAbsolutePath());
                        int orient = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                        int deg = orient == ExifInterface.ORIENTATION_ROTATE_90 ? 90
                            : orient == ExifInterface.ORIENTATION_ROTATE_180 ? 180
                            : orient == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
                        if (deg != 0) {
                            Matrix m = new Matrix();
                            m.postRotate(deg);
                            Bitmap rot = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
                            if (rot != bmp) { bmp.recycle(); bmp = rot; }
                        }
                    } catch (Throwable ignored) {}
                }
                File tmp = new File(scaledPhotosCacheDir, cacheKey + ".tmp");
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    bmp.compress(Bitmap.CompressFormat.JPEG, 86, fos);
                }
                if (tmp.renameTo(cached) || (cached.exists() && cached.length() > 1000)) {
                    return cached;
                }
            } finally {
                if (bmp != null && !bmp.isRecycled()) bmp.recycle();
            }
        } catch (Throwable ignored) {}
        return src;
    }

    private Response handlePhotoFile(IHTTPSession session, String rawName) {
        try {
            String name = new File(URLDecoder.decode(rawName, "UTF-8")).getName();
            if (sdPhotoMap.containsKey(name)) {
                File sf = sdPhotoMap.get(name);
                if (sf != null && sf.exists()) {
                    File toServe = maybeDownscalePhoto(sf);
                    FileInputStream fis = new FileInputStream(toServe);
                    try {
                        Response r = serveStreamWithRange(session, fis, toServe.length(), guessMime(toServe.getName()));
                        r.addHeader("Cache-Control", "no-store");
                        r.setKeepAlive(false);
                        return r;
                    } catch (Exception ex) {
                        try { fis.close(); } catch (Exception ignored) {}
                        throw ex;
                    }
                }
            }
            String mime = guessMime(name);
            File uf = new File(userPhotosDir, name);
            if (uf.exists() && uf.isFile()) {
                File toServe = maybeDownscalePhoto(uf);
                FileInputStream fis = new FileInputStream(toServe);
                try {
                    Response r = serveStreamWithRange(session, fis, toServe.length(), guessMime(toServe.getName()));
                    r.addHeader("Cache-Control", "no-store");
                    r.setKeepAlive(false);
                    return r;
                } catch (Exception ex) {
                    try { fis.close(); } catch (Exception ignored) {}
                    throw ex;
                }
            }
            AssetFileDescriptor afd = null;
            try {
                afd = assets.openFd("photos/" + name);
            } catch (FileNotFoundException compressedOrMissing) {
                afd = null;
            }
            if (afd != null) {
                InputStream is = null;
                try {
                    long total = afd.getLength();
                    is = afd.createInputStream();
                    Response r = serveStreamWithRange(session, is, total, mime);
                    r.addHeader("Cache-Control", "no-store");
                    r.setKeepAlive(false);
                    return r;
                } catch (Exception streamEx) {
                    if (is != null) {
                        try { is.close(); } catch (Exception ignored) {}
                    } else {
                        try { afd.close(); } catch (Exception ignored) {}
                    }
                    throw streamEx;
                }
            } else {
                try (InputStream is = assets.open("photos/" + name)) {
                    byte[] bytes = readAllBytesCapped(is, 16 * 1024 * 1024);
                    Response r = serveByteArrayWithRange(session, bytes, mime);
                    r.addHeader("Cache-Control", "no-store");
                    r.setKeepAlive(false);
                    return r;
                }
            }
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found");
        }
    }

    private Response serveStreamWithRange(IHTTPSession session, InputStream is, long total, String mime) throws IOException {
        String range = session.getHeaders().get("range");
        if (range != null && range.startsWith("bytes=") && total > 0) {
            String spec = range.substring(6).trim();
            int comma = spec.indexOf(',');
            if (comma >= 0) spec = spec.substring(0, comma).trim();
            String[] parts = spec.split("-", -1);
            if (parts.length == 2) {
                try {
                    long start, end;
                    if (parts[0].isEmpty() && !parts[1].isEmpty()) {
                        // RFC 7233 suffix range: bytes=-500 (used by HTML5 <video> for MP4 moov atom!)
                        long suffix = Long.parseLong(parts[1]);
                        if (suffix <= 0) {
                            try { is.close(); } catch (Throwable ignored) {}
                            Response r416 = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "Invalid range");
                            r416.addHeader("Content-Range", "bytes */" + total);
                            r416.setKeepAlive(false);
                            return r416;
                        }
                        start = Math.max(0L, total - suffix);
                        end = total - 1;
                    } else if (!parts[0].isEmpty()) {
                        start = Long.parseLong(parts[0]);
                        end = parts[1].isEmpty() ? total - 1 : Long.parseLong(parts[1]);
                    } else {
                        start = 0; end = total - 1;
                    }
                    if (end >= total) end = total - 1;
                    if (start < 0 || start >= total || start > end) {
                        try { is.close(); } catch (Throwable ignored) {}
                        Response r416 = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "Range not satisfiable");
                        r416.addHeader("Content-Range", "bytes */" + total);
                        r416.setKeepAlive(false);
                        return r416;
                    }
                    long skipped = 0;
                    while (skipped < start) {
                        long n = is.skip(start - skipped);
                        if (n <= 0) {
                            if (is.read() == -1) break;
                            n = 1;
                        }
                        skipped += n;
                    }
                    if (skipped != start) {
                        try { is.close(); } catch (Throwable ignored) {}
                        throw new IOException("Short skip: expected " + start + " got " + skipped);
                    }
                    long len = (end - start) + 1;
                    Response r = newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mime, is, len);
                    r.addHeader("Content-Range", "bytes " + start + "-" + end + "/" + total);
                    r.addHeader("Accept-Ranges", "bytes");
                    r.setKeepAlive(false);
                    return r;
                } catch (NumberFormatException ignored) {}
            }
        }
        Response r = newFixedLengthResponse(Response.Status.OK, mime, is, total);
        r.addHeader("Accept-Ranges", "bytes");
        r.setKeepAlive(false);
        return r;
    }

    private Response serveAsset(String assetPath) {
        try (InputStream is = assets.open(assetPath)) {
            byte[] bytes = readAllBytesCapped(is, 8 * 1024 * 1024);
            Response r = newFixedLengthResponse(Response.Status.OK, guessMime(assetPath), new ByteArrayInputStream(bytes), bytes.length);
            r.addHeader("Cache-Control", assetPath.endsWith(".html") ? "no-cache" : "public, max-age=86400");
            r.setKeepAlive(false);
            return r;
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found");
        }
    }

    private Response serveByteArrayWithRange(IHTTPSession session, byte[] data, String mime) {
        String range = session.getHeaders().get("range");
        if (range != null && range.startsWith("bytes=") && data.length > 0) {
            try {
                String[] parts = range.substring(6).split("-", -1);
                int start, end;
                if (parts[0].isEmpty() && parts.length > 1 && !parts[1].isEmpty()) {
                    int suffix = Integer.parseInt(parts[1]);
                    start = Math.max(0, data.length - suffix);
                    end = data.length - 1;
                } else {
                    start = parts[0].isEmpty() ? 0 : Integer.parseInt(parts[0]);
                    end = (parts.length > 1 && !parts[1].isEmpty()) ? Integer.parseInt(parts[1]) : data.length - 1;
                }
                if (end >= data.length) end = data.length - 1;
                if (start < 0 || start >= data.length || start > end) {
                    Response r416 = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "Range not satisfiable");
                    r416.addHeader("Content-Range", "bytes */" + data.length);
                    r416.setKeepAlive(false);
                    return r416;
                }
                int len = (end - start) + 1;
                Response r = newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mime, new ByteArrayInputStream(data, start, len), len);
                r.addHeader("Content-Range", "bytes " + start + "-" + end + "/" + data.length);
                r.addHeader("Accept-Ranges", "bytes");
                r.setKeepAlive(false);
                return r;
            } catch (Exception ignored) {}
        }
        Response r = newFixedLengthResponse(Response.Status.OK, mime, new ByteArrayInputStream(data), data.length);
        r.addHeader("Accept-Ranges", "bytes");
        r.setKeepAlive(false);
        return r;
    }

    private Response jsonResponse(Response.Status status, String json) {
        Response r = newFixedLengthResponse(status, "application/json; charset=utf-8", json);
        r.addHeader("Cache-Control", "no-store");
        r.setKeepAlive(false);
        return r;
    }

    private String fetchText(String url) throws IOException {
        Request req = new Request.Builder().url(url).header("User-Agent", "KitchenHub/2.0").build();
        try (okhttp3.Response resp = http.newCall(req).execute()) {
            if (resp.body() == null) return "";
            return new String(readAllBytesCapped(resp.body().byteStream(), 2 * 1024 * 1024), "UTF-8");
        }
    }

    private static byte[] readAllBytesCapped(InputStream is, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int total = 0;
        int n;
        while ((n = is.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) throw new IOException("Response exceeds limit " + maxBytes);
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    private static String guessMime(String p) {
        String l = p.toLowerCase(Locale.US);
        if (l.endsWith(".html")) return "text/html; charset=utf-8";
        if (l.endsWith(".css")) return "text/css; charset=utf-8";
        if (l.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (l.endsWith(".jpg") || l.endsWith(".jpeg")) return "image/jpeg";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".webp")) return "image/webp";
        if (l.endsWith(".svg")) return "image/svg+xml";
        if (l.endsWith(".mp4")) return "video/mp4";
        if (l.endsWith(".mp3")) return "audio/mpeg";
        if (l.endsWith(".m4a")) return "audio/mp4";
        if (l.endsWith(".wav")) return "audio/wav";
        if (l.endsWith(".ogg")) return "audio/ogg";
        if (l.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    private static String readAllText(InputStream is) throws IOException {
        return new String(readAllBytes(is), "UTF-8");
    }

    private static byte[] readFileBytes(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f)) { return readAllBytes(fis); }
    }

    private static byte[] readAllBytes(InputStream is) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
        return baos.toByteArray();
    }

    private static String md5(String s) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) { return String.valueOf(s.hashCode()); }
    }

    private static String escapeJson(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
