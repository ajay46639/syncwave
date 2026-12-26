# SyncWave (Local Network Python Edition)

Synchronized multi-device audio playback over your local Wi-Fi/LAN using a lightweight Python server.

## Hosting & Joining

- **PC Host (Windows):** Run `start.bat` (or `python -m pip install -r requirements.txt` then `python server.py`).
- **PC Host (Mac / Linux):** Run `bash start.sh`.
- **Android Phone Host (Termux):** Run `bash start-termux.sh` (installs `python`, `ffmpeg`, and Python packages via `python -m pip install -r requirements.txt`, then starts `server.py`).
- **Guests (Zero Install):** Scan the QR code printed in the host terminal or click **Invite / QR** in the top header and scan with any phone camera to join directly in the browser.
- **Auto-Discovery (mDNS):** The server advertises `_beatsync._tcp.local.` via Zeroconf when supported by your LAN/OS (gracefully skipped if multicast is blocked).

## Quick Start

1. **Install Dependencies:**
   ```bash
   pip install -r requirements.txt
   ```

2. **Run the Server:**
   ```bash
   python server.py
   ```

3. **Connect Devices:**
   - Open the Network Access URL printed in the terminal (e.g., `http://192.168.1.45:8000`) on all devices connected to the same Wi-Fi/LAN.
   - Click **"Join Sync Session"** on each device to unlock browser audio playback and run a clock calibration burst.
   - Upload or select any audio file. Wait until devices finish preloading (`2/2 devices ready`), then press **Play**.
   - Use the **"⟳ Sync Now"** button anytime to run a fresh clock calibration burst and re-anchor the track timeline 2.5 seconds ahead across all devices.

## How v3 Sync Works

- **Full Preload + Ready Check:** Instead of streaming via `<audio>`, every client fetches the full track as an `ArrayBuffer`, decodes it into RAM with the Web Audio API (`decodeAudioData`), and reports readiness (`ready_count/total_count` in the header).
- **2.5s Scheduled Hardware-Clock Start:** `play`, `seek` (while playing), and `Sync Now` schedule `anchor_server_ms` 2.5 seconds in the future. Each client triggers `AudioBufferSourceNode.start(audioCtx.currentTime + delaySeconds, offsetSeconds)` directly on the hardware audio clock while showing a live countdown (`Starting in 2.4s...`).
- **Lowest-RTT Burst Calibration:** Clients run a rapid 10-ping NTP-style WebSocket burst on connect, on clicking **Join Sync Session**, and on manual **Sync Now**, selecting the lowest-RTT sample (no continuous 2-second drift loop or `playbackRate` nudging).
- **Per-Device Latency Offset & Sync Guide:** A local **Latency Offset** slider (`-100ms` to `+100ms`, saved in `localStorage`) plus `−10ms` / `−5ms` / `Reset` / `+5ms` / `+10ms` nudge buttons shifts `delaySeconds` on that device to compensate for Bluetooth headphones or slower phone audio pipelines. An on-screen **Sync Direction Guide** compares connected devices' `Best RTT` and manual offset after **Sync Now**:
  - Sounds **BEHIND** (late / Bluetooth)? Slide **LEFT (−)** to play earlier.
  - Sounds **AHEAD** (early)? Slide **RIGHT (+)** to delay playback.
- **Non-Interrupting Uploads & Shared Queue:** Uploading a new song while a track is already loaded never interrupts or replaces playback—it is added to the **Up Next Queue** (and Shared Playlist) automatically. Use **`+ Queue`** on any track to queue it without disturbing playback, click any queued item (or **Next ⏭**) to switch when ready, and remove items anytime with **`×`** or **Clear**.
- **URL Import & Search (`yt-dlp`):** Paste an audio/video URL to download directly into `music/`, or search by song name to pick from 5 results. Install `ffmpeg` on the host machine (available on `PATH`) so `yt-dlp` can convert downloads cleanly to `.mp3` (192 kbps); if `ffmpeg` is missing, it falls back gracefully to the native playable audio extension (`.m4a` / `.webm` / `.ogg`).
