import asyncio
import os
import re
import urllib.parse
import urllib.request
from typing import Optional

import yt_dlp
from fastapi import FastAPI, HTTPException, Query, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, HTMLResponse, Response
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

from .downloader import (
    BROWSER_UA,
    FFMPEG_EXE,
    analyze_video_url,
    cancel_job,
    cleanup_expired_ephemeral,
    get_job,
    sanitize_filename,
    start_prepare_job,
)

BASE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
FRONTEND_DIR = os.path.join(BASE_DIR, "frontend")

app = FastAPI(
    title="VibeSave Direct Video Downloader",
    version="3.1.0",
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)


@app.middleware("http")
async def no_cache_frontend(request: Request, call_next):
    response = await call_next(request)
    if request.url.path in ("/", "/index.html", "/app.js", "/styles.css"):
        response.headers["Cache-Control"] = "no-store, no-cache, must-revalidate, max-age=0"
        response.headers["Pragma"] = "no-cache"
    return response


class AnalyzeRequest(BaseModel):
    url: str


class PrepareRequest(BaseModel):
    url: str
    quality: str = "720p"
    title: Optional[str] = None
    job_id: Optional[str] = None


def _build_file_response(job: dict) -> FileResponse:
    file_path = job.get("file_path") or ""
    if not file_path or not os.path.exists(file_path):
        raise HTTPException(status_code=404, detail="Temporary file expired.")

    ext = job.get("ext", "mp4")
    clean_name = sanitize_filename(job.get("filename") or job.get("title") or "Video", ext)
    stem = clean_name[: -(len(ext) + 1)] if clean_name.lower().endswith(f".{ext.lower()}") else clean_name
    ascii_stem = re.sub(r"[^A-Za-z0-9._ -]+", "", stem).strip(" ._") or f"video_{job['job_id'][-6:]}"
    ascii_name = f"{ascii_stem}.{ext}"
    utf8_name = urllib.parse.quote(clean_name)

    headers = {
        "Content-Disposition": f'attachment; filename="{ascii_name}"; filename*=UTF-8\'\'{utf8_name}',
        "Access-Control-Expose-Headers": "Content-Disposition, Content-Length",
        "Cache-Control": "no-store",
    }
    return FileResponse(
        path=file_path,
        media_type="application/octet-stream",
        headers=headers,
    )


@app.get("/api/health")
def api_health():
    cleanup_expired_ephemeral()
    return {
        "status": "ok",
        "mode": "direct-to-device",
        "cloud_storage": False,
        "yt_dlp_version": yt_dlp.version.__version__,
        "ffmpeg_ready": bool(FFMPEG_EXE and os.path.exists(FFMPEG_EXE)),
    }


@app.post("/api/analyze")
def api_analyze(req: AnalyzeRequest):
    try:
        return analyze_video_url(req.url)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Unable to analyze link: {exc}")


@app.get("/api/thumb")
def api_proxy_thumb(url: str = Query(...)):
    if not url.startswith(("http://", "https://")):
        raise HTTPException(status_code=400, detail="Invalid thumbnail URL.")
    try:
        req = urllib.request.Request(url, headers={"User-Agent": BROWSER_UA})
        with urllib.request.urlopen(req, timeout=8) as resp:
            data = resp.read()
            ctype = resp.headers.get("Content-Type") or "image/jpeg"
        return Response(content=data, media_type=ctype, headers={"Cache-Control": "max-age=600"})
    except Exception:
        svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 640 360">
          <defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1">
            <stop offset="0%" stop-color="#1E0B3B"/><stop offset="100%" stop-color="#9333EA"/>
          </linearGradient></defs>
          <rect width="640" height="360" fill="url(#g)"/>
          <polygon points="295,148 295,212 352,180" fill="#FFFFFF"/>
        </svg>"""
        return Response(content=svg, media_type="image/svg+xml")


@app.post("/api/prepare")
def api_prepare_download(req: PrepareRequest):
    try:
        return start_prepare_job(
            url=req.url,
            quality=req.quality,
            title=req.title,
            job_id=req.job_id,
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Failed to start download: {exc}")


@app.api_route("/api/direct", methods=["GET", "HEAD"])
async def api_direct_to_device(
    url: str = Query(...),
    quality: str = Query("720p"),
    title: Optional[str] = Query(None),
    job_id: Optional[str] = Query(None),
):
    """Single-click direct-to-device endpoint: prepares (or attaches to job_id) and streams attachment."""
    try:
        pub_job = start_prepare_job(url=url, quality=quality, title=title, job_id=job_id)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))

    jid = pub_job["job_id"]
    for _ in range(720):  # Wait up to 180s
        job = get_job(jid, include_internal=True)
        if not job:
            raise HTTPException(status_code=404, detail="Download session expired.")
        st = job.get("status")
        if st == "completed":
            return _build_file_response(job)
        if st in ("failed", "cancelled"):
            err = job.get("error") or "Download cancelled or failed."
            return HTMLResponse(
                content=f"<script>window.close();</script><p style='font-family:sans-serif'>{err}</p>",
                status_code=400,
            )
        await asyncio.sleep(0.25)

    raise HTTPException(status_code=504, detail="Download timed out.")


@app.get("/api/jobs/{job_id}")
def api_get_job(job_id: str):
    job = get_job(job_id, include_internal=False)
    if not job:
        raise HTTPException(status_code=404, detail="Job expired or not found.")
    return job


@app.post("/api/jobs/{job_id}/cancel")
def api_cancel_job(job_id: str):
    if not cancel_job(job_id):
        raise HTTPException(status_code=404, detail="Job not found.")
    return {"cancelled": True}


@app.api_route("/api/download/{job_id}", methods=["GET", "HEAD"])
def api_stream_to_device(job_id: str):
    job = get_job(job_id, include_internal=True)
    if not job or job.get("status") != "completed":
        raise HTTPException(status_code=404, detail="File not ready or expired.")
    return _build_file_response(job)


if os.path.exists(FRONTEND_DIR):
    app.mount("/", StaticFiles(directory=FRONTEND_DIR, html=True), name="frontend")
