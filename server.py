import asyncio
import importlib.util
import io
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import time
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Dict, List, Optional

import uvicorn
from fastapi import FastAPI, File, HTTPException, Query, UploadFile, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, HTMLResponse, Response
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

SERVER_PORT = 8000
_zeroconf_instance = None
_zeroconf_service_info = None


def get_local_ip() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


def _register_mdns_sync(port: int):
    global _zeroconf_instance, _zeroconf_service_info
    try:
        from zeroconf import ServiceInfo, Zeroconf

        local_ip = get_local_ip()
        host = socket.gethostname()
        safe_host = re.sub(r"[^A-Za-z0-9-]+", "-", host).strip("-") or "SyncWave"
        service_type = "_beatsync._tcp.local."
        service_name = f"{safe_host}.{service_type}"
        info = ServiceInfo(
            type_=service_type,
            name=service_name,
            addresses=[socket.inet_aton(local_ip)],
            port=port,
            properties={
                "name": host,
                "url": f"http://{local_ip}:{port}",
            },
            server=f"{safe_host}.local.",
        )
        zc = Zeroconf()
        zc.register_service(info)
        _zeroconf_instance = zc
        _zeroconf_service_info = info
        print(f"  mDNS active:    {service_name} -> http://{local_ip}:{port}")
    except Exception as exc:
        print(f"  mDNS skipped:   {exc}")


def _unregister_mdns_sync():
    global _zeroconf_instance, _zeroconf_service_info
    try:
        if _zeroconf_instance is not None and _zeroconf_service_info is not None:
            _zeroconf_instance.unregister_service(_zeroconf_service_info)
        if _zeroconf_instance is not None:
            _zeroconf_instance.close()
    except Exception:
        pass
    finally:
        _zeroconf_instance = None
        _zeroconf_service_info = None


def print_qr_in_terminal(url: str) -> None:
    try:
        import qrcode

        qr = qrcode.QRCode(border=1)
        qr.add_data(url)
        qr.make(fit=True)
        print("  Scan QR to join:")
        qr.print_ascii(invert=True)
    except Exception as exc:
        print(f"  (Terminal QR unavailable: {exc})")


async def _heartbeat_pruner_loop():
    while True:
        await asyncio.sleep(5)
        now = server_now_ms()
        stale = [
            ws
            for ws, c in list(state.clients.items())
            if (now - float(c.get("last_seen_ms", now))) > CLIENT_HEARTBEAT_TIMEOUT_MS
        ]
        if stale:
            for ws in stale:
                state.clients.pop(ws, None)
                try:
                    await ws.close(code=1001, reason="heartbeat timeout")
                except Exception:
                    pass
            await broadcast(state.to_clients_payload())
            await broadcast(state.to_sync_summary_payload())
            await broadcast(state.to_orbit_payload())
            await maybe_trigger_all_ready_autoplay()


@asynccontextmanager
async def lifespan(_app: FastAPI):
    await asyncio.to_thread(_register_mdns_sync, SERVER_PORT)
    pruner_task = asyncio.create_task(_heartbeat_pruner_loop())
    try:
        yield
    finally:
        pruner_task.cancel()
        try:
            await pruner_task
        except (asyncio.CancelledError, Exception):
            pass
        await asyncio.to_thread(_unregister_mdns_sync)


app = FastAPI(title="SyncWave Local Server", lifespan=lifespan)

BASE_DIR = Path(__file__).resolve().parent
STATIC_DIR = BASE_DIR / "static"
_DEFAULT_MUSIC_DIR = Path.home() / "Music" / "SyncWave"
try:
    _DEFAULT_MUSIC_DIR.mkdir(parents=True, exist_ok=True)
    MUSIC_DIR = _DEFAULT_MUSIC_DIR
except OSError:
    MUSIC_DIR = BASE_DIR / "music"
    MUSIC_DIR.mkdir(parents=True, exist_ok=True)
STEMS_DIR = MUSIC_DIR / "stems"
FUTURE_START_DELAY_MS = 2500.0
CLIENT_HEARTBEAT_TIMEOUT_MS = 20000.0
STEM_NAMES = ("vocals", "drums", "bass", "other")
VALID_STEMS = ("full",) + STEM_NAMES


def normalize_stems(raw_stems=None, fallback_single: Optional[str] = None) -> List[str]:
    items: List[str] = []
    if isinstance(raw_stems, (list, tuple, set)):
        items = [str(s).strip().lower() for s in raw_stems if isinstance(s, str)]
    elif isinstance(raw_stems, str):
        items = [raw_stems.strip().lower()]
    elif isinstance(fallback_single, str):
        items = [fallback_single.strip().lower()]

    if "full" in items:
        return ["full"]

    selected = {s for s in items if s in STEM_NAMES}
    if not selected or len(selected) == len(STEM_NAMES):
        return ["full"]

    return [s for s in STEM_NAMES if s in selected]

try:
    HAS_STEM_SPLITTER = importlib.util.find_spec("demucs_onnx") is not None
except Exception:
    HAS_STEM_SPLITTER = False

STATIC_DIR.mkdir(exist_ok=True)
MUSIC_DIR.mkdir(parents=True, exist_ok=True)
STEMS_DIR.mkdir(parents=True, exist_ok=True)

app.mount("/static", StaticFiles(directory=str(STATIC_DIR)), name="static")
app.mount("/music", StaticFiles(directory=str(MUSIC_DIR)), name="music")


def server_now_ms() -> float:
    return time.time() * 1000.0


