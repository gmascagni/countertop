const http = require('http');
const os = require('os');
const fs = require('fs');
const fsp = fs.promises;
const path = require('path');
const crypto = require('crypto');
const { Readable, pipeline } = require('stream');
const { execFile } = require('child_process');

// Load .env if present
const envPath = path.join(__dirname, '.env');
if (fs.existsSync(envPath)) {
  const lines = fs.readFileSync(envPath, 'utf8').split(/\r?\n/);
  for (const line of lines) {
    const m = line.match(/^\s*([A-Za-z0-9_]+)\s*=\s*(.*)\s*$/);
    if (m && !process.env[m[1]]) {
      process.env[m[1]] = m[2].replace(/^['"]|['"]$/g, '');
    }
  }
}

const PORT = parseInt(process.env.PORT || '8080', 10);
const PUBLIC_DIR = path.resolve(__dirname, 'public');
const ASSETS_DIR = path.resolve(PUBLIC_DIR, 'assets');
const PHOTOS_DIR = path.resolve(__dirname, 'photos');
const PHOTOS_CACHE_DIR = path.resolve(__dirname, 'photos_cache');
const REVIEW_DIR = path.resolve(__dirname, 'iphone_review');
const THUMBS_DIR = path.resolve(__dirname, 'thumbs_cache');
const TTS_CACHE_DIR = path.resolve(__dirname, 'tts_cache');
const PARKS_CACHE_DIR = path.resolve(__dirname, 'parks_cache');

for (const d of [PUBLIC_DIR, ASSETS_DIR, PHOTOS_DIR, PHOTOS_CACHE_DIR, REVIEW_DIR, THUMBS_DIR, TTS_CACHE_DIR, PARKS_CACHE_DIR]) {
  fs.mkdirSync(d, { recursive: true });
}

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.png': 'image/png',
  '.gif': 'image/gif',
  '.webp': 'image/webp',
  '.svg': 'image/svg+xml',
  '.mp4': 'video/mp4',
  '.mp3': 'audio/mpeg',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
  '.apk': 'application/vnd.android.package-archive'
};

const MEDIA_EXTS = new Set(['.jpg', '.jpeg', '.png', '.gif', '.webp', '.mp4']);
const IMAGE_EXTS = new Set(['.jpg', '.jpeg', '.png', '.gif', '.webp']);

function sendJson(res, status, obj) {
  if (res.headersSent) return;
  const payload = Buffer.from(JSON.stringify(obj), 'utf8');
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': payload.length,
    'Cache-Control': 'no-store'
  });
  res.end(payload);
}

function readJsonBody(req, maxBytes = 1024 * 1024) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > maxBytes) {
        req.destroy();
        reject(new Error('Payload too large'));
        return;
      }
      chunks.push(chunk);
    });
    req.on('error', reject);
    req.on('end', () => {
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}'));
      } catch {
        reject(new Error('Invalid JSON'));
      }
    });
  });
}

// Strict RFC 7233 single-range parser — never throws NaN / ERR_OUT_OF_RANGE
function parseRangeHeader(rangeHeader, totalSize) {
  if (!rangeHeader || typeof rangeHeader !== 'string') return null;
  const m = /^bytes=(\d*)-(\d*)$/.exec(rangeHeader.trim());
  if (!m) return { invalid: true };
  if (totalSize === 0) return { invalid: true };

  let start, end;
  if (m[1] === '' && m[2] === '') return { invalid: true };
  if (m[1] === '') {
    // Suffix range: bytes=-500
    const suffix = parseInt(m[2], 10);
    if (!Number.isFinite(suffix) || suffix <= 0) return { invalid: true };
    start = Math.max(0, totalSize - suffix);
    end = totalSize - 1;
  } else {
    start = parseInt(m[1], 10);
    end = m[2] === '' ? totalSize - 1 : parseInt(m[2], 10);
  }
  if (!Number.isFinite(start) || !Number.isFinite(end) || start < 0 || start >= totalSize || start > end) {
    return { invalid: true };
  }
  if (end >= totalSize) end = totalSize - 1;
  return { start, end };
}

async function serveFileWithRange(req, res, filePath, contentType, cacheControl) {
  let stat;
  try {
    stat = await fsp.stat(filePath);
    if (!stat.isFile()) {
      if (!res.destroyed && !res.headersSent) { res.writeHead(404); res.end('Not found'); }
      return;
    }
  } catch {
    if (!res.destroyed && !res.headersSent) { res.writeHead(404); res.end('Not found'); }
    return;
  }

  if (res.destroyed || res.writableEnded) return;

  const parsed = parseRangeHeader(req.headers.range, stat.size);
  if (parsed && parsed.invalid) {
    res.writeHead(416, { 'Content-Range': `bytes */${stat.size}` });
    return res.end();
  }

  if (parsed) {
    const { start, end } = parsed;
    res.writeHead(206, {
      'Content-Range': `bytes ${start}-${end}/${stat.size}`,
      'Accept-Ranges': 'bytes',
      'Content-Length': (end - start) + 1,
      'Content-Type': contentType,
      'Cache-Control': cacheControl
    });
    if (req.method === 'HEAD' || res.destroyed || res.writableEnded) return res.end();
    const rs = fs.createReadStream(filePath, { start, end });
    res.on('close', () => rs.destroy());
    pipeline(rs, res, () => {});
    return;
  }

  const extraHeaders = filePath.toLowerCase().endsWith('.apk')
    ? { 'Content-Disposition': 'attachment; filename="' + path.basename(filePath) + '"' }
    : {};

  res.writeHead(200, {
    'Accept-Ranges': 'bytes',
    'Content-Length': stat.size,
    'Content-Type': contentType,
    'Cache-Control': cacheControl,
    ...extraHeaders
  });
  if (req.method === 'HEAD' || res.destroyed || res.writableEnded) return res.end();
  const rs = fs.createReadStream(filePath);
  res.on('close', () => rs.destroy());
  pipeline(rs, res, () => {});
}

