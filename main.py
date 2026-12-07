from functools import lru_cache
import logging
import math
import os
from threading import Lock
from time import monotonic
from urllib.parse import quote
from uuid import uuid4

import requests
from fastapi import Depends, FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import Response

from alignment import LINE, estimate_alignment

app = FastAPI()
logger = logging.getLogger("uvicorn.error")
alignment_lock = Lock()


@app.middleware("http")
async def log_request(request, call_next):
    request_id = uuid4().hex[:8]
    started = monotonic()
    logger.info("Request %s started: %s %s; content-length=%s",
                request_id, request.method, request.url.path,
                request.headers.get("content-length", "unknown"))
    try:
        response = await call_next(request)
    except Exception:
        logger.exception("Request %s failed after %.1f seconds", request_id, monotonic() - started)
        raise
    logger.info("Request %s returned %d after %.1f seconds",
                request_id, response.status_code, monotonic() - started)
    return response


def reserve_alignment():
    if not alignment_lock.acquire(blocking=False):
        raise HTTPException(503, "Another recording is being processed. Try again when it finishes.")
    try:
        yield
    finally:
        alignment_lock.release()


@app.get("/")
def home():
    return {"status": "Lyrics API is live. Go to /docs to test endpoints.",
            "revision": "offset-clusters-v2"}


def lookup(query, duration=None):
    logger.info("Searching LRCLIB; recording duration=%s", duration)
    try:
        response = requests.get(
            "https://lrclib.net/api/search", params={"q": query},
            headers={"User-Agent": "SyncYoLyrics/0.2"}, timeout=(10, 30),
        )
        response.raise_for_status()
        records = response.json()
        if not isinstance(records, list):
            raise ValueError("Unexpected LRCLIB response")
        candidates = [item for item in records if isinstance(item, dict)
                      and isinstance(item.get("syncedLyrics"), str)
                      and LINE.search(item["syncedLyrics"])]
    except (requests.RequestException, ValueError) as exc:
        logger.exception("Lyrics search failed")
        raise HTTPException(502, "The lyrics service could not complete the search.") from exc
    if not candidates:
        logger.info("Lyrics search returned no matches")
        raise HTTPException(404, "Synced lyrics not found. Try including the artist name.")
    if duration is None:
        return candidates[0]["syncedLyrics"], None
    timed = [item for item in candidates if isinstance(item.get("duration"), (int, float))
             and math.isfinite(item["duration"]) and item["duration"] > 0]
    if not timed:
        return candidates[0]["syncedLyrics"], None
    best = min(timed, key=lambda item: abs(item["duration"] - duration))
    difference = abs(best["duration"] - duration)
    logger.info("Selected LRCLIB track %s; duration difference %.2f seconds", best.get("id"), difference)
    return best["syncedLyrics"], difference


def recording_duration(audio):
    import av
    try:
        audio.file.seek(0)
        with av.open(audio.file, mode="r") as container:
            if not container.streams.audio:
                raise ValueError("No audio stream")
            duration = container.duration
            seconds = duration / av.time_base if duration is not None else None
        return seconds if seconds is not None and math.isfinite(seconds) and seconds > 0 else None
    except Exception as exc:
        logger.exception("Could not inspect recording")
        raise HTTPException(422, "Could not read this audio file. Check that it plays correctly.") from exc
    finally:
        audio.file.seek(0)


def download(text, name, extension, headers=None):
    stem = "".join(c for c in name if c.isalnum() or c in " _-").strip() or "lyrics"
    return Response(text, media_type="text/plain", headers={
        "Content-Disposition": f"attachment; filename*=UTF-8''{quote(stem)}.{extension}",
        **(headers or {}),
    })


@app.get("/download")
def get_lyrics(query: str):
    lyrics, _ = lookup(query)
    return download(lyrics, query, "txt")


@lru_cache(maxsize=1)
def speech_model():
    model_name = os.getenv("WHISPER_MODEL", "tiny")
    logger.info("Loading Whisper %s model; first use may download the model", model_name)
    from faster_whisper import WhisperModel
    model = WhisperModel(model_name, device="cpu", compute_type="int8", cpu_threads=1, num_workers=1)
    logger.info("Whisper model ready")
    return model


@app.post("/align", dependencies=[Depends(reserve_alignment)])
def align_lyrics(audio: UploadFile = File(...), query: str = Form(""),
                 lrc: UploadFile = File(None), allow_tentative: bool = Form(False)):
    started = monotonic()
    logger.info("Alignment request received; MP3 upload parsed")
    duration_difference = None
    if lrc is not None:
        try:
            source = lrc.file.read().decode("utf-8-sig")
        except UnicodeDecodeError as exc:
            raise HTTPException(422, "Save the LRC file as UTF-8 and try again.") from exc
    elif query.strip():
        duration = recording_duration(audio)
        source, duration_difference = lookup(query.strip(), duration)
    else:
        raise HTTPException(422, "Provide a song name or an existing LRC file.")
    try:
        model = speech_model()
    except Exception as exc:
        logger.exception("Whisper model loading failed")
        raise HTTPException(503, "The server could not load Whisper. Check installation and model download.") from exc
    try:
        logger.info("Decoding audio and detecting language")
        segments, info = model.transcribe(
            audio.file, word_timestamps=True, condition_on_previous_text=False,
            beam_size=1, best_of=1, temperature=0.0,
        )
        logger.info("Transcribing %.1f seconds of audio", info.duration)
        words = []
        for segment in segments:
            words.extend((w.word, w.start) for w in (segment.words or []))
            logger.info("Transcribed through %.1f seconds of audio; elapsed %.1f seconds",
                        segment.end, monotonic() - started)
        logger.info("Transcription complete; estimating lyric timing shift")
        result = estimate_alignment(source, words)
    except ValueError as exc:
        logger.warning("Alignment could not complete: %s", exc)
        raise HTTPException(422, str(exc)) from exc
    except Exception as exc:
        logger.exception("Audio transcription failed")
        raise HTTPException(422, "Could not transcribe this recording. Check that the MP3 plays correctly.") from exc
    if duration_difference is not None and duration_difference > 2:
        result.confidence = "low"
    logger.info("Alignment finished in %.1f seconds; shift %d ms from %d lines; confidence %s",
                monotonic() - started, result.shift_ms, result.matched_lines, result.confidence)
    if result.confidence != "high" and not allow_tentative:
        raise HTTPException(409, "A tentative offset was found. Update the app to review and save it.")
    return download(result.text, query or (audio.filename or "lyrics").rsplit(".", 1)[0], "lrc", {
        "X-Timing-Shift-Ms": str(result.shift_ms), "X-Matched-Lines": str(result.matched_lines),
        "X-Candidate-Lines": str(result.candidate_lines), "X-Alignment-Confidence": result.confidence,
        "X-Offset-Spread-Ms": str(result.spread_ms),
        "X-Duration-Difference-Seconds": "unknown" if duration_difference is None else f"{duration_difference:.2f}",
    })
