import gc
import os
import re
import shutil
import subprocess
import tempfile
import threading
import time
import urllib.parse
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor
from typing import Any, Dict, List, Optional

import imageio_ffmpeg
import yt_dlp

FFMPEG_EXE = shutil.which("ffmpeg") or imageio_ffmpeg.get_ffmpeg_exe()
BROWSER_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)

EPHEMERAL_DIR = os.path.join(tempfile.gettempdir(), "vibesave_ephemeral")
os.makedirs(EPHEMERAL_DIR, exist_ok=True)

EXECUTOR = ThreadPoolExecutor(max_workers=2)
JOBS_LOCK = threading.Lock()
JOBS: Dict[str, Dict[str, Any]] = {}
CANCELLED_JOBS = set()

# Ephemeral TTL: auto-delete temporary prepared files after 3 minutes (low-RAM & zero cloud storage)
EPHEMERAL_TTL_SECONDS = 180


class DownloadCancelledError(Exception):
    pass


def human_size(size_bytes: int) -> str:
    if not size_bytes or size_bytes <= 0:
        return ""
    units = ["B", "KB", "MB", "GB"]
    val = float(size_bytes)
    idx = 0
    while val >= 1024.0 and idx < len(units) - 1:
        val /= 1024.0
        idx += 1
    if idx == 0:
        return f"{int(val)} B"
    return f"{val:.1f} {units[idx]}"


def format_duration(seconds: Optional[float]) -> str:
    if not seconds or seconds <= 0:
        return "00:00"
    total = int(round(seconds))
    hrs = total // 3600
    mins = (total % 3600) // 60
    secs = total % 60
    if hrs > 0:
        return f"{hrs:02d}:{mins:02d}:{secs:02d}"
    return f"{mins:02d}:{secs:02d}"


def sanitize_filename(name: str, ext: str = "mp4") -> str:
    cleaned = re.sub(r'[\\/*?:"<>|#%&\r\n]+', " ", (name or "Video").strip())
    cleaned = re.sub(r"\s+", " ", cleaned).strip(". ")
    if not cleaned:
        cleaned = "Video"
    if len(cleaned) > 72:
        cleaned = cleaned[:72].rstrip()
    if not cleaned.lower().endswith(f".{ext.lower()}"):
        cleaned = f"{cleaned}.{ext}"
    return cleaned


def detect_platform(url: str, extractor: str = "") -> str:
    u = (url or "").lower()
    ex = (extractor or "").lower()
    if "youtube.com/shorts" in u:
        return "YouTube Shorts"
    if "youtube.com" in u or "youtu.be" in u or "youtube" in ex:
        return "YouTube"
    if "instagram.com/reel" in u:
        return "Instagram Reels"
    if "instagram.com" in u or "instagram" in ex:
        return "Instagram"
    if "tiktok.com" in u or "tiktok" in ex:
        return "TikTok"
    if "facebook.com" in u or "fb.watch" in u or "facebook" in ex:
        return "Facebook"
    if "twitter.com" in u or "x.com" in u or "twitter" in ex:
        return "X (Twitter)"
    if "reddit.com" in u or "redd.it" in u or "reddit" in ex:
        return "Reddit"
    if "dailymotion.com" in u or "dai.ly" in u:
        return "Dailymotion"
    if "vimeo.com" in u:
        return "Vimeo"
    if "soundcloud.com" in u:
        return "SoundCloud"
    if "pinterest." in u or "pin.it" in u:
        return "Pinterest"
    return "Web Video"


def cleanup_expired_ephemeral():
    """Remove temporary prepared files older than EPHEMERAL_TTL_SECONDS so nothing stays in cloud."""
    now = time.time()
    expired_ids = []
    with JOBS_LOCK:
        for jid, job in list(JOBS.items()):
            if now - job.get("updated_at", now) > EPHEMERAL_TTL_SECONDS:
                fp = job.get("file_path")
                if fp and os.path.exists(fp):
                    try:
                        os.remove(fp)
                    except OSError:
                        pass
                expired_ids.append(jid)
        for jid in expired_ids:
            JOBS.pop(jid, None)
            CANCELLED_JOBS.discard(jid)

    # Also sweep any orphan files in EPHEMERAL_DIR
    try:
        for fn in os.listdir(EPHEMERAL_DIR):
            full = os.path.join(EPHEMERAL_DIR, fn)
            if os.path.isfile(full) and now - os.path.getmtime(full) > EPHEMERAL_TTL_SECONDS:
                os.remove(full)
    except OSError:
        pass