function serveBufferWithRange(req, res, buf, contentType, cacheControl) {
  if (res.destroyed || res.writableEnded) return;
  const parsed = parseRangeHeader(req.headers.range, buf.length);
  if (parsed && parsed.invalid) {
    res.writeHead(416, { 'Content-Range': `bytes */${buf.length}` });
    return res.end();
  }
  if (parsed) {
    const { start, end } = parsed;
    const slice = buf.subarray(start, end + 1);
    res.writeHead(206, {
      'Content-Range': `bytes ${start}-${end}/${buf.length}`,
      'Accept-Ranges': 'bytes',
      'Content-Length': slice.length,
      'Content-Type': contentType,
      'Cache-Control': cacheControl
    });
    return res.end(req.method === 'HEAD' ? undefined : slice);
  }
  res.writeHead(200, {
    'Accept-Ranges': 'bytes',
    'Content-Length': buf.length,
    'Content-Type': contentType,
    'Cache-Control': cacheControl
  });
  return res.end(req.method === 'HEAD' ? undefined : buf);
}

// Bounded ffmpeg worker queue (max 3 concurrent)
let activeFfmpeg = 0;
const ffmpegQueue = [];
function runFfmpeg(args) {
  return new Promise((resolve, reject) => {
    const job = () => {
      activeFfmpeg++;
      execFile('ffmpeg', args, { timeout: 25000 }, (err) => {
        activeFfmpeg--;
        if (ffmpegQueue.length) ffmpegQueue.shift()();
        if (err) reject(err);
        else resolve();
      });
    };
    if (activeFfmpeg < 3) job();
    else ffmpegQueue.push(job);
  });
}

// Thumbnail endpoint for picker.html (tiny 360px JPEG, cached on disk)
const inflightThumbs = new Map();
async function handleReviewThumb(req, res, fileName) {
  const safe = path.basename(fileName);
  const srcPath = path.join(REVIEW_DIR, safe);
  try {
    const st = await fsp.stat(srcPath);
    if (!st.isFile()) { res.writeHead(404); return res.end(); }
  } catch {
    res.writeHead(404);
    return res.end();
  }

  const hash = crypto.createHash('md5').update(safe).digest('hex');
  const thumbPath = path.join(THUMBS_DIR, hash + '.jpg');

  if (!fs.existsSync(thumbPath)) {
    if (!inflightThumbs.has(hash)) {
      const isVid = path.extname(safe).toLowerCase() === '.mp4';
      const args = isVid
        ? ['-y', '-loglevel', 'error', '-ss', '0.5', '-i', srcPath, '-frames:v', '1', '-vf', "scale='min(360,iw)':-2", '-q:v', '5', thumbPath]
        : ['-y', '-loglevel', 'error', '-i', srcPath, '-frames:v', '1', '-vf', "scale='min(360,iw)':-2", '-q:v', '5', thumbPath];
      const p = runFfmpeg(args).catch(async () => {
        // Fallback for <0.5s videos: try frame 0
        if (isVid) {
          await runFfmpeg(['-y', '-loglevel', 'error', '-i', srcPath, '-frames:v', '1', '-vf', "scale='min(360,iw)':-2", '-q:v', '5', thumbPath]).catch(() => {});
        }
      }).finally(() => inflightThumbs.delete(hash));
      inflightThumbs.set(hash, p);
    }
    await inflightThumbs.get(hash);
  }

  if (fs.existsSync(thumbPath)) {
    return serveFileWithRange(req, res, thumbPath, 'image/jpeg', 'public, max-age=86400');
  }
  // Fallback to source if image
  if (IMAGE_EXTS.has(path.extname(safe).toLowerCase())) {
    return serveFileWithRange(req, res, srcPath, MIME[path.extname(safe).toLowerCase()] || 'image/jpeg', 'public, max-age=3600');
  }
  res.writeHead(404);
  res.end();
}

