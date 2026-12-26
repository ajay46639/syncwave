# BeatSync (Local Network Python Edition)

Synchronized multi-device audio playback over your local Wi-Fi/LAN using a lightweight Python server.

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
   - Click **"Join Sync Session"** on each device to unlock browser audio playback.
   - Upload or select any audio file and press **Play**.
   - Use the **"Sync Now"** button anytime to force an immediate server-wide clock recalibration and hard alignment across all connected devices.