def probe_media_codecs(video_path: str) -> Dict[str, Any]:
    result = {
        "width": 1280,
        "height": 720,
        "duration": 0.0,
        "vcodec": "",
        "acodec": "",
        "audio_line": "",
        "pix_fmt": "",
    }
    try:
        proc = subprocess.run(
            [FFMPEG_EXE, "-i", video_path],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=12,
        )
        info = proc.stderr or ""
        m_dur = re.search(r"Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)", info)
        if m_dur:
            h, m, s = int(m_dur.group(1)), int(m_dur.group(2)), float(m_dur.group(3))
            result["duration"] = round(h * 3600 + m * 60 + s, 1)
        for line in info.splitlines():
            if "Stream #" in line and "Video:" in line and not result["vcodec"]:
                mv = re.search(r"Video:\s*([a-zA-Z0-9_]+)", line)
                if mv:
                    result["vcodec"] = mv.group(1).lower()
                mpix = re.search(r",\s*(yuv[a-z0-9]+)", line)
                if mpix:
                    result["pix_fmt"] = mpix.group(1).lower()
                mdim = re.search(r",\s*(\d{2,5})x(\d{2,5})", line)
                if mdim:
                    result["width"] = int(mdim.group(1))
                    result["height"] = int(mdim.group(2))
            elif "Stream #" in line and "Audio:" in line and not result["acodec"]:
                result["audio_line"] = line.lower()
                ma = re.search(r"Audio:\s*([a-zA-Z0-9_]+)", line)
                if ma:
                    result["acodec"] = ma.group(1).lower()
    except Exception:
        pass
    return result


def analyze_video_url(url: str) -> Dict[str, Any]:
    cleanup_expired_ephemeral()
    clean_url = (url or "").strip()
    if not clean_url or not re.match(r"^https?://", clean_url, re.IGNORECASE):
        raise ValueError("Please paste a valid http:// or https:// video link.")

    ydl_opts = {
        "quiet": True,
        "no_warnings": True,
        "skip_download": True,
        "noplaylist": True,
        "js_runtimes": {"node": {}},
        "http_headers": {"User-Agent": BROWSER_UA},
        "socket_timeout": 15,
    }

    try:
        with yt_dlp.YoutubeDL(ydl_opts) as ydl:
            info = ydl.extract_info(clean_url, download=False)
    except Exception as exc:
        parsed_path = urllib.parse.urlparse(clean_url).path.lower()
        if parsed_path.endswith((".mp4", ".webm", ".mov", ".m4v", ".mp3", ".m4a")):
            req = urllib.request.Request(clean_url, method="HEAD", headers={"User-Agent": BROWSER_UA})
            try:
                with urllib.request.urlopen(req, timeout=10) as resp:
                    clen = int(resp.headers.get("Content-Length") or 0)
            except Exception:
                clen = 0
            title = os.path.basename(parsed_path) or "Direct Video"
            return {
                "url": clean_url,
                "title": title,
                "uploader": "Direct Media",
                "platform": "Direct MP4",
                "duration": 0,
                "duration_human": "Direct File",
                "thumb_url": "",
                "qualities": [
                    {
                        "id": "1080p",
                        "label": "Original Quality",
                        "sub": "MP4 Video",
                        "badge": "HD",
                        "ext": "mp4",
                        "size_human": human_size(clen) or "MP4",
                    },
                    {
                        "id": "audio",
                        "label": "Audio Only",
                        "sub": "MP3 192kbps",
                        "badge": "MP3",
                        "ext": "mp3",
                        "size_human": "Audio",
                    },
                ],
            }
        msg = re.sub(r"\x1b\[[0-9;]*m", "", str(exc)).replace("ERROR:", "").strip()
        raise ValueError(msg[:240] or "Could not fetch video details from this link.")

    if "entries" in info and info["entries"]:
        info = next((e for e in info["entries"] if e), info)

    title = info.get("title") or "Untitled Video"
    duration = float(info.get("duration") or 0)
    uploader = info.get("uploader") or info.get("channel") or "Creator"
    platform = detect_platform(clean_url, info.get("extractor_key", ""))
    raw_thumb = info.get("thumbnail") or ""
    thumb_url = f"/api/thumb?url={urllib.parse.quote(raw_thumb, safe='')}" if raw_thumb else ""

    formats = info.get("formats") or []
    heights_sizes: Dict[int, int] = {}
    best_audio_size = 0
    for f in formats:
        acodec = f.get("acodec")
        vcodec = f.get("vcodec")
        fsize = int(f.get("filesize") or f.get("filesize_approx") or 0)
        if vcodec in (None, "none") and acodec not in (None, "none"):
            best_audio_size = max(best_audio_size, fsize)
        elif vcodec not in (None, "none"):
            # For vertical videos (e.g. 720x1280 TikTok/Shorts), short edge represents quality tier (720p, 1080p)
            fw = int(f.get("width") or 0)
            fh = int(f.get("height") or 0)
            tier_dim = min(fw, fh) if (fw > 0 and fh > 0 and fh > fw) else fh
            if tier_dim > 0:
                heights_sizes[tier_dim] = max(heights_sizes.get(tier_dim, 0), fsize)

    tiers = [
        ("1080p", 1080, "1080p Full HD", "MP4 • Crystal Clear", "FHD"),
        ("720p", 720, "720p HD", "MP4 • Recommended", "HD"),
        ("480p", 480, "480p Standard", "MP4 • Balanced", "SD"),
        ("360p", 360, "360p Fast", "MP4 • Data Saver", "FAST"),
    ]
    qualities: List[Dict[str, Any]] = []
    avail_dims = sorted(heights_sizes.keys(), reverse=True)

    for q_id, target_d, label, sub, badge in tiers:
        est = 0
        if avail_dims:
            le_dims = [d for d in avail_dims if d <= target_d + 60]
            pick_d = max(le_dims) if le_dims else min(avail_dims, key=lambda d: abs(d - target_d))
            if heights_sizes.get(pick_d, 0) > 0:
                est = heights_sizes[pick_d] + best_audio_size
        qualities.append(
            {
                "id": q_id,
                "label": label,
                "sub": sub,
                "badge": badge,
                "ext": "mp4",
                "size_human": human_size(est) or "MP4",
            }
        )

    qualities.append(
        {
            "id": "audio",
            "label": "MP3 Audio",
            "sub": "Audio Only • 192kbps",
            "badge": "MP3",
            "ext": "mp3",
            "size_human": human_size(best_audio_size) or "MP3",
        }
    )

    return {
        "url": clean_url,
        "title": title,
        "uploader": uploader,
        "platform": platform,
        "duration": duration,
        "duration_human": format_duration(duration) if duration else "Video",
        "thumb_url": thumb_url,
        "qualities": qualities,
    }