// Weather (Alpharetta, GA default)
let weatherCache = { ts: 0, data: null };
async function handleWeather(res) {
  if (weatherCache.data && Date.now() - weatherCache.ts < 10 * 60 * 1000) {
    return sendJson(res, 200, weatherCache.data);
  }
  try {
    const city = process.env.WEATHER_CITY || 'Alpharetta, GA';
    const lat = parseFloat(process.env.WEATHER_LAT || '34.0754');
    const lon = parseFloat(process.env.WEATHER_LON || '-84.2941');

    const wUrl = `https://api.open-meteo.com/v1/forecast?latitude=${lat}&longitude=${lon}&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m,is_day&daily=temperature_2m_max,temperature_2m_min,sunrise,sunset&temperature_unit=fahrenheit&wind_speed_unit=mph&timezone=America%2FNew_York`;
    const aqUrl = `https://air-quality-api.open-meteo.com/v1/air-quality?latitude=${lat}&longitude=${lon}&current=us_aqi`;
    const nwsUrl = `https://api.weather.gov/alerts/active?point=${lat},${lon}`;
    const wNewsUrl = 'https://news.google.com/rss/search?q=(weather+OR+storm+OR+freeze+OR+winter+storm+OR+forecast)+(Atlanta+OR+Georgia+OR+US)&hl=en-US&gl=US&ceid=US:en';

    const [wRes, aqRes, nwsRes, wnRes] = await Promise.all([
      fetch(wUrl, { signal: AbortSignal.timeout(8000) }),
      fetch(aqUrl, { signal: AbortSignal.timeout(8000) }).catch(() => null),
      fetch(nwsUrl, { headers: { 'User-Agent': 'MascagniKitchenHub/1.0 (kitchen@mascagni.local)' }, signal: AbortSignal.timeout(6000) }).catch(() => null),
      fetch(wNewsUrl, { headers: { 'User-Agent': 'Mozilla/5.0' }, signal: AbortSignal.timeout(6000) }).catch(() => null)
    ]);
    const w = await wRes.json();
    const aq = aqRes && aqRes.ok ? await aqRes.json().catch(() => null) : null;
    const nws = nwsRes && nwsRes.ok ? await nwsRes.json().catch(() => null) : null;
    const wnXml = wnRes && wnRes.ok ? await wnRes.text().catch(() => '') : '';

    const alerts = [];
    if (nws && Array.isArray(nws.features)) {
      for (const feat of nws.features.slice(0, 4)) {
        const p = feat && feat.properties;
        if (!p) continue;
        alerts.push({
          event: p.event || 'Weather Alert',
          severity: p.severity || 'Moderate',
          headline: p.headline || p.event || ''
        });
      }
    }

    const weatherNews = [];
    if (wnXml) {
      const seenWn = new Set();
      for (const m of wnXml.matchAll(/<item>[\s\S]*?<title>(?:<!\[CDATA\[)?([\s\S]*?)(?:\]\]>)?<\/title>/gi)) {
        const title = decodeEntities(m[1]).replace(/\s+/g, ' ').trim();
        if (title && !seenWn.has(title)) {
          seenWn.add(title);
          weatherNews.push(title);
        }
        if (weatherNews.length >= 5) break;
      }
    }

    const code = w?.current?.weather_code ?? 0;
    const descMap = {
      0: 'Clear', 1: 'Mostly Clear', 2: 'Partly Cloudy', 3: 'Overcast',
      45: 'Foggy', 48: 'Fog', 51: 'Light Drizzle', 53: 'Drizzle', 55: 'Heavy Drizzle',
      61: 'Light Rain', 63: 'Rain', 65: 'Heavy Rain', 71: 'Light Snow', 73: 'Snow', 75: 'Heavy Snow',
      80: 'Showers', 81: 'Showers', 82: 'Heavy Showers', 95: 'Thunderstorm', 96: 'Storm', 99: 'Severe Storm'
    };
    const aqi = aq?.current?.us_aqi ?? null;
    const aqiLabel = aqi === null ? 'Good' : aqi <= 50 ? `Good (${aqi})` : aqi <= 100 ? `Moderate (${aqi})` : `Poor (${aqi})`;

    const out = {
      city,
      temp: Math.round(w?.current?.temperature_2m ?? 70),
      high: Math.round(w?.daily?.temperature_2m_max?.[0] ?? 75),
      low: Math.round(w?.daily?.temperature_2m_min?.[0] ?? 60),
      wind: Math.round(w?.current?.wind_speed_10m ?? 0),
      humidity: Math.round(w?.current?.relative_humidity_2m ?? 0),
      aqi: aqiLabel,
      condition: descMap[code] || 'Fair',
      code,
      isDay: w?.current?.is_day ?? 1,
      sunrise: w?.daily?.sunrise?.[0] || '',
      sunset: w?.daily?.sunset?.[0] || '',
      alerts,
      weatherNews
    };
    weatherCache = { ts: Date.now(), data: out };
    return sendJson(res, 200, out);
  } catch {
    return sendJson(res, 200, weatherCache.data || {
      city: 'Alpharetta, GA', temp: '--', high: '--', low: '--', wind: '--', humidity: '--', aqi: '--', condition: 'Unavailable', code: 0
    });
  }
}

// News RSS with full HTML entity decoding
let newsCache = { ts: 0, data: null };
function decodeEntities(s) {
  return s
    .replace(/&amp;/g, '&')
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&#39;/g, "'")
    .replace(/&#x27;/gi, "'")
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&ndash;/g, '–')
    .replace(/&mdash;/g, '—')
    .trim();
}

async function handleNews(res) {
  if (newsCache.data && Date.now() - newsCache.ts < 15 * 60 * 1000) {
    return sendJson(res, 200, newsCache.data);
  }
  try {
    const r = await fetch('https://news.google.com/rss?hl=en-US&gl=US&ceid=US:en', {
      signal: AbortSignal.timeout(8000),
      headers: { 'User-Agent': 'KitchenHub/2.0' }
    });
    const xml = await r.text();
    const items = [];
    const regex = /<item>[\s\S]*?<title>(?:<!\[CDATA\[)?([\s\S]*?)(?:\]\]>)?<\/title>[\s\S]*?<\/item>/g;
    let m;
    while ((m = regex.exec(xml)) !== null && items.length < 10) {
      const title = decodeEntities(m[1]);
      if (title) items.push(title);
    }
    const out = { headlines: items.length ? items : ['No headlines right now'] };
    newsCache = { ts: Date.now(), data: out };
    return sendJson(res, 200, out);
  } catch {
    return sendJson(res, 200, newsCache.data || { headlines: ['News feed temporarily unavailable'] });
  }
}

