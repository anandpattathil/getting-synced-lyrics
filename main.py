from functools import lru_cache
from urllib.parse import quote

import syncedlyrics
from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import Response

from alignment import align

app = FastAPI()


@app.get("/")
def home():
    return {"status": "Lyrics API is live. Go to /docs to test endpoints."}


def lookup(query):
    try:
        lyrics = syncedlyrics.search(query, synced_only=True)
    except Exception as exc:
        raise HTTPException(502, "The lyrics service could not complete the search.") from exc
    if not lyrics:
        raise HTTPException(404, "Synced lyrics not found. Try including the artist name.")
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
    from faster_whisper import WhisperModel
    return WhisperModel("base", device="cpu", compute_type="int8")


@app.post("/align")
def align_lyrics(audio: UploadFile = File(...), query: str = Form(""), lrc: UploadFile = File(None)):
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
        raise HTTPException(503, "The server could not load Whisper. Check installation and model download.") from exc
    try:
        segments, _ = model.transcribe(audio.file, word_timestamps=True, condition_on_previous_text=False)
        words = ((w.word, w.start) for segment in segments for w in (segment.words or []))
        result, shift, matches = align(source, words)
    except ValueError as exc:
        raise HTTPException(422, str(exc)) from exc
    except Exception as exc:
        raise HTTPException(422, "Could not transcribe this recording. Check that the MP3 plays correctly.") from exc
    return download(result, query or (audio.filename or "lyrics").rsplit(".", 1)[0], "lrc", {
        "X-Timing-Shift-Ms": str(shift), "X-Matched-Lines": str(matches),
    })