def _update_job(job_id: str, **kwargs):
    with JOBS_LOCK:
        if job_id in JOBS:
            JOBS[job_id].update(kwargs)
            JOBS[job_id]["updated_at"] = time.time()


def _run_prepare_worker(job_id: str, url: str, quality: str, custom_title: Optional[str] = None):
    cleanup_expired_ephemeral()
    is_audio = quality.lower() in ("audio", "mp3")
    target_ext = "mp3" if is_audio else "mp4"
    out_base = os.path.join(EPHEMERAL_DIR, job_id)

    def progress_hook(d: Dict[str, Any]):
        if job_id in CANCELLED_JOBS:
            raise DownloadCancelledError("Download cancelled.")
        st = d.get("status")
        if st == "downloading":
            downloaded = int(d.get("downloaded_bytes") or 0)
            total = int(d.get("total_bytes") or d.get("total_bytes_estimate") or 0)
            speed = float(d.get("speed") or 0)
            eta = d.get("eta")
            pct = round((downloaded / total) * 88.0, 1) if total > 0 else 45.0
            _update_job(
                job_id,
                status="downloading",
                stage="Fetching video stream...",
                progress=min(88.0, max(5.0, pct)),
                speed_human=f"{human_size(int(speed))}/s" if speed > 0 else "",
                eta_human=format_duration(eta) if eta else "",
            )
        elif st == "finished":
            _update_job(
                job_id,
                status="merging",
                stage="Merging streams with FFmpeg...",
                progress=91.0,
            )

    if is_audio:
        fmt = "bestaudio/best"
        postprocessors = [
            {
                "key": "FFmpegExtractAudio",
                "preferredcodec": "mp3",
                "preferredquality": "192",
            }
        ]
    else:
        m = re.match(r"^(\d+)p$", quality.lower().strip())
        max_dim = int(m.group(1)) if m else 720
        # Support both landscape (height <= max_dim) and vertical 9:16 Reels/TikTok (width <= max_dim)
        fmt = (
            f"bestvideo[height<={max_dim}][vcodec^=avc]+bestaudio[acodec^=mp4a]/"
            f"bestvideo[width<={max_dim}][vcodec^=avc]+bestaudio[acodec^=mp4a]/"
            f"best[height<={max_dim}][vcodec^=avc]/"
            f"best[width<={max_dim}][vcodec^=avc]/"
            f"bestvideo[height<={max_dim}]+bestaudio/"
            f"bestvideo[width<={max_dim}]+bestaudio/"
            f"best[height<={max_dim}]/best[width<={max_dim}]/best"
        )
        postprocessors = []

    ydl_opts: Dict[str, Any] = {
        "quiet": True,
        "no_warnings": True,
        "noplaylist": True,
        "ffmpeg_location": FFMPEG_EXE,
        "js_runtimes": {"node": {}},
        "http_headers": {"User-Agent": BROWSER_UA},
        "outtmpl": f"{out_base}.%(ext)s",
        "format": fmt,
        "format_sort": ["vcodec:h264", "acodec:m4a"],
        "progress_hooks": [progress_hook],
        "socket_timeout": 25,
        "retries": 3,
    }
    if not is_audio:
        ydl_opts["merge_output_format"] = "mp4"
        ydl_opts["postprocessor_args"] = {"merger": ["-movflags", "+faststart"]}
    if postprocessors:
        ydl_opts["postprocessors"] = postprocessors

    try:
        _update_job(job_id, status="downloading", stage="Connecting to source...", progress=4.0)
        info = None
        final_file = ""

        try:
            with yt_dlp.YoutubeDL(ydl_opts) as ydl:
                info = ydl.extract_info(url, download=True)
                if "entries" in info and info["entries"]:
                    info = next((e for e in info["entries"] if e), info)
        except DownloadCancelledError:
            raise
        except Exception as ydl_err:
            parsed_path = urllib.parse.urlparse(url).path.lower()
            if parsed_path.endswith((".mp4", ".webm", ".mov", ".m4v", ".mp3", ".m4a")):
                direct_out = f"{out_base}.{target_ext}"
                req = urllib.request.Request(url, headers={"User-Agent": BROWSER_UA})
                with urllib.request.urlopen(req, timeout=25) as resp, open(direct_out, "wb") as out_f:
                    total = int(resp.headers.get("Content-Length") or 0)
                    done = 0
                    while True:
                        if job_id in CANCELLED_JOBS:
                            raise DownloadCancelledError("Download cancelled.")
                        chunk = resp.read(65536)
                        if not chunk:
                            break
                        out_f.write(chunk)
                        done += len(chunk)
                        pct = round((done / total) * 90.0, 1) if total else 60.0
                        _update_job(job_id, status="downloading", stage="Downloading media...", progress=pct)
                final_file = direct_out
                info = {"title": custom_title or os.path.basename(parsed_path) or "Video"}
            else:
                raise ydl_err

        if not final_file:
            for ext_cand in (target_ext, "mp4", "mkv", "webm", "mp3", "m4a"):
                cand = f"{out_base}.{ext_cand}"
                if os.path.exists(cand):
                    final_file = cand
                    target_ext = ext_cand
                    break
            if not final_file:
                for fn in os.listdir(EPHEMERAL_DIR):
                    if fn.startswith(job_id):
                        final_file = os.path.join(EPHEMERAL_DIR, fn)
                        target_ext = fn.rsplit(".", 1)[-1].lower()
                        break

        if not final_file or not os.path.exists(final_file):
            raise RuntimeError("Failed to prepare output file.")

        # Guarantee universal H.264 (avc1, yuv420p) + AAC-LC so every phone/PC plays video + sound!
        if not is_audio:
            probe = probe_media_codecs(final_file)
            vcodec = probe.get("vcodec", "")
            acodec = probe.get("acodec", "")
            audio_line = probe.get("audio_line", "")
            pix_fmt = probe.get("pix_fmt", "")

            needs_transcode = (
                target_ext != "mp4"
                or vcodec != "h264"
                or (pix_fmt and pix_fmt not in ("yuv420p", "yuvj420p"))
                or (acodec and acodec != "aac")
                or "he-aac" in audio_line
            )

            if needs_transcode:
                _update_job(
                    job_id,
                    status="merging",
                    stage="Optimizing H.264 MP4 for your device...",
                    progress=95.0,
                )
                mp4_fixed = f"{out_base}_h264.mp4"
                subprocess.run(
                    [
                        FFMPEG_EXE,
                        "-y",
                        "-threads",
                        "1",
                        "-i",
                        final_file,
                        "-vf",
                        "scale='trunc(iw/2)*2':'trunc(ih/2)*2'",
                        "-c:v",
                        "libx264",
                        "-preset",
                        "ultrafast",
                        "-x264-params",
                        "rc-lookahead=10:ref=1:bframes=0",
                        "-crf",
                        "23",
                        "-pix_fmt",
                        "yuv420p",
                        "-profile:v",
                        "high",
                        "-level",
                        "4.1",
                        "-c:a",
                        "aac",
                        "-b:a",
                        "128k",
                        "-ar",
                        "44100",
                        "-max_muxing_queue_size",
                        "512",
                        "-movflags",
                        "+faststart",
                        mp4_fixed,
                    ],
                    check=True,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                )
                mp4_dest = f"{out_base}.mp4"
                try:
                    if os.path.exists(final_file) and final_file != mp4_dest:
                        os.remove(final_file)
                except OSError:
                    pass
                os.replace(mp4_fixed, mp4_dest)
                final_file = mp4_dest
                target_ext = "mp4"

        info = info or {}
        raw_title = custom_title or info.get("title") or "Video"
        clean_filename = sanitize_filename(raw_title, target_ext)
        size_bytes = os.path.getsize(final_file)

        _update_job(
            job_id,
            status="completed",
            stage="Ready! Saving to your device...",
            progress=100.0,
            filename=clean_filename,
            ext=target_ext,
            size_bytes=size_bytes,
            size_human=human_size(size_bytes),
            file_path=final_file,
            download_url=f"/api/download/{job_id}",
        )
        gc.collect()

    except DownloadCancelledError:
        for fn in os.listdir(EPHEMERAL_DIR):
            if fn.startswith(job_id):
                try:
                    os.remove(os.path.join(EPHEMERAL_DIR, fn))
                except OSError:
                    pass
        _update_job(job_id, status="cancelled", stage="Cancelled", error="Cancelled by user.")

    except Exception as exc:
        err_msg = re.sub(r"\x1b\[[0-9;]*m", "", str(exc)).replace("ERROR:", "").strip()
        _update_job(
            job_id,
            status="failed",
            stage="Failed",
            error=err_msg[:240] or "Failed to download this video.",
        )