// Radio streams — active SomaFM Icecast servers with automatic failover + clean proxy (no Referer)
const SOMA_HOSTS = ['ice6.somafm.com', 'ice4.somafm.com', 'ice2.somafm.com', 'ice5.somafm.com'];
const SOMA_SLUGS = {
  holiday: 'christmas-128-mp3',
  rock: 'indiepop-128-mp3',
  eighties: 'poptron-128-mp3',
  alt80s: 'u80s-128-mp3',
  lofi: 'groovesalad-128-mp3',
  jazz: 'sonicuniverse-128-mp3',
  acoustic: 'folkfwd-128-mp3'
};

let techMp3Cache = { ts: 0, url: null };
async function resolveLatestTechMp3() {
  if (techMp3Cache.url && Date.now() - techMp3Cache.ts < 30 * 60 * 1000) return techMp3Cache.url;
  const feeds = [
    'https://video-api.wsj.com/podcast/rss/wsj/tech-news-briefing',
    'https://feeds.feedburner.com/DailyTechNewsShow',
    'https://feeds.twit.tv/twit.xml'
  ];
  for (const feed of feeds) {
    try {
      const r = await fetch(feed, { signal: AbortSignal.timeout(7000), headers: { 'User-Agent': 'KitchenHub/2.0' } });
      if (!r.ok) continue;
      const xml = await r.text();
      const m = xml.match(/enclosure[^>]+url="([^"]+)"/i);
      if (m && m[1]) {
        const mp3 = m[1].replace(/&amp;/g, '&');
        techMp3Cache = { ts: Date.now(), url: mp3 };
        return mp3;
      }
    } catch {}
  }
  return null;
}

async function handleStream(req, res, ch) {
  let urls;
  if (ch === 'emergency') {
    urls = ['https://wxradio.org/GA-Atlanta-KEC80'];
  } else if (ch === 'news') {
    urls = [
      'https://playerservices.streamtheworld.com/api/livestream-redirect/WABEFM_HD1_SC.mp3',
      'https://playerservices.streamtheworld.com/api/livestream-redirect/WTOPFM.mp3'
    ];
  } else if (ch === 'national') {
    urls = [
      'https://playerservices.streamtheworld.com/api/livestream-redirect/WTOPFM.mp3',
      'https://live.amperwave.net/direct/audacy-winsammp3-imc'
    ];
  } else if (ch === 'intl') {
    urls = ['https://stream.live.vc.bbcmedia.co.uk/bbc_world_service'];
  } else if (ch === 'tech') {
    const mp3 = await resolveLatestTechMp3();
    urls = mp3 ? [mp3] : ['https://stream.live.vc.bbcmedia.co.uk/bbc_world_service'];
  } else {
    urls = SOMA_HOSTS.map(h => `https://${h}/${SOMA_SLUGS[ch] || SOMA_SLUGS.lofi}`);
  }

  const ac = new AbortController();
  let closed = false;
  res.on('close', () => { closed = true; ac.abort(); });

  let upstream = null;
  for (const target of urls) {
    if (closed) return;
    const timeoutId = setTimeout(() => ac.abort(), 7000);
    try {
      const r = await fetch(target, {
        signal: ac.signal,
        headers: { 'User-Agent': 'VLC/3.0.20 LibVLC/3.0.20', 'Accept': '*/*' }
      });
      clearTimeout(timeoutId);
      if (r.ok && r.body) {
        upstream = r;
        break;
      }
      try { await r.body?.cancel(); } catch {}
    } catch {
      clearTimeout(timeoutId);
      if (closed) return;
    }
  }

  if (!upstream || closed || res.destroyed || res.writableEnded) {
    if (!res.headersSent && !res.destroyed) { res.writeHead(502); res.end('Stream unavailable'); }
    return;
  }

  res.writeHead(200, {
    'Content-Type': upstream.headers.get('content-type') || 'audio/mpeg',
    'Cache-Control': 'no-store',
    'Accept-Ranges': 'none'
  });
  if (res.destroyed || res.writableEnded) return;
  const nodeStream = Readable.fromWeb(upstream.body);
  res.on('close', () => nodeStream.destroy());
  pipeline(nodeStream, res, () => {});
}

// British Female TTS with disk cache + proper Range support
async function handleTts(req, res, text) {
  const clean = (text || '').replace(/\s+/g, ' ').trim().slice(0, 190);
  if (!clean) { res.writeHead(400); return res.end(); }

  const key = crypto.createHash('md5').update('en-GB:' + clean).digest('hex');
  const cacheFile = path.join(TTS_CACHE_DIR, key + '.mp3');

  let buf = null;
  try {
    buf = await fsp.readFile(cacheFile);
  } catch {
    try {
      const ttsUrl = `https://translate.google.com/translate_tts?ie=UTF-8&tl=en-GB&client=tw-ob&q=${encodeURIComponent(clean)}`;
      const r = await fetch(ttsUrl, {
        signal: AbortSignal.timeout(8000),
        headers: {
          'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36'
        }
      });
      if (!r.ok) { res.writeHead(502); return res.end(); }
      const ct = r.headers.get('content-type') || '';
      if (!ct.includes('audio')) { res.writeHead(502); return res.end(); }
      buf = Buffer.from(await r.arrayBuffer());
      await fsp.writeFile(cacheFile, buf).catch(() => {});
    } catch {
      res.writeHead(502);
      return res.end();
    }
  }
  return serveBufferWithRange(req, res, buf, 'audio/mpeg', 'public, max-age=86400');
}

