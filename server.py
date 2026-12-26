import json
import os
import socket
import time
from pathlib import Path
from typing import Dict, List, Optional

import uvicorn
from fastapi import FastAPI, File, UploadFile, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, HTMLResponse
from fastapi.staticfiles import StaticFiles

app = FastAPI(title="BeatSync Local Server")

BASE_DIR = Path(__file__).resolve().parent
STATIC_DIR = BASE_DIR / "static"
MUSIC_DIR = BASE_DIR / "music"

STATIC_DIR.mkdir(exist_ok=True)
MUSIC_DIR.mkdir(exist_ok=True)

app.mount("/static", StaticFiles(directory=str(STATIC_DIR)), name="static")
app.mount("/music", StaticFiles(directory=str(MUSIC_DIR)), name="music")


def get_local_ip() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


def server_now_ms() -> float:
    return time.time() * 1000.0


class RoomState:
    def __init__(self):
        self.track_url: Optional[str] = None
        self.track_name: Optional[str] = None
        self.is_playing: bool = False
        self.anchor_server_ms: float = server_now_ms()
        self.anchor_position_sec: float = 0.0
        self.clients: Dict[WebSocket, dict] = {}

    def get_current_position_sec(self, at_server_ms: Optional[float] = None) -> float:
        now = at_server_ms if at_server_ms is not None else server_now_ms()
        if not self.is_playing:
            return self.anchor_position_sec
        elapsed_sec = max(0.0, (now - self.anchor_server_ms) / 1000.0)
        return self.anchor_position_sec + elapsed_sec

    def to_payload(self, force_sync: bool = False) -> dict:
        return {
            "type": "state",
            "track_url": self.track_url,
            "track_name": self.track_name,
            "is_playing": self.is_playing,
            "anchor_server_ms": self.anchor_server_ms,
            "anchor_position_sec": self.anchor_position_sec,
            "server_now_ms": server_now_ms(),
            "client_count": len(self.clients),
            "force_sync": force_sync,
        }


state = RoomState()


def list_tracks() -> List[dict]:
    allowed = {".mp3", ".wav", ".ogg", ".m4a", ".flac", ".aac"}
    tracks = []
    for f in sorted(MUSIC_DIR.iterdir()):
        if f.is_file() and f.suffix.lower() in allowed:
            tracks.append({"name": f.name, "url": f"/music/{f.name}"})
    return tracks


existing_tracks = list_tracks()
if existing_tracks:
    state.track_url = existing_tracks[0]["url"]
    state.track_name = existing_tracks[0]["name"]


async def broadcast(message: dict):
    dead = []
    text = json.dumps(message)
    for ws in list(state.clients.keys()):
        try:
            await ws.send_text(text)
        except Exception:
            dead.append(ws)
    for ws in dead:
        state.clients.pop(ws, None)


@app.get("/", response_class=HTMLResponse)
async def index():
    return FileResponse(str(STATIC_DIR / "index.html"))


@app.get("/api/tracks")
async def get_tracks():
    return {"tracks": list_tracks()}


@app.post("/api/upload")
async def upload_track(file: UploadFile = File(...)):
    safe_name = os.path.basename(file.filename or "track.mp3")
    dest = MUSIC_DIR / safe_name
    content = await file.read()
    with open(dest, "wb") as f:
        f.write(content)

    state.track_url = f"/music/{safe_name}"
    state.track_name = safe_name
    state.is_playing = False
    state.anchor_position_sec = 0.0
    state.anchor_server_ms = server_now_ms()

    await broadcast({"type": "tracks_updated", "tracks": list_tracks()})
    await broadcast(state.to_payload())
    return {"status": "ok", "name": safe_name, "url": state.track_url}


@app.websocket("/ws")
async def websocket_endpoint(ws: WebSocket):
    await ws.accept()
    state.clients[ws] = {"name": "Device", "joined_at": server_now_ms()}
    await ws.send_text(json.dumps(state.to_payload()))
    await broadcast({"type": "clients", "client_count": len(state.clients)})

    try:
        while True:
            raw = await ws.receive_text()
            msg = json.loads(raw)
            msg_type = msg.get("type")

            if msg_type == "ping":
                await ws.send_text(
                    json.dumps(
                        {
                            "type": "pong",
                            "client_send_ms": msg.get("client_send_ms"),
                            "server_recv_ms": server_now_ms(),
                            "server_send_ms": server_now_ms(),
                        }
                    )
                )

            elif msg_type == "select_track":
                url = msg.get("url")
                name = msg.get("name")
                if url:
                    state.track_url = url
                    state.track_name = name or os.path.basename(url)
                    state.is_playing = False
                    state.anchor_position_sec = 0.0
                    state.anchor_server_ms = server_now_ms()
                    await broadcast(state.to_payload())

            elif msg_type == "play":
                if not state.track_url:
                    continue
                start_delay_ms = 350.0
                target_start_ms = server_now_ms() + start_delay_ms
                pos = float(msg.get("position_sec", state.get_current_position_sec()))
                state.is_playing = True
                state.anchor_position_sec = max(0.0, pos)
                state.anchor_server_ms = target_start_ms
                await broadcast(state.to_payload())

            elif msg_type == "pause":
                pos = float(msg.get("position_sec", state.get_current_position_sec()))
                state.is_playing = False
                state.anchor_position_sec = max(0.0, pos)
                state.anchor_server_ms = server_now_ms()
                await broadcast(state.to_payload())

            elif msg_type == "seek":
                pos = max(0.0, float(msg.get("position_sec", 0.0)))
                if state.is_playing:
                    target_ms = server_now_ms() + 250.0
                    state.anchor_position_sec = pos
                    state.anchor_server_ms = target_ms
                else:
                    state.anchor_position_sec = pos
                    state.anchor_server_ms = server_now_ms()
                await broadcast(state.to_payload())

            elif msg_type == "sync_now":
                # Manual global re-sync requested by a client:
                # 1. Tell all clients to immediately re-calibrate NTP clock offset
                await broadcast({"type": "recalibrate"})
                # 2. Re-anchor current timeline and schedule a synchronized align across all devices
                if not state.track_url:
                    await broadcast(state.to_payload(force_sync=True))
                    continue

                if state.is_playing:
                    # Capture exact server timeline position at +300ms in the future
                    schedule_delay_ms = 300.0
                    target_server_ms = server_now_ms() + schedule_delay_ms
                    target_pos = state.get_current_position_sec(at_server_ms=target_server_ms)
                    state.anchor_position_sec = max(0.0, target_pos)
                    state.anchor_server_ms = target_server_ms
                else:
                    state.anchor_server_ms = server_now_ms()

                await broadcast(state.to_payload(force_sync=True))

    except WebSocketDisconnect:
        state.clients.pop(ws, None)
        await broadcast({"type": "clients", "client_count": len(state.clients)})
    except Exception:
        state.clients.pop(ws, None)
        await broadcast({"type": "clients", "client_count": len(state.clients)})


if __name__ == "__main__":
    local_ip = get_local_ip()
    port = 8000
    print("=" * 60)
    print("  BeatSync Local Server is Running!")
    print(f"  Local Access:   http://127.0.0.1:{port}")
    print(f"  Network Access: http://{local_ip}:{port}")
    print("  Open the Network Access URL on all devices on your Wi-Fi.")
    print("=" * 60)
    uvicorn.run(app, host="0.0.0.0", port=port, log_level="warning")