def start_prepare_job(
    url: str,
    quality: str = "720p",
    title: Optional[str] = None,
    job_id: Optional[str] = None,
) -> Dict[str, Any]:
    clean_url = (url or "").strip()
    if not clean_url or not re.match(r"^https?://", clean_url, re.IGNORECASE):
        raise ValueError("Please paste a valid http:// or https:// video link.")

    if job_id and re.match(r"^dl_[a-f0-9]{12}$", job_id):
        resolved_id = job_id
    else:
        resolved_id = f"dl_{uuid.uuid4().hex[:12]}"

    with JOBS_LOCK:
        if resolved_id in JOBS:
            return _public_job(JOBS[resolved_id])
        job = {
            "job_id": resolved_id,
            "url": clean_url,
            "title": title or "Video",
            "quality": quality,
            "status": "queued",
            "stage": "Starting download...",
            "progress": 2.0,
            "speed_human": "",
            "eta_human": "",
            "error": "",
            "filename": "",
            "ext": "mp3" if quality.lower() in ("audio", "mp3") else "mp4",
            "size_bytes": 0,
            "size_human": "",
            "file_path": "",
            "download_url": "",
            "created_at": time.time(),
            "updated_at": time.time(),
        }
        JOBS[resolved_id] = job

    EXECUTOR.submit(_run_prepare_worker, resolved_id, clean_url, quality, title)
    return _public_job(job)


def _public_job(j: Dict[str, Any]) -> Dict[str, Any]:
    out = dict(j)
    out.pop("file_path", None)
    return out


def get_job(job_id: str, include_internal: bool = False) -> Optional[Dict[str, Any]]:
    with JOBS_LOCK:
        j = JOBS.get(job_id)
        if not j:
            return None
        return dict(j) if include_internal else _public_job(j)


def cancel_job(job_id: str) -> bool:
    with JOBS_LOCK:
        if job_id not in JOBS:
            return False
        CANCELLED_JOBS.add(job_id)
        JOBS[job_id]["status"] = "cancelled"
        JOBS[job_id]["stage"] = "Cancelling..."
    return True