// Daily National Parks + Local Assets for Weather & Themes (Zero 404/429s)
const NATIONAL_PARKS = [
  { name: 'Grand Canyon National Park', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/3/31/Canyon_River_Tree_%28165872763%29.jpeg/1280px-Canyon_River_Tree_%28165872763%29.jpeg' },
  { name: 'Yosemite National Park', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/1/13/Tunnel_View%2C_Yosemite_Valley%2C_Yosemite_NP_-_Diliff.jpg/1280px-Tunnel_View%2C_Yosemite_Valley%2C_Yosemite_NP_-_Diliff.jpg' },
  { name: 'Mount Rushmore National Memorial', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/8/87/Mount_Rushmore_detail_view_%28100MP%29.jpg/1280px-Mount_Rushmore_detail_view_%28100MP%29.jpg' },
  { name: 'Yellowstone National Park', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/8/89/Grand_Prismatic_Spring_2013.jpg/1280px-Grand_Prismatic_Spring_2013.jpg' },
  { name: 'Zion National Park', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/1/10/Zion_angels_landing_view.jpg/1280px-Zion_angels_landing_view.jpg' },
  { name: 'Glacier National Park', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/5/51/St._Mary_Lake%2C_Glacier_National_Park%2C_Montana.jpg/1280px-St._Mary_Lake%2C_Glacier_National_Park%2C_Montana.jpg' },
  { name: 'Grand Teton National Park', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/d/d0/Barns_grand_tetons.jpg/1280px-Barns_grand_tetons.jpg' },
  { name: 'Arches National Park', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/f/f0/Delicate_Arch_La_Sal_Mountains.jpg/1280px-Delicate_Arch_La_Sal_Mountains.jpg' },
  { name: 'Bryce Canyon National Park', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/c/c3/Bryce_Canyon_Hoodoos_Amphitheater.jpg/1280px-Bryce_Canyon_Hoodoos_Amphitheater.jpg' },
  { name: 'Acadia National Park', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/9/93/Bass_Harbor_Head_Light_Station_2016.jpg/1280px-Bass_Harbor_Head_Light_Station_2016.jpg' },
  { name: 'Rocky Mountain National Park', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/1/1b/Bierstadt_Lake_Rocky_Mountain_National_Park.jpg/1280px-Bierstadt_Lake_Rocky_Mountain_National_Park.jpg' },
  { name: 'Great Smoky Mountains National Park', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/f/f1/Clingmans_Dome_View.jpg/1280px-Clingmans_Dome_View.jpg' },
  { name: 'Sequoia National Park', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/2/2c/General_Sherman_Tree_2013.jpg/1280px-General_Sherman_Tree_2013.jpg' },
  { name: 'Olympic National Park', url: 'https://upload.wikimedia.org/wikipedia/commons/thumb/a/a8/Hoh_Rain_Forest_Maple_Grove.jpg/1280px-Hoh_Rain_Forest_Maple_Grove.jpg' }
];

function getTodayPark() {
  const now = new Date();
  const start = new Date(now.getFullYear(), 0, 0);
  const dayOfYear = Math.floor((now - start) / 86400000);
  return NATIONAL_PARKS[dayOfYear % NATIONAL_PARKS.length];
}

async function handleParkBg(req, res) {
  const park = getTodayPark();
  const slug = park.name.toLowerCase().replace(/[^a-z0-9]+/g, '_');
  const cachedFile = path.join(PARKS_CACHE_DIR, slug + '.jpg');
  if (fs.existsSync(cachedFile)) {
    return serveFileWithRange(req, res, cachedFile, 'image/jpeg', 'public, max-age=3600');
  }
  try {
    const r = await fetch(park.url, {
      signal: AbortSignal.timeout(8000),
      headers: { 'User-Agent': 'KitchenHub/2.0 (https://localhost)' }
    });
    if (r.ok) {
      const buf = Buffer.from(await r.arrayBuffer());
      await fsp.writeFile(cachedFile, buf).catch(() => {});
      return serveBufferWithRange(req, res, buf, 'image/jpeg', 'public, max-age=3600');
    }
  } catch {}
  // Fallback to local park/weather asset if Wikimedia rate-limits
  const fallback = path.join(ASSETS_DIR, 'weather_cloudy.jpg');
  if (fs.existsSync(fallback)) return serveFileWithRange(req, res, fallback, 'image/jpeg', 'public, max-age=3600');
  res.writeHead(404);
  res.end();
}

async function handleThemeBg(req, res, name) {
  const safe = (name || '').toLowerCase().replace(/[^a-z0-9]/g, '');
  if (safe && safe !== 'parks') {
    const localJpg = path.join(ASSETS_DIR, `bg_${safe}.jpg`);
    if (fs.existsSync(localJpg)) {
      return serveFileWithRange(req, res, localJpg, 'image/jpeg', 'public, max-age=86400');
    }
  }
  return handleParkBg(req, res);
}

async function handleWeatherBg(req, res, type) {
  const allowed = ['sunny', 'cloudy', 'rain', 'snow', 'night_clear', 'night_cloudy', 'twilight'];
  const safe = allowed.includes(type) ? type : 'cloudy';
  const localJpg = path.join(ASSETS_DIR, `weather_${safe}.jpg`);
  if (fs.existsSync(localJpg)) {
    return serveFileWithRange(req, res, localJpg, 'image/jpeg', 'public, max-age=86400');
  }
  const localPng = path.join(ASSETS_DIR, `weather_${safe}.png`);
  if (fs.existsSync(localPng)) {
    return serveFileWithRange(req, res, localPng, 'image/png', 'public, max-age=86400');
  }
  return handleParkBg(req, res);
}

// Gemini Kitchen Assistant
async function handleAsk(req, res) {
  const apiKey = process.env.GEMINI_API_KEY;
  if (!apiKey || apiKey === 'paste_your_gemini_api_key_here') {
    return sendJson(res, 400, {
      reply: 'Gemini API key is not set yet. Add GEMINI_API_KEY to kitchen-display/.env and restart.'
    });
  }

  let prompt = '';
  try {
    const body = await readJsonBody(req);
    prompt = (body.prompt || '').trim();
  } catch {
    return sendJson(res, 400, { reply: 'Invalid request.' });
  }
  if (!prompt) return sendJson(res, 400, { reply: 'Please ask a question.' });

  const today = new Date();
  const todayStr = today.toLocaleDateString('en-US', { month: 'long', day: 'numeric', year: 'numeric' });
  const hundredYearsAgo = today.toLocaleDateString('en-US', { month: 'long', day: 'numeric' }) + ', ' + (today.getFullYear() - 100);

  const systemInstruction = `You are a crisp, polite British Kitchen Display Assistant. Today is ${todayStr}.
Always respond with valid JSON matching this exact schema (no markdown fences):
{
  "reply": "Short, direct spoken answer. NEVER repeat yourself. NEVER add unsolicited tips, recommendations, or follow-up questions.",
  "timers": [
    { "label": "Pasta", "seconds": 480 }
  ],
  "stopwatch": null,
  "recipe": {
    "title": "Recipe Name",
    "ingredients": ["1 cup ...", "2 tbsp ..."],
    "steps": ["Step 1...", "Step 2..."]
  },
  "story": {
    "title": "Card Title",
    "body": "Well-written, complete 3-5 sentence story or Word of the Day explanation."
  }
}
Rules:
- Be concise and direct. Never repeat the same phrase or fact twice. Never ask "Would you like anything else?".
- If asked for a RECIPE: put the COMPLETE, finished recipe (all ingredients and every step from start to finish) in "recipe", and set "reply" to ONLY a brief 1-sentence confirmation like "Here is your recipe for Chicken Alfredo."
- If asked for "100 years ago today" (${hundredYearsAgo}), "Word of the Day", or a story/fact: put the full engaging recounting in "story" (3-5 crisp sentences) AND set "reply" to that exact same clean text so it reads smoothly once without repeating. Otherwise set "story": null.
- Only include "timers" if asked to set a countdown timer; otherwise [].
- Set "stopwatch" to "start", "pause", or "reset" ONLY if asked; otherwise null.`;

  const models = ['gemini-3.8-flash', 'gemini-3.5-flash-lite', 'gemini-3.1-flash-lite-preview'];
  let lastErr = 'Service unavailable';

  for (const model of models) {
    try {
      const url = `https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent?key=${encodeURIComponent(apiKey)}`;
      const apiRes = await fetch(url, {
        method: 'POST',
        signal: AbortSignal.timeout(15000),
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          system_instruction: { parts: [{ text: systemInstruction }] },
          contents: [{ role: 'user', parts: [{ text: prompt }] }],
          generationConfig: { responseMimeType: 'application/json', temperature: 0.4 }
        })
      });
      const rawText = await apiRes.text();
      let data = null;
      try { data = JSON.parse(rawText); } catch {}
      if (apiRes.ok && data) {
        const text = data?.candidates?.[0]?.content?.parts?.[0]?.text || '';
        let parsed;
        try { parsed = JSON.parse(text); } catch { parsed = { reply: text || 'Done!', timers: [], stopwatch: null, recipe: null }; }
        return sendJson(res, 200, {
          reply: parsed.reply || 'Done.',
          timers: Array.isArray(parsed.timers) ? parsed.timers : [],
          stopwatch: parsed.stopwatch || null,
          recipe: parsed.recipe || null,
          story: parsed.story || null
        });
      }
      lastErr = (data && data.error && data.error.message) || `HTTP ${apiRes.status}`;
      if (![404, 429, 500, 502, 503, 504].includes(apiRes.status)) break;
    } catch (err) {
      lastErr = err.message || 'Network timeout';
    }
  }
  return sendJson(res, 502, { reply: `Gemini API error: ${lastErr}` });
}

// Async approval + automatic 1280x800 resize into photos_cache/
async function handleApprovePhotos(req, res) {
  try {
    const body = await readJsonBody(req);
    const names = Array.isArray(body.names) ? body.names : [];
    let added = 0;
    for (const n of names) {
      const safe = path.basename(String(n));
      const src = path.join(REVIEW_DIR, safe);
      try {
        const st = await fsp.stat(src);
        if (!st.isFile()) continue;
      } catch { continue; }

      const ext = path.extname(safe).toLowerCase();
      await fsp.copyFile(src, path.join(PHOTOS_DIR, safe));
      if (ext === '.mp4') {
        await fsp.copyFile(src, path.join(PHOTOS_CACHE_DIR, safe));
      } else if (IMAGE_EXTS.has(ext)) {
        const outName = path.basename(safe, path.extname(safe)) + '.jpg';
        const cacheDst = path.join(PHOTOS_CACHE_DIR, outName);
        try {
          await runFfmpeg(['-y', '-loglevel', 'error', '-i', src, '-vf', "scale='min(1280,iw)':'min(800,ih)':force_original_aspect_ratio=decrease", '-q:v', '4', cacheDst]);
        } catch {
          await fsp.copyFile(src, path.join(PHOTOS_CACHE_DIR, safe));
        }
      }
      added++;
    }
    return sendJson(res, 200, { ok: true, added });
  } catch (err) {
    return sendJson(res, 400, { ok: false, error: err.message });
  }
}

async function handleRemovePhoto(req, res) {
  try {
    const body = await readJsonBody(req);
    const raw = String(body.url || body.name || '');
    const decoded = decodeURIComponent(raw.replace(/^\/photos\//, ''));
    const safe = path.basename(decoded);
    if (!safe || safe === '.' || safe === '..') return sendJson(res, 400, { ok: false, error: 'Invalid name' });
    const base = path.basename(safe, path.extname(safe)).toLowerCase();
    const dirs = [
      PHOTOS_CACHE_DIR,
      PHOTOS_DIR,
      path.join(__dirname, '..', 'kitchen-display-android', 'app', 'src', 'main', 'assets', 'photos_cache')
    ];
    let removed = 0;
    for (const dir of dirs) {
      const entries = await fsp.readdir(dir).catch(() => []);
      for (const f of entries) {
        if (f === safe || path.basename(f, path.extname(f)).toLowerCase() === base) {
          await fsp.unlink(path.join(dir, f)).catch(() => {});
          removed++;
        }
      }
    }
    return sendJson(res, 200, { ok: true, removed, name: safe });
  } catch (err) {
    return sendJson(res, 400, { ok: false, error: err.message });
  }
}

function getLocalLanIp() {
  const ifaces = os.networkInterfaces();
  const candidates = [];
  for (const name of Object.keys(ifaces)) {
    const lower = name.toLowerCase();
    const isVirtual = /vethernet|wsl|hyper-v|virtual|vmware|vbox|docker|tailscale|zerotier/.test(lower);
    for (const ni of ifaces[name] || []) {
      if (ni.family === 'IPv4' && !ni.internal && !ni.address.startsWith('169.254.')) {
        let score = 10;
        if (isVirtual) score -= 20;
        if (/wi-?fi|wlan|ethernet/i.test(name) && !isVirtual) score += 10;
        if (ni.address.startsWith('192.168.')) score += 8;
        else if (ni.address.startsWith('10.')) score += 5;
        candidates.push({ ip: ni.address, score });
      }
    }
  }
  candidates.sort((a, b) => b.score - a.score);
  return candidates.length ? candidates[0].ip : 'localhost';
}

function handleDeviceInfo(res) {
  const ip = getLocalLanIp();
  return sendJson(res, 200, {
    ip,
    port: PORT,
    uploadUrl: `http://${ip}:${PORT}/upload.html`
  });
}

async function handleUploadPhoto(req, res, rawName) {
  try {
    const cleaned = path.basename(String(rawName || 'photo.jpg')).replace(/[^a-zA-Z0-9._-]/g, '_');
    const ext = (path.extname(cleaned) || '.jpg').toLowerCase();
    const allowedExt = ['.jpg', '.jpeg', '.png', '.webp', '.gif', '.mp4', '.mov', '.webm', '.m4v'];
    if (!allowedExt.includes(ext)) {
      return sendJson(res, 400, { ok: false, error: 'Unsupported file type' });
    }
    const base = path.basename(cleaned, path.extname(cleaned)).slice(0, 60) || 'photo';
    let finalName = base + ext;
    if (fs.existsSync(path.join(PHOTOS_CACHE_DIR, finalName))) {
      finalName = base + '_' + Date.now().toString(36) + ext;
    }
    await fsp.mkdir(PHOTOS_CACHE_DIR, { recursive: true });
    const dest = path.join(PHOTOS_CACHE_DIR, finalName);
    const MAX_BYTES = 40 * 1024 * 1024;
    let total = 0;

    await new Promise((resolve, reject) => {
      const ws = fs.createWriteStream(dest);
      req.on('data', chunk => {
        total += chunk.length;
        if (total > MAX_BYTES) {
          req.destroy(new Error('File exceeds 40 MB limit'));
        }
      });
      req.on('error', err => { ws.destroy(); reject(err); });
      ws.on('error', reject);
      ws.on('finish', resolve);
      req.pipe(ws);
    });

    if (total === 0) {
      await fsp.unlink(dest).catch(() => {});
      return sendJson(res, 400, { ok: false, error: 'Empty upload' });
    }
    return sendJson(res, 200, {
      ok: true,
      file: finalName,
      url: '/photos/' + encodeURIComponent(finalName),
      size: total
    });
  } catch (err) {
    return sendJson(res, 400, { ok: false, error: err.message });
  }
}

const server = http.createServer(async (req, res) => {
  try {
    const parsedUrl = new URL(req.url || '/', 'http://localhost');
    let urlPath;
    try {
      urlPath = decodeURIComponent(parsedUrl.pathname);
    } catch {
      res.writeHead(400);
      return res.end('Bad URL');
    }

    if (req.method === 'POST' && urlPath === '/api/ask') return handleAsk(req, res);
    if (req.method === 'POST' && urlPath === '/api/approve-photos') return handleApprovePhotos(req, res);
    if (req.method === 'POST' && urlPath === '/api/remove-photo') return handleRemovePhoto(req, res);
    if (req.method === 'POST' && urlPath === '/api/upload-photo') return handleUploadPhoto(req, res, parsedUrl.searchParams.get('name') || 'photo.jpg');
    if (req.method === 'GET' && urlPath === '/api/device-info') return handleDeviceInfo(res);
    if (req.method === 'GET' && urlPath === '/api/weather') return handleWeather(res);
    if (req.method === 'GET' && urlPath === '/api/news') return handleNews(res);
    if (req.method === 'GET' && urlPath === '/api/stream') return handleStream(req, res, parsedUrl.searchParams.get('ch') || 'lofi');
    if (req.method === 'GET' && urlPath === '/api/tts') return handleTts(req, res, parsedUrl.searchParams.get('text') || '');
    if (req.method === 'GET' && urlPath === '/api/park-bg') return handleParkBg(req, res);
    if (req.method === 'GET' && urlPath === '/api/park-info') return sendJson(res, 200, { name: getTodayPark().name });
    if (req.method === 'GET' && urlPath === '/api/theme-bg') return handleThemeBg(req, res, parsedUrl.searchParams.get('name') || '');
    if (req.method === 'GET' && urlPath === '/api/weather-bg') return handleWeatherBg(req, res, parsedUrl.searchParams.get('type') || 'cloudy');
    if ((req.method === 'GET' || req.method === 'HEAD') && urlPath === '/api/review-thumb') {
      return handleReviewThumb(req, res, parsedUrl.searchParams.get('name') || '');
    }

    if (req.method === 'GET' && urlPath === '/api/review-photos') {
      const [revEntries, photoFiles, cacheFiles] = await Promise.all([
        fsp.readdir(REVIEW_DIR, { withFileTypes: true }),
        fsp.readdir(PHOTOS_DIR),
        fsp.readdir(PHOTOS_CACHE_DIR)
      ]);
      const existingBases = new Set(
        [...photoFiles, ...cacheFiles].map(f => path.basename(f, path.extname(f)).toLowerCase())
      );
      const existingExact = new Set([...photoFiles, ...cacheFiles]);
      const files = revEntries
        .filter(e => e.isFile() && MEDIA_EXTS.has(path.extname(e.name).toLowerCase()))
        .map(e => {
          const ext = path.extname(e.name).toLowerCase();
          const base = path.basename(e.name, path.extname(e.name)).toLowerCase();
          return {
            name: e.name,
            url: '/review-photos/' + encodeURIComponent(e.name),
            thumb: '/api/review-thumb?name=' + encodeURIComponent(e.name),
            isVideo: ext === '.mp4',
            alreadyAdded: existingExact.has(e.name) || existingBases.has(base)
          };
        });
      return sendJson(res, 200, { photos: files });
    }

    if ((req.method === 'GET' || req.method === 'HEAD') && urlPath.startsWith('/review-photos/')) {
      const fileName = path.basename(urlPath.slice('/review-photos/'.length));
      const filePath = path.join(REVIEW_DIR, fileName);
      const ext = path.extname(filePath).toLowerCase();
      return serveFileWithRange(req, res, filePath, MIME[ext] || 'application/octet-stream', 'public, max-age=3600');
    }

    if (req.method === 'GET' && urlPath === '/api/photos') {
      const [cacheEntries, photoEntries] = await Promise.all([
        fsp.readdir(PHOTOS_CACHE_DIR, { withFileTypes: true }).catch(() => []),
        fsp.readdir(PHOTOS_DIR, { withFileTypes: true }).catch(() => [])
      ]);
      const seen = new Set();
      const urls = [];
      for (const e of cacheEntries) {
        if (e.isFile() && MEDIA_EXTS.has(path.extname(e.name).toLowerCase())) {
          seen.add(e.name);
          urls.push('/photos/' + encodeURIComponent(e.name));
        }
      }
      // Also include any .mp4s in PHOTOS_DIR not yet in cache
      for (const e of photoEntries) {
        if (e.isFile() && path.extname(e.name).toLowerCase() === '.mp4' && !seen.has(e.name)) {
          urls.push('/photos/' + encodeURIComponent(e.name));
        }
      }
      return sendJson(res, 200, { photos: urls });
    }

    if ((req.method === 'GET' || req.method === 'HEAD') && urlPath.startsWith('/photos/')) {
      const fileName = path.basename(urlPath.slice('/photos/'.length));
      const cachePath = path.join(PHOTOS_CACHE_DIR, fileName);
      const filePath = fs.existsSync(cachePath) ? cachePath : path.join(PHOTOS_DIR, fileName);
      const ext = path.extname(filePath).toLowerCase();
      return serveFileWithRange(req, res, filePath, MIME[ext] || 'application/octet-stream', 'public, max-age=86400');
    }

    // Static files under PUBLIC_DIR with strict traversal guard
    const rel = urlPath === '/' ? 'index.html' : urlPath.replace(/^\/+/, '');
    const fullPath = path.resolve(PUBLIC_DIR, rel);
    if (fullPath === PUBLIC_DIR || fullPath.startsWith(PUBLIC_DIR + path.sep)) {
      const ext = path.extname(fullPath).toLowerCase();
      return serveFileWithRange(req, res, fullPath, MIME[ext] || 'application/octet-stream', ext === '.html' ? 'no-cache' : 'public, max-age=86400');
    }

    res.writeHead(404);
    res.end('Not found');
  } catch (err) {
    console.error('Request error:', err);
    if (!res.headersSent) {
      res.writeHead(500);
      res.end('Internal server error');
    }
  }
});

process.on('uncaughtException', (err) => {
  console.error('Uncaught exception (kept alive):', err && err.message ? err.message : err);
});
process.on('unhandledRejection', (err) => {
  console.error('Unhandled rejection (kept alive):', err && err.message ? err.message : err);
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`Kitchen Display v2 running on http://0.0.0.0:${PORT}`);
});
