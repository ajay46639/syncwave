<p align="center">
  <img src="static/logo.png" alt="SyncWave Logo" width="112" height="112" />
</p>

<h1 align="center">SyncWave</h1>

<p align="center">
  <strong>Low-latency, multi-device synchronized audio playback over your local Wi-Fi / LAN.</strong><br />
  No cloud, no accounts, no laggy browser streaming — just preload into RAM and play in lockstep on the hardware audio clock.
</p>

<p align="center">
  <a href="https://github.com/ajay46639/syncwave/releases/latest">
    <img src="https://img.shields.io/badge/Download-Latest%20Android%20APK-00d2a0?style=for-the-badge&logo=android&logoColor=06211a" alt="Download Latest Android APK" />
  </a>
  <img src="https://img.shields.io/badge/Python-3.10+-6c5ce7?style=for-the-badge&logo=python&logoColor=white" alt="Python 3.10+" />
  <img src="https://img.shields.io/badge/FastAPI-WebSocket-009688?style=for-the-badge&logo=fastapi&logoColor=white" alt="FastAPI" />
  <img src="https://img.shields.io/badge/Web%20Audio%20API-Hardware%20Clock-1f2538?style=for-the-badge" alt="Web Audio API" />
</p>

---

> **Important:** Make sure the **host** (PC, Android app host, or Termux phone) and **every guest device** are connected to the **same Wi-Fi / LAN network** (or the same mobile hotspot). Guest devices cannot connect across separate networks or mobile data.

---

## Download Android App (APK)

