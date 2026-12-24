<p align="center">
  <img src="docs/assets/logo-framed-picture.png" alt="Countertop Picture Show" width="780" />
</p>

<h1 align="center">Countertop Picture Show</h1>

<p align="center">
  <strong>Turn any Android tablet into a 24/7 luxury tabletop photo gallery, mechanical watch-face clock, weather station, kitchen timer, and smart home hub.</strong>
</p>

<p align="center">
  <a href="https://gmascagni.github.io/countertop/"><strong>Live Showcase Webpage</strong></a> &nbsp;&bull;&nbsp;
  <a href="docs/downloads/CountertopPictureShow_v1.10.apk"><strong>Download Public APK (v1.10)</strong></a> &nbsp;&bull;&nbsp;
  <a href="#quick-install-on-your-tablet"><strong>Quick Install</strong></a>
</p>

---

## Highlights

- **Smart Dual-Portrait Gallery & Live Video Frame** — Automatically pairs side-by-side portrait photos, plays `.mp4` / Live Photo clips with native `MediaCodec` teardown, and loops endlessly with **Repeat: ON**.
- **24/7 Stay-Alive Architecture** — Built for dedicated always-on tablets (Android 6 through Android 14+): `largeHeap`, foreground wake-lock, `onRenderProcessGone()` auto-recovery, 30s native watchdog, header-only `BitmapFactory` image probing, and seamless automatic WebView memory recycling between passes.
- **10 Collectible Watch Faces & Bedside Night Mode** — Includes Mechanical Skeleton, Chronograph, Retro Digital, and Beagle watch faces, plus multi-day Alarm Clock, ambient Sleep Sounds with gentle fade-out, and Ultra-Dim Bedside Clock.
- **Zero-Cloud Local Wi-Fi Photo Uploads** — Built-in embedded HTTP server lets anyone on your home Wi-Fi send photos/videos from their phone or PC directly to the tablet (`http://<tablet-ip>:8080/upload.html`) with automatic 1400px HD optimization, plus microSD card auto-discovery and automatic filename deduplication.
- **Kitchen Command Center** — Live local weather + NWS alerts + AQI, streaming radio & local SD music, live headlines ticker, multi-timers & stopwatch, seasonal themes (Spring, Summer, Fall, Winter, Christmas, Halloween, Thanksgiving, 4th of July), and optional Gemini voice assistant.

---

## Quick Install on Your Tablet

1. Download **[CountertopPictureShow_v1.10.apk](docs/downloads/CountertopPictureShow_v1.10.apk)** directly on your Android tablet (Android 6.0 / API 23+).
   - The public APK includes **11 scenic sample photos** (landscape & portrait) so you can preview both single and dual-portrait layouts immediately, with **zero personal data or API keys** bundled.
2. Tap the downloaded APK in your notification shade and allow installs from Chrome/Files if prompted.
3. Add your own photos anytime:
   - **Phone/PC over Wi-Fi (easiest):** Tap **Pick** on the tablet's Photo Frame box, open the displayed `http://<tablet-ip>:8080/upload.html` address from your phone/PC, and upload.
   - **microSD / Internal Storage:** Drop `.jpg`, `.jpeg`, `.png`, `.webp`, or `.mp4` files into `KitchenHub/Photos` and tap **Pick → Refresh Photos**.

---

## Project Structure

- `docs/` — Cutting-edge GitHub Pages showcase website ([docs/index.html](docs/index.html)) & public release APK ([docs/downloads/CountertopPictureShow_v1.10.apk](docs/downloads/CountertopPictureShow_v1.10.apk)).
- `android-app/` — Standalone Android Gradle project (`com.mascagni.photoviewer`, `minSdk 23`, `targetSdk 34`, `compileSdk 35`):
  - `MainActivity.java` — Kiosk WebView host with `onRenderProcessGone()` crash recovery, native heartbeat watchdog, wake-lock, seamless WebView recycling, and native mic recording bridge.
  - `KitchenHttpServer.java` — Bounded-thread-pool NanoHTTPD server with header-only image dimension scanning, filename deduplication, microSD auto-discovery, Wi-Fi uploads, weather, radio streams, news, TTS, and optional Gemini assistant.
  - `app/src/main/assets/web/` — Complete self-contained web UI (`index.html`, `upload.html`, watch faces, seasonal artwork).
  - `app/src/main/assets/config.example.json` — Copy to `config.json` locally and add your own `GEMINI_API_KEY` if you want to enable the voice assistant.
- `web-server/` — Companion Node.js server (`server.js`) for local Wi-Fi APK deployment (`install.html`) and media curation (`picker.html`).
- `build-public-apk.ps1` — Builds a clean public release APK with scenic sample photos and no local secrets.
- `build-apk.ps1` — Builds your personal APK with your local `assets/photos/` and `config.json`.

---

## Building From Source

```powershell
# Clean public release APK (scenic samples only)
powershell -NoProfile -ExecutionPolicy Bypass -File .\build-public-apk.ps1

# Personal local APK (uses your local assets/photos and config.json)
powershell -NoProfile -ExecutionPolicy Bypass -File .\build-apk.ps1
```
