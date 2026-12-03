from functools import lru_cache
import logging
import os
from threading import Lock
from time import monotonic
from urllib.parse import quote
from uuid import uuid4

import syncedlyrics
from fastapi import Depends, FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import Response

from alignment import align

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
            "revision": "upload-diagnostics-v1"}


def lookup(query):
    logger.info("Searching for synchronized lyrics")
    try:
        lyrics = syncedlyrics.search(query, synced_only=True)
    except Exception as exc:
        logger.exception("Lyrics search failed")
        raise HTTPException(502, "The lyrics service could not complete the search.") from exc
    if not lyrics:
        logger.info("Lyrics search returned no matches")
        raise HTTPException(404, "Synced lyrics not found. Try including the artist name.")
    logger.info("Lyrics search completed")
    return lyrics


def download(text, name, extension, headers=None):
    stem = "".join(c for c in name if c.isalnum() or c in " _-").strip() or "lyrics"
    return Response(text, media_type="text/plain", headers={
        "Content-Disposition": f"attachment; filename*=UTF-8''{quote(stem)}.{extension}",
        **(headers or {}),
    })


@app.get("/download")
def get_lyrics(query: str):
    return download(lookup(query), query, "txt")


@lru_cache(maxsize=1)
def speech_model():
    model_name = os.getenv("WHISPER_MODEL", "tiny")
    logger.info("Loading Whisper %s model; first use may download the model", model_name)
    from faster_whisper import WhisperModel
    model = WhisperModel(model_name, device="cpu", compute_type="int8", cpu_threads=1, num_workers=1)
    logger.info("Whisper model ready")
    return model


@app.post("/align", dependencies=[Depends(reserve_alignment)])
def align_lyrics(audio: UploadFile = File(...), query: str = Form(""), lrc: UploadFile = File(None)):
    started = monotonic()
    logger.info("Alignment request received; MP3 upload parsed")
    if lrc is not None:
        try:
            source = lrc.file.read().decode("utf-8-sig")
        except UnicodeDecodeError as exc:
            raise HTTPException(422, "Save the LRC file as UTF-8 and try again.") from exc
    elif query.strip():
        source = lookup(query.strip())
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
        result, shift, matches = align(source, words)
    except ValueError as exc:
        logger.warning("Alignment could not complete: %s", exc)
        raise HTTPException(422, str(exc)) from exc
    except Exception as exc:
        logger.exception("Audio transcription failed")
        raise HTTPException(422, "Could not transcribe this recording. Check that the MP3 plays correctly.") from exc
    logger.info("Alignment finished in %.1f seconds; shift %d ms from %d matching lines",
                monotonic() - started, shift, matches)
    return download(result, query or (audio.filename or "lyrics").rsplit(".", 1)[0], "lrc", {
        "X-Timing-Shift-Ms": str(shift), "X-Matched-Lines": str(matches),
    })