- **Latest Release:** [Download from GitHub Releases](https://github.com/ajay46639/syncwave/releases/latest)
- **Host & Join directly inside the app:** The Android APK includes an embedded NanoHTTPD/NanoWSD host server (**Host Room on This Phone** — no PC or Termux needed!) and forces all host/LAN/QR URLs to open right inside the app's WebView (never kicking out to Chrome).
- **No app required for guests:** Anyone on the same Wi-Fi can simply scan the QR code with their normal phone camera and join right in their browser.
- **Installing the APK:**
  1. Download the desired `.apk` from the table below (or [GitHub Releases](https://github.com/ajay46639/syncwave/releases/latest)) on your Android phone.
  2. Open the file and allow **"Install unknown apps"** when Android prompts you.
  3. Open **SyncWave** — it opens directly into the music app! Go to the **BeatSync** tab whenever you want to **Host Room / QR** or **Join Room (QR)**.

### Releases & APK Versions

| Version | Status | Size | Highlights | Download |
| --- | --- | --- | --- | --- |
| **`v2.6.1`** | **Current Stable *(Latest)*** | 108.27 MB | Fixed mini-player Pause/Play & Next in Solo Mode with crisp circular SVG icons, real native Google ML Kit camera QR scanner (`SyncWaveNative` bridge + optional `Enter URL`), and loopback HTTP `/api/host/*` endpoints so **Host Room** works reliably for guest browsers | [Download Latest (GitHub Releases)](https://github.com/ajay46639/syncwave/releases/latest) |
| **`v2.6.0`** | Archived | 108.27 MB | In-app QR button, 5s WebSocket heartbeat, true solo local playback, manual `Host Room` / `Stop Hosting`, no unlock banner, live per-device `−10/−5/0/+5/+10ms` micro-nudge (`+5ms` = forward), Spotify-style Library rows + `⋮` bottom-sheet menu, animated device accordion drawers, custom modals/pickers, removed version badge, fixed BeatSync banner clipping | [GitHub Releases](https://github.com/ajay46639/syncwave/releases) |
| **`v2.5.0`** | Archived | 108.23 MB | Locked fixed 3-tab app shell (zero horizontal scroll), merged Library + Storage manager, download-only Home screen, BeatSync-only upload + room controls, auto-opens straight into the music app (no startup host prompt) | [GitHub Releases](https://github.com/ajay46639/syncwave/releases) |
| **`v2.4.0`** | Archived | 108.23 MB | Flexible `yt-dlp` format fallback (`bestaudio/best`, retry without `-f`, `.opus`/`.webm`/`.ogg`/`.m4a`/`.mp3` container lookup) | [GitHub Releases](https://github.com/ajay46639/syncwave/releases) |
| **`v2.3.0`** | Archived | 108.23 MB | `yt-dlp` 403 fix (`player_client` args + auto-update), Android safe-area notch insets, rock-solid native APK User-Agent detection, browser `BeatSync` default tab | [GitHub Releases](https://github.com/ajay46639/syncwave/releases) |
| **`v2.2.0`** | Archived | 108.19 MB | Initial standalone music app UI, Liked Songs, permanent storage API, Library search/sort, Android `MediaStore` music, embedded `youtubedl-android` + `ffmpeg`, background/lock-screen playback service | [GitHub Releases](https://github.com/ajay46639/syncwave/releases) |
| **`v2.1.0`** | Archived | 33.26 MB | Embedded Android host parity, saved custom device names, WebView-pinned QR/LAN navigation, 5s auto-ready, drag-and-drop queue, per-device volume | [syncwave-v2.1.0.apk](https://github.com/ajay46639/syncwave/raw/main/releases/syncwave-v2.1.0.apk) |
| **`v1.1.0`** | Archived | 33.26 MB | Embedded NanoHTTPD/NanoWSD Android host server & offline ZXing QR generator | [syncwave-v1.1.0.apk](https://github.com/ajay46639/syncwave/raw/main/releases/syncwave-v1.1.0.apk) |
| **`v1.0.0`** | Archived | 29.75 MB | Initial Capacitor Android wrapper with QR scanner, saved host & circular SyncWave logo | [syncwave-v1.0.0.apk](https://github.com/ajay46639/syncwave/raw/main/releases/syncwave-v1.0.0.apk) |
| **`debug`** | Legacy | 29.75 MB | Original unversioned debug build | [SyncWave-debug.apk](https://github.com/ajay46639/syncwave/raw/main/releases/SyncWave-debug.apk) |

> **Note:** Grab the latest **`v2.6.1`** APK (and `v2.2.0`–`v2.6.0` builds) from [GitHub Releases](https://github.com/ajay46639/syncwave/releases/latest) — APKs over 100 MB (with bundled `youtubedl-android` + `ffmpeg`) are distributed via GitHub Releases rather than committed directly to Git. Earlier lightweight APKs (`v1.0.0`, `v1.1.0`, `v2.1.0`, `debug`) are archived directly in [`releases/`](./releases/).

---

## How It Started & Evolution

- Started as a lightweight local Python server inspired by BeatSync to play music across phones and laptops over Wi-Fi without Bluetooth lag or cloud accounts.
- Early versions streamed with an HTML5 `<audio>` tag and periodic 2-second drift corrections, which still suffered from noticeable 300ms+ decoder startup latency.
- **The fix:** Replaced continuous drift-chasing with **full RAM preloading (`AudioBuffer`) + a 2.5-second scheduled future start** on the Web Audio API hardware clock — once all devices start at the exact same timestamp, they stay locked in sync naturally.
- Grew from a PC-only script into a standalone **Android APK** with an embedded **NanoHTTPD + NanoWSD** host server, in-app WebView navigation, background playback service, and a locked **3-tab native music app shell** (Light Mode default) that opens straight into your music.

---

## Features

- **Native 3-Tab Music App Shell (`v2.6.1`):** Clean light-mode default with Sun/Moon dark mode toggle (saved in `localStorage`), fixed non-scrolling top bar + SVG icon mini-player (working Play/Pause & Next in both Solo and BeatSync modes) + 3-tab bottom bar (zero horizontal scroll or browser rubber-banding), Android safe-area notch insets, custom modals/bottom-sheets (no native browser popups), and a compact **Built by apcreationz** footer clearly visible above the mini-player:
  - **Home:** Pure online **Search & Download** experience — search songs online or paste a URL to download permanently straight into your Library.
  - **Library:** Unified **Library + Storage manager** showing total space used (`MB`), song count, live search bar, custom sort picker (**Name**, **Date**, **Size**), **All Songs / ♥ Liked Songs** filter (`localStorage`-persisted), Spotify-style **`+` → `✓`** queue button, **`⋮`** bottom-sheet menu (**Like / Unlike**, **Add to Queue**, **Delete** with confirmation), per-song **size (MB)** and **duration (`m:ss`)**, and **Scan Phone** on Android (`MediaStore`). Tapping a row plays locally in **Solo Mode** without affecting the BeatSync room.
  - **BeatSync:** Manual room controls (**Host Room / Stop Hosting / Invite QR**, **Scan Host QR** inside APK), **`+ Upload Audio`** *(upload lives exclusively in BeatSync)*, **`Ready (5s)`** countdown handshake, `X / Y Ready` pill, **Play / Pause / Next ⏭ / Stop Local / ⟳ Sync Now**, live **`−10/−5/0/+5/+10ms`** micro-nudge (`+5ms` = forward), desktop + mobile **drag-and-drop Up Next Queue**, and **Devices** list with `✎` rename icons and animated accordion drawers (**Volume / Mute**, **Live Sync Tuning**, **Stop / Resume**).
- **Auto-Launch Music App & Browser Gating:** The Android APK opens straight into the music app (silently starting the local engine without prompting to host or showing a persistent notification until you play music or tap **Host Room / QR**). Regular web browsers default directly to the **BeatSync** tab (with `+ Upload Audio`, queue, sync, and room controls) and show a clean Android app download card on `Home` and `Library`.
- **Start-Time Sync (No Continuous 2-Second Drift Loop):** Instead of constantly nudging `playbackRate` every 2 seconds, every device decodes audio into RAM (`AudioBuffer`), runs a 10-ping lowest-RTT NTP burst, completes the Ready-check handshake, and schedules `AudioBufferSourceNode.start(audioCtx.currentTime + delaySeconds, offsetSeconds)` 2.5 seconds ahead — plus manual **`⟳ Sync Now`** anytime.
- **Mobile Hosting Without Termux or PC:** The embedded **NanoHTTPD + NanoWSD** server inside the Android APK serves both the host WebView and guest browsers via an offline ZXing QR code, with WebView-pinned local/LAN navigation.
- **Universal URL Import & Search (`yt-dlp` + `ffmpeg`):** Pull audio from links or search directly on PC/Termux hosts (`asyncio.to_thread`), and natively on Android via the embedded `youtubedl-android` + `ffmpeg` downloader (saved permanently in `files/music/`).
- **Background & Lock-Screen Playback (Android):** Dedicated `SyncWavePlaybackService` foreground service (`foregroundServiceType="mediaPlayback"`) holding `WakeLock` and `WifiLock` with a persistent media notification (**Play / Pause / Stop**), keeping both solo playback and BeatSync LAN hosting alive with the screen locked.
- **Auto-Play Next Queue Song:** When a track ends (or **Next ⏭** is tapped), all connected devices auto-load, auto-report ready immediately, and auto-start in lockstep with a `2.5s` countdown.
- **QR Code Invite, mDNS & Auto-Open `start.bat`:** Double-clicking `start.bat` on Windows installs dependencies via `python -m pip`, auto-opens `http://127.0.0.1:8000` in your browser, prints an ASCII QR code, serves `/api/qr`, and advertises `_beatsync._tcp.local.` via Zeroconf.

---

## Quick Start (Host Setup)

### Windows (PC Host)
1. Install [Python 3.10+](https://www.python.org/downloads/) (check **"Add Python to PATH"**).
2. *(Recommended)* Install `ffmpeg` so `yt-dlp` imports convert cleanly to 192 kbps `.mp3`:
   ```powershell
   winget install Gyan.FFmpeg
   ```
3. Double-click **`start.bat`** (or run in PowerShell):
   ```powershell
   python -m pip install -r requirements.txt
   python server.py
   ```
4. Note the **Network Access** URL printed in the terminal (e.g., `http://192.168.1.45:8000`) and the ASCII QR code.

### macOS / Linux (PC Host)
```bash
bash start.sh
```
*(Or manually run `python3 -m pip install -r requirements.txt && python3 server.py`.)*

### Android Phone Host (Termux)
Host a room directly from an Android phone using [Termux](https://f-droid.org/packages/com.termux/):
```bash
bash start-termux.sh
```
This installs `python`, `ffmpeg`, and all Python requirements via `python -m pip`, then launches `server.py`.

---

## How to Link & Use Devices

1. **Connect to the same Wi-Fi / hotspot** on the host and every listener device.
2. **Join the room:**
   - **Browser guests:** Scan the terminal QR code (or click **Invite / QR** in the host UI header) with your phone camera, or type the `http://<host-ip>:8000` URL into Chrome / Safari / Edge.
   - **Android APK users:** Open **SyncWave** (it launches right into your music app). Switch to the **BeatSync** tab and tap **Join Room (QR)** to scan another host's QR code, or tap **Host Room / QR** to host on your phone.
3. **Unlock audio:** Tap **Join Sync Session** on every device once (required by browsers to unlock Web Audio playback and run the initial 10-ping clock calibration burst).
4. **Add music:**
   - Click **+ Upload Audio** to upload local audio files (`.mp3`, `.wav`, `.ogg`, `.m4a`, `.flac`, `.aac`, `.webm`).
   - Or paste a URL / type a song name in the **Shared Playlist** bar and click **Import URL** or **Search**.
   - Uploading a new song while another track is loaded **does not interrupt playback** — it joins the **Up Next Queue** automatically.
5. **Play in sync:**
   - Wait for the header readiness counter to show all devices ready (e.g., `2/2 devices ready`).
   - Press **Play**. All devices show a synchronized **2.5s countdown** (`Starting in 2.4s...`) and start together on their hardware audio clocks.
6. **Fine-tune with `⟳ Sync Now` & Latency Offset:**
   - Tap **⟳ Sync Now** anytime to trigger a fresh 10-ping NTP burst across all devices and re-anchor playback `+2.5s` ahead.
   - Because network clock sync cannot measure Bluetooth or speaker output latency, use the local **Latency Offset** slider on any device that sounds slightly off:

| What you hear on THIS device | Action | Effect |
| --- | --- | --- |
| Sounds **BEHIND / LATE** (e.g., Bluetooth headphones) | Slide **LEFT (−)** or tap **`−10ms`** / **`−5ms`** | Plays **earlier** (pulls audio forward) |
| Sounds **AHEAD / EARLY** | Slide **RIGHT (+)** or tap **`+5ms`** / **`+10ms`** | Plays **later** (pushes audio back) |
| Perfectly locked in | Tap **`Reset (0ms)`** | Pure network clock sync |

---

## Architecture

```mermaid
flowchart LR
    H["Host Server (server.py)<br/>FastAPI + WebSocket + Zeroconf"]
    Y["yt-dlp + ffmpeg<br/>(Background Thread)"]
    M["music/<br/>Local Audio Files"]
    B1["PC / Phone Browser<br/>Web Audio API Preload"]
    A1["Android APK (Capacitor)<br/>QR Scanner + Saved Host"]

    Y --> M
    M --> H
    H <-->|"NTP pings, state,<br/>queue, ready checks"| B1
    H <-->|"NTP pings, state,<br/>queue, ready checks"| A1
    H -->|"GET /api/qr & /api/info"| B1
    H -->|"GET /api/qr"| A1
```

### API & WebSocket Endpoints

| Endpoint | Method | Purpose |
| --- | --- | --- |
| `/` | `GET` | Serves the SyncWave web client (`static/index.html`) |
| `/ws` | `WS` | Clock pings, room state, readiness, queue, and sync reports |
| `/api/tracks` | `GET` | Lists playable audio files in `music/` (plus Android `MediaStore` tracks) |
| `/api/storage` | `GET` | Returns every track's `size_bytes`, `duration_sec`, and `total_bytes` |
| `/api/tracks/{filename}` | `DELETE` | Safely deletes a host track and cleans it from the queue |
| `/api/upload` | `POST` | Uploads an audio file without interrupting active playback |
| `/api/import-url` | `POST` | Downloads audio from a URL via `yt-dlp` in a background thread |
| `/api/search?q=...` | `GET` | Returns top 5 `yt-dlp` search results (`extract_flat=True`) |
| `/api/info` | `GET` | Returns host name, LAN URL, and port |
| `/api/qr` | `GET` | Generates a PNG QR code encoding the host LAN URL |

---

## Tech Stack

- **Backend (PC / Termux):** Python 3.10+, FastAPI, Uvicorn (WebSockets + async static serving)
- **Embedded Host (Android):** Java, NanoHTTPD (`2.3.1`), NanoWSD (`2.3.1`), ZXing Core (`3.5.3`) for offline QR PNGs, Android `MediaStore` & `MediaMetadataRetriever`
- **Background Service (Android):** `SyncWavePlaybackService` (`mediaPlayback` foreground service with `WakeLock`, `WifiLock`, and media notification)
- **Audio Engine:** Web Audio API (`AudioContext`, `decodeAudioData`, `GainNode`, `AudioBufferSourceNode`)
- **Clock Sync:** 10-ping lowest-RTT NTP-style WebSocket burst + Ready handshake + 2.5s future hardware-clock start
- **Media Import:** `yt-dlp` + `ffmpeg` (Python host) and `youtubedl-android:0.18.1` + `ffmpeg:0.18.1` (Android APK)
- **Discovery & Invite:** `qrcode[pil]` (terminal ASCII + `/api/qr` PNG) and `zeroconf` (`_beatsync._tcp.local.`)
- **Mobile App:** Capacitor (`@capacitor/android`, `@capacitor/preferences`, `@capacitor-mlkit/barcode-scanning`)
- **Frontend:** Vanilla HTML/CSS/JavaScript (zero build step)

---

## Project Structure

```text
syncwave/
├── server.py               # FastAPI server, WebSocket sync, queue, storage API, yt-dlp, QR & mDNS
├── requirements.txt        # Python dependencies
├── start.bat               # Windows host launcher (auto-opens browser)
├── start.sh                # macOS / Linux host launcher
├── start-termux.sh         # Android Termux host launcher
├── static/
│   ├── index.html          # 3-tab web & embedded client (Home, Library, BeatSync + Invite QR)
│   ├── logo.png            # Circular SyncWave logo (512x512)
│   └── favicon.png         # Circular favicon (64x64)
├── music/                  # Local/uploaded/imported audio files (gitignored)
├── releases/               # Archived lightweight APKs (v1.0.0, v1.1.0, v2.1.0, debug); v2.2.0–v2.5.0 on GitHub Releases
└── android-app/            # Capacitor Android app, Gradle project & embedded Java host
    ├── capacitor.config.json
    ├── www/                # Silent local-engine splash (auto-opens music app)
    └── android/app/src/main/java/com/apcreationz/beatsync/
        ├── MainActivity.java             # WebView LAN lock, safe-area insets, UA tag, yt-dlp init & auto-update
        ├── BeatSyncHostPlugin.java       # Capacitor bridge (silent/hosting server modes, permissions, media actions)
        ├── BeatSyncServer.java           # Embedded NanoHTTPD/NanoWSD host + MediaStore + resilient yt-dlp
        └── SyncWavePlaybackService.java  # Foreground service (WakeLock, WifiLock, notification)
```

---

## Building the Android APK from Source

Requires **Node.js 18+**, **JDK 17 or 21**, and the **Android SDK** (`ANDROID_HOME` configured):

```powershell
cd android-app
npm install
npx cap sync android
cd android
.\gradlew.bat assembleDebug
```

Output APK: `android-app/android/app/build/outputs/apk/debug/app-debug.apk`

---

## Troubleshooting

- **Devices can't open the host URL:**
  - Verify both devices are on the **exact same Wi-Fi network** (watch out for Guest Wi-Fi or AP/client isolation on routers).
  - On Windows, allow Python / TCP port **8000** through **Windows Defender Firewall** on Private networks.
- **Search / Import URL returns `404 Not Found`:**
  - Restart `python server.py` after pulling new changes (press `Ctrl+C`, then start again) and hard-refresh the browser (`Ctrl+Shift+R`).
- **Downloads aren't converted to `.mp3`:**
  - Install `ffmpeg` and ensure it is on `PATH`. Without `ffmpeg`, SyncWave still saves and plays native `.m4a` / `.ogg` / `.webm` audio.
- **`WinError 10054` traceback on Windows:**
  - Harmless `asyncio` `ProactorEventLoop` message printed when a browser tab refreshes or closes abruptly — the server keeps running normally.
- **`mDNS skipped` message on startup:**
  - Some routers, hotspots, or Termux environments block multicast UDP. The server continues working normally; connect via QR code or LAN URL.
- **One device sounds slightly echoed:**
  - Tap **⟳ Sync Now** first, then adjust that device's **Latency Offset** slider (`−` if behind, `+` if ahead).

---

## Roadmap

- Optional room codes for remote / internet-assisted sync rooms beyond local Wi-Fi.
- Further standalone Android polish (per-ABI split APKs for smaller downloads and richer lock-screen seek controls).
- Optional playlist & Liked Songs export/import as JSON.

---

## Contributing & License

Contributions, bug reports, and suggestions are welcome — open an issue or submit a pull request on GitHub.

> **License:** No `LICENSE` file is currently included in this repository. All rights reserved by the author unless a license file is added.

---

<p align="center">
  <a href="https://apcreationz.vercel.app" target="_blank" rel="noopener noreferrer">
    <img src="https://img.shields.io/badge/Built%20by-apcreationz%20%E2%86%97-5b5bf7?style=flat-square&logoColor=white&labelColor=f6f7fb" alt="Built by apcreationz" />
  </a>
</p>