class RoomState:
    def __init__(self):
        self.track_url: Optional[str] = None
        self.track_name: Optional[str] = None
        self.is_playing: bool = False
        self.auto_play_pending: bool = False
        self.anchor_server_ms: float = server_now_ms()
        self.anchor_position_sec: float = 0.0
        self.clients: Dict[WebSocket, dict] = {}
        self.queue: List[dict] = []
        self._next_queue_id: int = 1
        self._next_client_id: int = 1
        self.orbit: dict = {
            "enabled": False,
            "period_sec": 8,
            "direction": "cw",
            "start_server_ms": 0.0,
            "order": [],
        }

    def sync_orbit_order(self) -> None:
        connected_ids = [str(c["id"]) for c in self.clients.values()]
        connected_set = set(connected_ids)
        new_order = [cid for cid in self.orbit.get("order", []) if cid in connected_set]
        for cid in connected_ids:
            if cid not in new_order:
                new_order.append(cid)
        self.orbit["order"] = new_order

    def to_orbit_dict(self) -> dict:
        self.sync_orbit_order()
        return {
            "enabled": bool(self.orbit.get("enabled", False)),
            "period_sec": float(self.orbit.get("period_sec", 8)),
            "direction": "ccw" if self.orbit.get("direction") == "ccw" else "cw",
            "start_server_ms": float(self.orbit.get("start_server_ms", 0.0)),
            "order": list(self.orbit.get("order", [])),
        }

    def to_orbit_payload(self) -> dict:
        return {
            "type": "orbit_updated",
            "orbit": self.to_orbit_dict(),
        }

    def get_current_position_sec(self, at_server_ms: Optional[float] = None) -> float:
        now = at_server_ms if at_server_ms is not None else server_now_ms()
        if not self.is_playing:
            return self.anchor_position_sec
        elapsed_sec = max(0.0, (now - self.anchor_server_ms) / 1000.0)
        return self.anchor_position_sec + elapsed_sec

    def readiness_counts(self) -> tuple[int, int]:
        total = len(self.clients)
        if not self.track_url:
            return 0, total
        ready = sum(1 for c in self.clients.values() if c.get("ready_for") == self.track_url)
        return ready, total

    def reset_client_readiness(self) -> None:
        for client in self.clients.values():
            client["ready_for"] = None

    def add_to_queue(self, url: str, name: Optional[str] = None) -> dict:
        item = {
            "id": self._next_queue_id,
            "url": url,
            "name": name or os.path.basename(url),
        }
        self._next_queue_id += 1
        self.queue.append(item)
        return item

    def remove_from_queue(self, item_id: int) -> Optional[dict]:
        for idx, item in enumerate(self.queue):
            if item["id"] == item_id:
                return self.queue.pop(idx)
        return None

    def pop_next_queue_item(self) -> Optional[dict]:
        if not self.queue:
            return None
        return self.queue.pop(0)

    def clear_queue(self) -> None:
        self.queue.clear()

    def reorder_queue(self, order: list) -> None:
        by_id = {item["id"]: item for item in self.queue}
        new_queue: List[dict] = []
        seen = set()
        for entry in order:
            raw_id = entry.get("id") if isinstance(entry, dict) else entry
            try:
                item_id = int(raw_id)
            except (TypeError, ValueError):
                continue
            if item_id in by_id and item_id not in seen:
                new_queue.append(by_id[item_id])
                seen.add(item_id)
        for item in self.queue:
            if item["id"] not in seen:
                new_queue.append(item)
        self.queue = new_queue

    def to_queue_payload(self) -> dict:
        return {
            "type": "queue_updated",
            "queue": self.queue,
        }

    def to_clients_payload(self) -> dict:
        ready_count, total_count = self.readiness_counts()
        return {
            "type": "clients",
            "client_count": total_count,
            "ready_count": ready_count,
            "total_count": total_count,
        }

    def to_sync_summary_payload(self) -> dict:
        devices = []
        for c in self.clients.values():
            devices.append(
                {
                    "id": c["id"],
                    "label": c["label"],
                    "best_rtt_ms": c.get("best_rtt_ms"),
                    "clock_offset_ms": c.get("clock_offset_ms"),
                    "latency_offset_ms": c.get("latency_offset_ms", 0),
                    "volume": c.get("volume", 100),
                    "muted": bool(c.get("muted", False)),
                    "stems": normalize_stems(c.get("stems")),
                    "ready": bool(self.track_url and c.get("ready_for") == self.track_url),
                }
            )
        return {
            "type": "sync_summary",
            "devices": devices,
        }

    def to_payload(self, force_sync: bool = False) -> dict:
        ready_count, total_count = self.readiness_counts()
        stems_map = get_track_stems_map(self.track_name) if self.track_name else {}
        return {
            "type": "state",
            "track_url": self.track_url,
            "track_name": self.track_name,
            "has_stems": bool(stems_map),
            "stems": stems_map,
            "is_playing": self.is_playing,
            "anchor_server_ms": self.anchor_server_ms,
            "anchor_position_sec": self.anchor_position_sec,
            "server_now_ms": server_now_ms(),
            "client_count": total_count,
            "ready_count": ready_count,
            "total_count": total_count,
            "force_sync": force_sync,
            "auto_play_pending": self.auto_play_pending,
            "queue": self.queue,
            "orbit": self.to_orbit_dict(),
        }


state = RoomState()
active_stem_jobs: set[str] = set()


def get_track_stems_map(filename: Optional[str]) -> Dict[str, str]:
    if not filename:
        return {}
    safe_name = os.path.basename(filename)
    stem_folder_name = Path(safe_name).stem
    if not stem_folder_name:
        return {}
    track_dir = STEMS_DIR / stem_folder_name
    if not track_dir.is_dir():
        return {}
    found: Dict[str, str] = {}
    for stem in STEM_NAMES:
        for ext in (".m4a", ".wav", ".mp3"):
            candidate = track_dir / f"{stem}{ext}"
            if candidate.is_file():
                found[stem] = f"/music/stems/{stem_folder_name}/{candidate.name}"
                break
    return found if len(found) == len(STEM_NAMES) else {}


def _split_stems_sync(input_path: Path, output_dir: Path, model: str = "htdemucs") -> Dict[str, str]:
    if not HAS_STEM_SPLITTER:
        raise RuntimeError("demucs-onnx is not installed. Run setup_stems.bat on your laptop host.")

    import gc
    import numpy as np
    import onnxruntime as ort
    from demucs_onnx._audio import load_audio, resample_to_native, write_wav
    from demucs_onnx._hub import MODEL_REGISTRY, download_single_model
    from demucs_onnx.inference import N_CHANNELS, N_SAMPLES, SAMPLE_RATE, _make_transition_window

    output_dir.mkdir(parents=True, exist_ok=True)
    stem_folder_name = input_path.stem
    tmp_dir = output_dir / "_tmp"
    if tmp_dir.exists():
        shutil.rmtree(tmp_dir, ignore_errors=True)
    tmp_dir.mkdir(parents=True, exist_ok=True)

    has_ffmpeg = shutil.which("ffmpeg") is not None

    # Always use the lighter single-file htdemucs model (never the 4-model htdemucs_ft bag)
    # to keep memory usage strictly under 2-3 GB on 8 GB laptops.
    target_model = "htdemucs"
    model_sources = MODEL_REGISTRY[target_model].sources

    session = None
    mix = None
    out = None
    weight = None
    window = None
    chunk = None
    x = None
    raw_stems = None
    audio_out = None
    tmp_wav_input: Optional[Path] = None

    try:
        print(f"[stems] Loading {target_model} for {input_path.name}...", flush=True)
        try:
            model_path = download_single_model(target_model, precision="fp16weights")
        except Exception:
            model_path = download_single_model(target_model, precision="fp32")

        sess_options = ort.SessionOptions()
        sess_options.enable_cpu_mem_arena = False
        sess_options.enable_mem_pattern = False
        sess_options.intra_op_num_threads = max(1, min(2, (os.cpu_count() or 2) // 2))
        sess_options.inter_op_num_threads = 1
        sess_options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC

        session = ort.InferenceSession(
            str(model_path),
            sess_options=sess_options,
            providers=["CPUExecutionProvider"],
        )

        # Decode input strictly as float32 stereo at the model's 44.1 kHz sample rate.
        try:
            mix, native_sr = load_audio(input_path, target_sr=SAMPLE_RATE)
        except Exception:
            if not has_ffmpeg:
                raise
            tmp_wav_input = tmp_dir / "_input_44k.wav"
            dec = subprocess.run(
                [
                    "ffmpeg", "-y", "-i", str(input_path),
                    "-ac", "2", "-ar", str(SAMPLE_RATE),
                    "-c:a", "pcm_f32le", str(tmp_wav_input),
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            if dec.returncode != 0 or not tmp_wav_input.is_file():
                err = (dec.stderr or dec.stdout or "ffmpeg decode failed").strip()
                raise RuntimeError(f"Could not decode audio for stem splitting: {err[-240:]}")
            mix, native_sr = load_audio(tmp_wav_input, target_sr=SAMPLE_RATE)

        mix = np.ascontiguousarray(mix, dtype=np.float32)
        if mix.ndim != 2 or mix.shape[0] != N_CHANNELS:
            raise RuntimeError(f"Expected stereo audio (2, samples), got shape {mix.shape}")

        # Chunked overlap-add inference: one fixed 7.8s (343980-sample) float32 segment at a time.
        total_len = mix.shape[1]
        overlap = N_SAMPLES // 4  # ~1.95s overlap with triangular crossfade
        stride = N_SAMPLES - overlap
        n_chunks = max(1, (total_len + stride - 1) // stride)

        window = _make_transition_window(N_SAMPLES).astype(np.float32, copy=False)
        out = {
            stem: np.zeros((N_CHANNELS, total_len), dtype=np.float32)
            for stem in STEM_NAMES
        }
        weight = np.zeros(total_len, dtype=np.float32)

        t_start = time.perf_counter()
        print(
            f"[stems] Running {n_chunks} chunk(s) "
            f"({total_len / SAMPLE_RATE:.1f}s @ {SAMPLE_RATE} Hz, float32, "
            f"{sess_options.intra_op_num_threads} thread(s))...",
            flush=True,
        )

        for i in range(n_chunks):
            start = i * stride
            end = min(start + N_SAMPLES, total_len)
            chunk_len = end - start
            chunk = mix[:, start:end]
            if chunk_len < N_SAMPLES:
                chunk = np.pad(
                    chunk,
                    ((0, 0), (0, N_SAMPLES - chunk_len)),
                    mode="constant",
                )
            x = np.ascontiguousarray(chunk[np.newaxis, ...], dtype=np.float32)
            w = window[:chunk_len]

            print(f"[stems] Chunk {i + 1}/{n_chunks} running...", flush=True)
            raw_stems = session.run(["stems"], {"mix": x})[0][0]
            for stem in STEM_NAMES:
                row = model_sources.index(stem)
                out[stem][:, start:end] += np.asarray(raw_stems[row, :, :chunk_len], dtype=np.float32) * w

            weight[start:end] += w
            del chunk, x, raw_stems
            chunk = None
            x = None
            raw_stems = None
            print(f"[stems] Chunk {i + 1}/{n_chunks} done ({time.perf_counter() - t_start:.1f}s)", flush=True)

        # Release input audio and ONNX session before writing/encoding stems.
        del mix, window
        mix = None
        window = None
        del session
        session = None
        gc.collect()

        np.maximum(weight, np.float32(1e-8), out=weight)

        result_map: Dict[str, str] = {}
        for stem in STEM_NAMES:
            stem_arr = out.pop(stem)
            stem_arr /= weight
            audio_out = (
                resample_to_native(stem_arr, SAMPLE_RATE, native_sr)
                if native_sr != SAMPLE_RATE
                else stem_arr
            )
            audio_out = np.ascontiguousarray(audio_out, dtype=np.float32)
            if audio_out is not stem_arr:
                del stem_arr

            wav_path = tmp_dir / f"{stem}.wav"
            write_wav(wav_path, audio_out, native_sr)
            del audio_out
            audio_out = None

            if has_ffmpeg:
                dest = output_dir / f"{stem}.m4a"
                conv = subprocess.run(
                    ["ffmpeg", "-y", "-i", str(wav_path), "-c:a", "aac", "-b:a", "128k", str(dest)],
                    capture_output=True,
                    text=True,
                    check=False,
                )
                if conv.returncode == 0 and dest.is_file():
                    wav_path.unlink(missing_ok=True)
                    result_map[stem] = f"/music/stems/{stem_folder_name}/{dest.name}"
                    continue

            dest_fallback = output_dir / f"{stem}.wav"
            shutil.move(str(wav_path), str(dest_fallback))
            result_map[stem] = f"/music/stems/{stem_folder_name}/{dest_fallback.name}"

        print(f"[stems] Saved stems to {output_dir}", flush=True)
        return result_map
    finally:
        try:
            from demucs_onnx.inference import session_pool
            session_pool().clear()
        except Exception:
            pass
        shutil.rmtree(tmp_dir, ignore_errors=True)
        del session, mix, out, weight, window, chunk, x, raw_stems, audio_out, tmp_wav_input
        gc.collect()


def list_tracks() -> List[dict]:
    allowed = {".mp3", ".wav", ".ogg", ".m4a", ".flac", ".aac", ".webm"}
    tracks = []
    for f in sorted(MUSIC_DIR.iterdir()):
        if f.is_file() and f.suffix.lower() in allowed:
            st = f.stat()
            stems_map = get_track_stems_map(f.name)
            tracks.append(
                {
                    "name": f.name,
                    "url": f"/music/{f.name}",
                    "size_bytes": st.st_size,
                    "modified_ms": int(st.st_mtime * 1000),
                    "source": "host",
                    "has_stems": bool(stems_map),
                    "stems": stems_map,
                }
            )
    return tracks


class SplitStemsRequest(BaseModel):
    filename: str
    model: str = "htdemucs"


class ImportUrlRequest(BaseModel):
    url: str


def sanitize_filename(title: str, max_len: int = 80) -> str:
    cleaned = re.sub(r"[^A-Za-z0-9_-]+", "_", title or "").strip("_-")
    if not cleaned:
        cleaned = "imported_track"
    return cleaned[:max_len].rstrip("_-") or "imported_track"


def _download_audio_sync(url: str) -> Path:
    try:
        import yt_dlp
    except ImportError as exc:
        raise RuntimeError("yt-dlp is not installed. Run: python -m pip install -r requirements.txt") from exc

    has_ffmpeg = shutil.which("ffmpeg") is not None

    # Fetch metadata first so we can build a URL-safe filename stem.
    probe_opts = {
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "skip_download": True,
    }
    with yt_dlp.YoutubeDL(probe_opts) as ydl:
        info = ydl.extract_info(url, download=False)
        if not info:
            raise ValueError("Could not read media metadata from that URL.")
        if info.get("_type") == "playlist" and info.get("entries"):
            info = next((e for e in info["entries"] if e), info)
        raw_title = info.get("title") or info.get("id") or "imported_track"

    safe_stem = sanitize_filename(str(raw_title))
    outtmpl = str(MUSIC_DIR / f"{safe_stem}.%(ext)s")

    ydl_opts = {
        "format": "bestaudio/best" if has_ffmpeg else "bestaudio[ext=m4a]/bestaudio[ext=ogg]/bestaudio/best",
        "outtmpl": outtmpl,
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "overwrites": True,
    }
    if has_ffmpeg:
        ydl_opts["postprocessors"] = [
            {
                "key": "FFmpegExtractAudio",
                "preferredcodec": "mp3",
                "preferredquality": "192",
            }
        ]

    with yt_dlp.YoutubeDL(ydl_opts) as ydl:
        dl_info = ydl.extract_info(url, download=True)
        if not dl_info:
            raise RuntimeError("Download completed without media info.")
        if has_ffmpeg:
            mp3_path = MUSIC_DIR / f"{safe_stem}.mp3"
            if mp3_path.is_file():
                return mp3_path
        requested = dl_info.get("requested_downloads") or []
        if requested and requested[0].get("filepath"):
            fp = Path(requested[0]["filepath"])
            if fp.is_file():
                return fp
        prepared = Path(ydl.prepare_filename(dl_info))
        if prepared.is_file():
            return prepared

    # Fallback: find the downloaded file matching the sanitized stem.
    matches = sorted(MUSIC_DIR.glob(f"{safe_stem}.*"), key=lambda p: p.stat().st_mtime, reverse=True)
    if matches:
        return matches[0]
    raise RuntimeError("Downloaded audio file could not be located in music/.")


def _search_tracks_sync(query: str) -> List[dict]:
    try:
        import yt_dlp
    except ImportError as exc:
        raise RuntimeError("yt-dlp is not installed. Run: python -m pip install -r requirements.txt") from exc

    search_opts = {
        "extract_flat": True,
        "quiet": True,
        "no_warnings": True,
        "skip_download": True,
    }
    with yt_dlp.YoutubeDL(search_opts) as ydl:
        info = ydl.extract_info(f"ytsearch5:{query}", download=False)
        entries = (info or {}).get("entries") or []

    results: List[dict] = []
    for entry in entries[:5]:
        if not entry:
            continue
        title = entry.get("title") or "Untitled"
        entry_url = entry.get("url") or entry.get("webpage_url") or ""
        if entry_url and not entry_url.startswith(("http://", "https://")):
            video_id = entry.get("id") or entry_url
            entry_url = f"https://www.youtube.com/watch?v={video_id}"
        if not entry_url:
            continue
        results.append(
            {
                "title": title,
                "url": entry_url,
                "duration": entry.get("duration"),
            }
        )
    return results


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


async def maybe_trigger_all_ready_autoplay():
    if not state.auto_play_pending or not state.track_url:
        return
    ready_count, total_count = state.readiness_counts()
    if total_count > 0 and ready_count == total_count:
        state.auto_play_pending = False
        state.is_playing = True
        state.anchor_position_sec = 0.0
        state.anchor_server_ms = server_now_ms() + FUTURE_START_DELAY_MS
        await broadcast(state.to_payload())


async def advance_queue(auto_play: bool = True) -> bool:
    item = state.pop_next_queue_item()
    if not item:
        return False
    state.track_url = item["url"]
    state.track_name = item["name"]
    state.is_playing = False
    state.auto_play_pending = auto_play
    state.anchor_position_sec = 0.0
    state.anchor_server_ms = server_now_ms()
    state.reset_client_readiness()
    await broadcast(state.to_queue_payload())
    await broadcast(
        {
            "type": "load_track",
            "track_url": item["url"],
            "track_name": item["name"],
            "auto_play": auto_play,
        }
    )
    await broadcast(state.to_payload())
    return True


@app.get("/", response_class=HTMLResponse)
async def index():
    return FileResponse(str(STATIC_DIR / "index.html"))


_DURATION_CACHE: Dict[tuple, Optional[float]] = {}


def _probe_duration_sec(path: Path, size_bytes: int, mtime_ns: int) -> Optional[float]:
    cache_key = (path.name, size_bytes, mtime_ns)
    if cache_key in _DURATION_CACHE:
        return _DURATION_CACHE[cache_key]

    ffprobe = shutil.which("ffprobe")
    if not ffprobe:
        _DURATION_CACHE[cache_key] = None
        return None

    try:
        proc = subprocess.run(
            [
                ffprobe,
                "-v",
                "error",
                "-show_entries",
                "format=duration",
                "-of",
                "default=noprint_wrappers=1:nokey=1",
                str(path),
            ],
            capture_output=True,
            text=True,
            timeout=5,
        )
        raw = (proc.stdout or "").strip()
        dur = round(float(raw), 2) if proc.returncode == 0 and raw else None
        if dur is not None and dur < 0:
            dur = None
    except Exception:
        dur = None

    _DURATION_CACHE[cache_key] = dur
    return dur


def _build_storage_payload_sync() -> dict:
    allowed = {".mp3", ".wav", ".ogg", ".m4a", ".flac", ".aac", ".webm"}
    tracks = []
    total_bytes = 0
    for f in sorted(MUSIC_DIR.iterdir()):
        if f.is_file() and f.suffix.lower() in allowed:
            st = f.stat()
            size_bytes = st.st_size
            total_bytes += size_bytes
            duration_sec = _probe_duration_sec(f, size_bytes, st.st_mtime_ns)
            tracks.append(
                {
                    "name": f.name,
                    "url": f"/music/{f.name}",
                    "size_bytes": size_bytes,
                    "duration_sec": duration_sec,
                    "modified_ms": int(st.st_mtime * 1000),
                    "source": "host",
                }
            )
    return {
        "tracks": tracks,
        "total_bytes": total_bytes,
        "count": len(tracks),
    }


@app.get("/api/tracks")
async def get_tracks():
    return {"tracks": list_tracks()}


@app.get("/api/storage")
async def get_storage():
    return await asyncio.to_thread(_build_storage_payload_sync)


@app.delete("/api/tracks/{filename}")
async def delete_track(filename: str):
    safe_name = os.path.basename(filename)
    if not safe_name or safe_name in (".", ".."):
        raise HTTPException(status_code=400, detail="Invalid filename.")

    target = (MUSIC_DIR / safe_name).resolve()
    if target.parent != MUSIC_DIR.resolve():
        raise HTTPException(status_code=400, detail="Invalid file path.")
    if not target.is_file():
        raise HTTPException(status_code=404, detail="Track not found.")

    try:
        target.unlink()
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Failed to delete track: {exc}") from exc

    target_url = f"/music/{safe_name}"
    prev_len = len(state.queue)
    state.queue = [item for item in state.queue if item.get("url") != target_url]
    queue_changed = len(state.queue) != prev_len

    state_changed = False
    if state.track_url == target_url:
        state.track_url = None
        state.track_name = None
        state.is_playing = False
        state.auto_play_pending = False
        state.anchor_position_sec = 0.0
        state.anchor_server_ms = server_now_ms()
        state.reset_client_readiness()
        state_changed = True

    await broadcast({"type": "tracks_updated", "tracks": list_tracks()})
    if queue_changed:
        await broadcast(state.to_queue_payload())
    if state_changed:
        await broadcast(state.to_payload())

    return {
        "status": "ok",
        "deleted": safe_name,
        "queue_removed": prev_len - len(state.queue),
        "state_reset": state_changed,
    }


@app.get("/api/info")
async def get_server_info():
    local_ip = get_local_ip()
    return {
        "name": socket.gethostname(),
        "url": f"http://{local_ip}:{SERVER_PORT}",
        "port": SERVER_PORT,
        "has_stem_splitter": HAS_STEM_SPLITTER,
    }


@app.post("/api/split-stems")
async def split_stems(payload: SplitStemsRequest):
    if not HAS_STEM_SPLITTER:
        raise HTTPException(
            status_code=400,
            detail="Stem splitting requires demucs-onnx. Run setup_stems.bat on your laptop host.",
        )

    safe_name = os.path.basename(payload.filename or "")
    if not safe_name or safe_name in {".", ".."}:
        raise HTTPException(status_code=400, detail="Invalid filename.")

    target = (MUSIC_DIR / safe_name).resolve()
    if target.parent != MUSIC_DIR.resolve() or not target.is_file():
        raise HTTPException(status_code=404, detail="Track not found on host.")

    track_url = f"/music/{safe_name}"
    existing = get_track_stems_map(safe_name)
    if existing:
        return {"status": "ok", "filename": safe_name, "has_stems": True, "stems": existing}

    if safe_name in active_stem_jobs:
        return {"status": "splitting", "filename": safe_name, "has_stems": False, "stems": {}}

    active_stem_jobs.add(safe_name)
    await broadcast(
        {
            "type": "stem_status",
            "filename": safe_name,
            "track_url": track_url,
            "status": "splitting",
            "message": "Splitting stems (Vocals, Drums, Bass, Other)...",
            "stems": {},
        }
    )

    try:
        output_dir = STEMS_DIR / target.stem
        stems_map = await asyncio.to_thread(_split_stems_sync, target, output_dir, payload.model or "htdemucs")
    except Exception as exc:
        active_stem_jobs.discard(safe_name)
        await broadcast(
            {
                "type": "stem_status",
                "filename": safe_name,
                "track_url": track_url,
                "status": "error",
                "message": str(exc),
                "stems": {},
            }
        )
        raise HTTPException(status_code=500, detail=str(exc)) from exc

    active_stem_jobs.discard(safe_name)
    await broadcast({"type": "tracks_updated", "tracks": list_tracks()})
    await broadcast(
        {
            "type": "stem_status",
            "filename": safe_name,
            "track_url": track_url,
            "status": "ready",
            "message": "Stems ready!",
            "stems": stems_map,
        }
    )
    if state.track_url == track_url:
        await broadcast(state.to_payload())

    return {"status": "ok", "filename": safe_name, "has_stems": True, "stems": stems_map}


@app.get("/api/qr")
async def get_qr_code():
    try:
        import qrcode
    except ImportError as exc:
        raise HTTPException(
            status_code=500,
            detail="qrcode[pil] is not installed. Run: python -m pip install -r requirements.txt",
        ) from exc

    local_ip = get_local_ip()
    url = f"http://{local_ip}:{SERVER_PORT}"
    qr = qrcode.QRCode(border=2, box_size=8)
    qr.add_data(url)
    qr.make(fit=True)
    img = qr.make_image(fill_color="black", back_color="white")
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return Response(content=buf.getvalue(), media_type="image/png")


@app.post("/api/upload")
async def upload_track(file: UploadFile = File(...)):
    safe_name = os.path.basename(file.filename or "track.mp3")
    dest = MUSIC_DIR / safe_name
    content = await file.read()
    with open(dest, "wb") as f:
        f.write(content)

    uploaded_url = f"/music/{safe_name}"
    selected_immediately = False
    queued = False

    # Only select the uploaded track when nothing is currently loaded; never interrupt active playback.
    if not state.track_url:
        state.track_url = uploaded_url
        state.track_name = safe_name
        state.is_playing = False
        state.auto_play_pending = False
        state.anchor_position_sec = 0.0
        state.anchor_server_ms = server_now_ms()
        state.reset_client_readiness()
        selected_immediately = True
    else:
        state.add_to_queue(uploaded_url, safe_name)
        queued = True

    await broadcast({"type": "tracks_updated", "tracks": list_tracks()})
    if queued:
        await broadcast(state.to_queue_payload())
    if selected_immediately:
        await broadcast(state.to_payload())

    return {
        "status": "ok",
        "name": safe_name,
        "url": uploaded_url,
        "selected": selected_immediately,
        "queued": queued,
    }


@app.post("/api/import-url")
async def import_url(payload: ImportUrlRequest):
    url = (payload.url or "").strip()
    if not url or not url.startswith(("http://", "https://")):
        raise HTTPException(status_code=400, detail="Please provide a valid http:// or https:// URL.")

    try:
        saved_path = await asyncio.to_thread(_download_audio_sync, url)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Import failed: {exc}") from exc

    filename = saved_path.name
    imported_url = f"/music/{filename}"
    selected_immediately = False

    # Auto-select only if nothing is currently loaded/playing so we never interrupt a live song.
    if not state.is_playing and not state.track_url:
        state.track_url = imported_url
        state.track_name = filename
        state.is_playing = False
        state.auto_play_pending = False
        state.anchor_position_sec = 0.0
        state.anchor_server_ms = server_now_ms()
        state.reset_client_readiness()
        selected_immediately = True

    await broadcast({"type": "tracks_updated", "tracks": list_tracks()})
    if selected_immediately:
        await broadcast(state.to_payload())

    return {"status": "ok", "name": filename, "url": imported_url}


@app.get("/api/search")
async def search_tracks(q: str = Query(..., min_length=1)):
    query = q.strip()
    if not query:
        raise HTTPException(status_code=400, detail="Search query cannot be empty.")

    try:
        results = await asyncio.to_thread(_search_tracks_sync, query)
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Search failed: {exc}") from exc

    return {"results": results}


@app.websocket("/ws")
async def websocket_endpoint(ws: WebSocket):
    await ws.accept()
    client_id = state._next_client_id
    state._next_client_id += 1
    client_label = f"Device #{client_id}"
    state.clients[ws] = {
        "id": client_id,
        "label": client_label,
        "name": client_label,
        "joined_at": server_now_ms(),
        "last_seen_ms": server_now_ms(),
        "ready_for": None,
        "best_rtt_ms": None,
        "clock_offset_ms": None,
        "latency_offset_ms": 0,
        "volume": 100,
        "muted": False,
        "stems": ["full"],
    }
    await ws.send_text(
        json.dumps(
            {
                "type": "welcome",
                "client_id": client_id,
                "client_label": client_label,
            }
        )
    )
    await ws.send_text(json.dumps(state.to_payload()))
    await broadcast(state.to_clients_payload())
    await broadcast(state.to_sync_summary_payload())
    await broadcast(state.to_orbit_payload())

    try:
        while True:
            raw = await ws.receive_text()
            msg = json.loads(raw)
            msg_type = msg.get("type")
            active_client = state.clients.get(ws)
            if active_client is not None:
                active_client["last_seen_ms"] = server_now_ms()

            if msg_type == "heartbeat":
                await ws.send_text(
                    json.dumps(
                        {
                            "type": "heartbeat_ack",
                            "server_now_ms": server_now_ms(),
                        }
                    )
                )

            elif msg_type == "ping":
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

            elif msg_type == "client_ready":
                track_url = msg.get("track_url")
                is_ready = bool(msg.get("ready", False))
                client = state.clients.get(ws)
                if client is not None:
                    if is_ready and track_url and track_url == state.track_url:
                        client["ready_for"] = track_url
                    elif not is_ready and (not track_url or client.get("ready_for") == track_url):
                        client["ready_for"] = None
                    await broadcast(state.to_clients_payload())
                    await broadcast(state.to_sync_summary_payload())
                    await maybe_trigger_all_ready_autoplay()

            elif msg_type == "sync_report":
                client = state.clients.get(ws)
                if client is not None:
                    rtt = msg.get("best_rtt_ms")
                    offset = msg.get("clock_offset_ms")
                    latency = msg.get("latency_offset_ms")
                    if isinstance(rtt, (int, float)) and rtt >= 0 and rtt < 60000:
                        client["best_rtt_ms"] = round(float(rtt), 2)
                    if isinstance(offset, (int, float)) and abs(offset) < 86400000:
                        client["clock_offset_ms"] = round(float(offset), 2)
                    if isinstance(latency, (int, float)):
                        client["latency_offset_ms"] = max(-500, min(500, int(round(latency))))
                    await broadcast(state.to_sync_summary_payload())

            elif msg_type == "nudge_device":
                target_id = msg.get("target_device_id")
                reset_nudge = bool(msg.get("reset_nudge", False))
                raw_delta = msg.get("delta_ms", 0)
                if target_id is None:
                    target_client = state.clients.get(ws)
                else:
                    try:
                        tid = int(target_id)
                    except (TypeError, ValueError):
                        tid = None
                    target_client = next((c for c in state.clients.values() if c["id"] == tid), None) if tid is not None else None
                if target_client is not None:
                    current_lat = int(target_client.get("latency_offset_ms", 0))
                    if reset_nudge:
                        next_lat = 0
                        delta_ms = -current_lat
                    else:
                        try:
                            delta_ms = int(round(float(raw_delta)))
                        except (TypeError, ValueError):
                            delta_ms = 0
                        next_lat = max(-500, min(500, current_lat + delta_ms))
                    target_client["latency_offset_ms"] = next_lat
                    await broadcast(
                        {
                            "type": "device_nudge",
                            "target_device_id": target_client["id"],
                            "delta_ms": delta_ms,
                            "latency_offset_ms": next_lat,
                            "reset_nudge": reset_nudge,
                        }
                    )
                    await broadcast(state.to_sync_summary_payload())

            elif msg_type == "set_device_volume":
                target_id = msg.get("target_device_id")
                volume = msg.get("volume")
                muted = msg.get("muted")
                if target_id is not None:
                    try:
                        tid = int(target_id)
                    except (TypeError, ValueError):
                        tid = None
                    if tid is not None:
                        updated = False
                        for c in state.clients.values():
                            if c["id"] == tid:
                                if isinstance(volume, (int, float)):
                                    c["volume"] = max(0, min(100, int(round(volume))))
                                if isinstance(muted, bool):
                                    c["muted"] = muted
                                updated = True
                                break
                        if updated:
                            await broadcast(state.to_sync_summary_payload())

            elif msg_type == "set_device_stem":
                raw_stems = msg.get("stems")
                raw_single = msg.get("stem")
                if raw_stems is None and raw_single is None:
                    continue
                normalized_stems = normalize_stems(raw_stems, raw_single)
                target_id = msg.get("target_device_id")
                target_client = None
                if target_id is None:
                    target_client = state.clients.get(ws)
                else:
                    try:
                        tid = int(target_id)
                    except (TypeError, ValueError):
                        tid = None
                    if tid is not None:
                        target_client = next((c for c in state.clients.values() if c["id"] == tid), None)
                if target_client is not None:
                    target_client["stems"] = normalized_stems
                    await broadcast(
                        {
                            "type": "device_stems_updated",
                            "device_id": target_client["id"],
                            "stems": normalized_stems,
                        }
                    )
                    await broadcast(state.to_sync_summary_payload())

            elif msg_type == "set_device_name":
                raw_name = msg.get("name", "")
                clean_name = re.sub(r"\s+", " ", str(raw_name)).strip()[:24]
                target_id = msg.get("target_device_id")
                target_client = None
                if target_id is None:
                    target_client = state.clients.get(ws)
                else:
                    try:
                        tid = int(target_id)
                    except (TypeError, ValueError):
                        tid = None
                    if tid is not None:
                        target_client = next((c for c in state.clients.values() if c["id"] == tid), None)
                if target_client is not None:
                    final_label = clean_name if clean_name else f"Device #{target_client['id']}"
                    target_client["label"] = final_label
                    target_client["name"] = final_label
                    await broadcast(state.to_sync_summary_payload())

            elif msg_type == "set_orbit":
                if "enabled" in msg:
                    was_enabled = bool(state.orbit.get("enabled", False))
                    next_enabled = bool(msg.get("enabled"))
                    state.orbit["enabled"] = next_enabled
                    if next_enabled and not was_enabled:
                        state.orbit["start_server_ms"] = server_now_ms()
                    elif not next_enabled:
                        state.orbit["start_server_ms"] = 0.0
                if "period_sec" in msg:
                    try:
                        p = float(msg.get("period_sec", 8))
                        state.orbit["period_sec"] = max(2.0, min(30.0, p))
                    except (TypeError, ValueError):
                        pass
                if "direction" in msg:
                    d = str(msg.get("direction", "cw")).lower()
                    state.orbit["direction"] = "ccw" if d == "ccw" else "cw"
                if "order" in msg and isinstance(msg.get("order"), list):
                    connected_set = {str(c["id"]) for c in state.clients.values()}
                    requested = []
                    for entry in msg["order"]:
                        sid = str(entry)
                        if sid in connected_set and sid not in requested:
                            requested.append(sid)
                    state.orbit["order"] = requested
                state.sync_orbit_order()
                if state.orbit.get("enabled") and not state.orbit.get("start_server_ms"):
                    state.orbit["start_server_ms"] = server_now_ms()
                await broadcast(state.to_orbit_payload())

            elif msg_type == "select_track":
                url = msg.get("url")
                name = msg.get("name")
                if url:
                    state.track_url = url
                    state.track_name = name or os.path.basename(url)
                    state.is_playing = False
                    state.auto_play_pending = True
                    state.anchor_position_sec = 0.0
                    state.anchor_server_ms = server_now_ms()
                    state.reset_client_readiness()
                    await broadcast(
                        {
                            "type": "load_track",
                            "track_url": state.track_url,
                            "track_name": state.track_name,
                            "auto_play": False,
                            "auto_ready_after_sec": 5,
                        }
                    )
                    await broadcast(state.to_payload())

            elif msg_type == "queue_add":
                url = msg.get("url")
                name = msg.get("name")
                if url:
                    state.add_to_queue(url, name)
                    await broadcast(state.to_queue_payload())

            elif msg_type == "queue_remove":
                item_id = msg.get("id")
                if item_id is not None:
                    state.remove_from_queue(int(item_id))
                    await broadcast(state.to_queue_payload())

            elif msg_type == "queue_clear":
                state.clear_queue()
                await broadcast(state.to_queue_payload())

            elif msg_type == "reorder_queue":
                order = msg.get("queue")
                if not isinstance(order, list):
                    order = msg.get("order")
                if isinstance(order, list):
                    state.reorder_queue(order)
                    await broadcast(state.to_queue_payload())

            elif msg_type == "queue_play_item":
                item_id = msg.get("id")
                item = state.remove_from_queue(int(item_id)) if item_id is not None else None
                if item:
                    state.track_url = item["url"]
                    state.track_name = item["name"]
                    state.is_playing = False
                    state.auto_play_pending = True
                    state.anchor_position_sec = 0.0
                    state.anchor_server_ms = server_now_ms()
                    state.reset_client_readiness()
                    await broadcast(state.to_queue_payload())
                    await broadcast(
                        {
                            "type": "load_track",
                            "track_url": state.track_url,
                            "track_name": state.track_name,
                            "auto_play": False,
                            "auto_ready_after_sec": 5,
                        }
                    )
                    await broadcast(state.to_payload())

            elif msg_type == "play_next":
                await advance_queue(auto_play=True)

            elif msg_type == "track_ended":
                ended_url = msg.get("track_url")
                if ended_url and ended_url == state.track_url and state.is_playing:
                    if not await advance_queue(auto_play=True):
                        state.is_playing = False
                        state.auto_play_pending = False
                        state.anchor_server_ms = server_now_ms()
                        await broadcast(state.to_payload())

            elif msg_type == "play":
                if not state.track_url:
                    continue
                ready_count, total_count = state.readiness_counts()
                if total_count > 0 and ready_count < total_count:
                    await ws.send_text(
                        json.dumps(
                            {
                                "type": "waiting_ready",
                                "ready_count": ready_count,
                                "total_count": total_count,
                            }
                        )
                    )
                    continue
                state.auto_play_pending = False
                target_start_ms = server_now_ms() + FUTURE_START_DELAY_MS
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
                    target_ms = server_now_ms() + FUTURE_START_DELAY_MS
                    state.anchor_position_sec = pos
                    state.anchor_server_ms = target_ms
                else:
                    state.anchor_position_sec = pos
                    state.anchor_server_ms = server_now_ms()
                await broadcast(state.to_payload())

            elif msg_type == "sync_now":
                # Manual global re-sync requested by a client:
                # 1. Tell all clients to immediately run a fresh 10-ping NTP burst
                await broadcast({"type": "recalibrate"})
                # 2. Re-anchor current timeline +2500ms ahead so all devices snap back together
                if not state.track_url:
                    await broadcast(state.to_payload(force_sync=True))
                    continue

                if state.is_playing:
                    target_server_ms = server_now_ms() + FUTURE_START_DELAY_MS
                    target_pos = state.get_current_position_sec(at_server_ms=target_server_ms)
                    state.anchor_position_sec = max(0.0, target_pos)
                    state.anchor_server_ms = target_server_ms
                else:
                    state.anchor_server_ms = server_now_ms()

                await broadcast(state.to_payload(force_sync=True))

    except WebSocketDisconnect:
        state.clients.pop(ws, None)
        await broadcast(state.to_clients_payload())
        await broadcast(state.to_sync_summary_payload())
        await broadcast(state.to_orbit_payload())
        await maybe_trigger_all_ready_autoplay()
    except Exception:
        state.clients.pop(ws, None)
        await broadcast(state.to_clients_payload())
        await broadcast(state.to_sync_summary_payload())
        await broadcast(state.to_orbit_payload())
        await maybe_trigger_all_ready_autoplay()


if __name__ == "__main__":
    local_ip = get_local_ip()
    port = SERVER_PORT
    lan_url = f"http://{local_ip}:{port}"
    print("=" * 60)
    print("  SyncWave Local Server is Running!")
    print(f"  Local Access:       http://127.0.0.1:{port}")
    print(f"  Network Access:     {lan_url}")
    print(f"  Downloads saved to: {MUSIC_DIR}")
    print("  Open the Network Access URL on all devices on your Wi-Fi.")
    print("=" * 60)
    print_qr_in_terminal(lan_url)
    uvicorn.run(app, host="0.0.0.0", port=port, log_level="warning")
