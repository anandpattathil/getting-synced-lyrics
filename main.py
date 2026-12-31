from collections import Counter, defaultdict
from functools import lru_cache
import logging
import math
import os
import re
from threading import Lock
from time import monotonic
from typing import Annotated
from urllib.parse import quote
from uuid import uuid4

import requests
from fastapi import Depends, FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import Response

from alignment import LINE, NoPhraseMatch, candidate_votes, lyric_lines, match_lines, match_votes, tokens

app = FastAPI()
logger = logging.getLogger("uvicorn.error")
alignment_lock = Lock()
model_lock = Lock()
SAMPLE_RATE = 16000
WINDOW = 30
MEDIA_LABEL = re.compile(r"[(\[]\s*(?:official\s+)?(?:audio|music video|video|lyrics?|lyric video)\s*[)\]]", re.I)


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
            "revision": "studio-v10"}


def search_queries(query):
    # Preserve literal titles like "Stand By Me" when they already match.
    yield {"q": query}
    cleaned = re.sub(r"(?i)\.(?:mp3(?:\.mpeg)?|lrc)$", "", query)
    cleaned = MEDIA_LABEL.sub(" ", cleaned)
    cleaned = " ".join(cleaned.split())
    if cleaned and cleaned != query:
        yield {"q": cleaned}
    parts = re.fullmatch(r"(.+) by (.+)", cleaned, re.IGNORECASE)
    if parts:
        yield {"track_name": parts[1], "artist_name": parts[2]}


def catalog_search(params, timeout=(10, 30)):
    try:
        response = requests.get(
            "https://lrclib.net/api/search", params=params,
            headers={"User-Agent": "SyncYoLyrics/0.2"}, timeout=timeout,
        )
        response.raise_for_status()
        records = response.json()
        if not isinstance(records, list):
            raise ValueError("Unexpected LRCLIB response")
        return [item for item in records if isinstance(item, dict)
                and isinstance(item.get("syncedLyrics"), str)
                and LINE.search(item["syncedLyrics"])]
    except (requests.RequestException, ValueError) as exc:
        logger.exception("Lyrics search failed")
        raise HTTPException(502, "The lyrics service could not complete the search.") from exc


def lookup(query, duration=None):
    logger.info("Searching LRCLIB; recording duration=%s", duration)
    for params in search_queries(query.strip()):
        candidates = catalog_search(params)
        if candidates:
            break
    else:
        logger.info("Lyrics search returned no matches")
        raise HTTPException(404, "Synced lyrics not found. Try including the artist name.")
    return choose_track(candidates, query, duration)


def choose_track(candidates, query, duration):
    if duration is None:
        return candidates[0]["syncedLyrics"], None
    timed = [item for item in candidates if isinstance(item.get("duration"), (int, float))
             and math.isfinite(item["duration"]) and item["duration"] > 0]
    if not timed:
        return candidates[0]["syncedLyrics"], None
    query_words = set(tokens(query))

    def rank(item):
        difference = abs(item["duration"] - duration)
        title = f"{item.get('trackName') or ''} {item.get('artistName') or ''}"
        overlap = len(query_words.intersection(tokens(title)))
        # Within the two-second tolerance, prefer a closer title/artist match.
        return (max(2, difference), -overlap, difference)

    best = min(timed, key=rank)
    difference = abs(best["duration"] - duration)
    logger.info("Selected LRCLIB track %s; duration difference %.2f seconds", best.get("id"), difference)
    return best["syncedLyrics"], difference


def recording_query(query):
    """Remove promotional labels and duplicate credits, keeping subtitles and editions."""
    cleaned = MEDIA_LABEL.sub(" ", query)
    cleaned = re.sub(r"(?i)\[(?:the )?official [^\[\]]{0,100}\b(?:song|anthem)\]", " ", cleaned)
    credit = re.search(r"(?i)\((?:ft|feat|featuring)\.?\s+([^()]+)\)", cleaned)
    if credit:
        rest = cleaned[:credit.start()] + " " + cleaned[credit.end():]
        if set(tokens(credit[1])).issubset(tokens(cleaned[credit.end():])):
            cleaned = rest.replace("/", " ")
    return " ".join(cleaned.split())


def compare_timing(query, duration, lines, result, words, difference):
    """Try one alternate catalog entry against the same full transcription."""
    if result.spread_ms <= 1000 or result.section_shifts:
        return result, difference
    cleaned = recording_query(query)
    if not cleaned or cleaned == " ".join(query.split()):
        return result, difference
    original = {phrase for _, phrase in lines if len(phrase) >= 3}
    if len(original) < 5:
        return result, difference
    try:
        candidates = catalog_search({"q": cleaned}, timeout=(2, 3))
        if not candidates:
            return result, difference
        source, gap = choose_track(candidates, cleaned, duration)
        if gap is None or gap > 2:
            return result, difference
        other_lines = lyric_lines(source)
        # Compare the same distinct phrases. Splitting lines or repeating a
        # chorus must not win, nor should a different version with a shared hook.
        other = {phrase for _, phrase in other_lines if len(phrase) >= 3}
        shared = original & other
        if len(shared) < max(5, 0.7 * max(len(original), len(other))):
            return result, difference
        alternative = match_lines(source, other_lines, words)
    except (HTTPException, ValueError):
        # An unavailable catalog or unusable alternate must not lose a valid sync.
        return result, difference
    before = len(shared & result.close_phrases)
    after = len(shared & alternative.close_phrases)
    if (alternative.confidence != "low" and alternative.coverage >= 0.4
            and after >= max(5, before + 2) and alternative.spread_ms < result.spread_ms):
        logger.info("Alternate timing improved close phrase starts from %d to %d", before, after)
        return alternative, gap
    return result, difference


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
    return download(lyrics, query, "lrc")


@lru_cache(maxsize=1)
def speech_model():
    model_name = os.getenv("WHISPER_MODEL", "tiny")
    logger.info("Loading Whisper %s model; first use may download the model", model_name)
    from faster_whisper import WhisperModel
    model = WhisperModel(model_name, device="cpu", compute_type="int8", cpu_threads=1, num_workers=1)
    logger.info("Whisper model ready")
    return model


def get_model():
    # lru_cache alone can run the loader twice during concurrent cold starts.
    with model_lock:
        try:
            return speech_model()
        except Exception as exc:
            logger.exception("Whisper model loading failed")
            raise HTTPException(503, "The server could not load Whisper. Try again shortly.") from exc


@app.get("/warmup")
def warmup():
    get_model()
    return {"status": "ready"}


def sample_starts(lines):
    """Pick lyric-rich 30-second windows in opposite halves of the track."""
    counts = Counter(phrase for _, phrase in lines)
    windows = defaultdict(set)
    for stamp, phrase in lines:
        if len(phrase) >= 3 and counts[phrase] == 1:
            start = stamp // (WINDOW * 1000) * WINDOW
            windows[start].add(stamp)
    choices = [start for start, stamps in windows.items() if len(stamps) >= 3]
    if len(choices) < 2:
        return None
    times = [stamp / 1000 for stamp, _ in lines]
    midpoint = (min(times) + max(times)) / 2
    early = [start for start in choices if start + WINDOW <= midpoint]
    late = [start for start in choices if start >= midpoint]
    if not early or not late:
        return None
    separation = max(60, (max(times) - min(times)) * 0.45)

    def quality(pair):
        a, b = pair
        # Balance how many anchors are available against how much of the
        # track they cover. A dense verse alone gives little evidence of drift.
        return (len(windows[a]) + len(windows[b])) * (b - a)

    pairs = ((a, b) for a in early for b in late if b - a >= separation)
    best = max(pairs, key=quality, default=None)
    if best is None:
        return None
    first, last = best
    remaining = [start for start in choices if start not in best]
    return [first, last] + sorted(remaining, key=lambda start: -len(windows[start]))


def decode_recording(file):
    from faster_whisper.audio import decode_audio
    return decode_audio(file, sampling_rate=SAMPLE_RATE)


def transcribe(model, audio, offset=0, language=None):
    segments, info = model.transcribe(
        audio, word_timestamps=True, condition_on_previous_text=False,
        beam_size=1, best_of=1, temperature=0.0, language=language,
    )
    words = [(word.word, offset + word.start) for segment in segments
             for word in (segment.words or [])]
    return words, info


def sampled_result(source, lines, groups):
    if sum(bool(group) for group in groups) < 2:
        return None
    votes = [vote for group in groups for vote in group if len(vote.phrase) >= 3]
    if len(votes) < 5:
        return None
    # Missing first words are poor timing anchors. Use them as corroboration
    # only when we don't already have enough directly observed line starts.
    anchors = [vote for vote in votes if vote.onset]
    if len({vote.phrase for vote in anchors}) >= 5:
        votes = anchors
    result = match_votes(source, lines, votes, sampled=True)
    if (result.confidence == "high" and result.unique_matches >= 5
            and result.coverage >= 0.45
            and result.matched_lines >= 0.8 * result.candidate_lines):
        return result
    return None


def extra_window(starts, groups, duration):
    # Favor the half that produced fewer distinct opening words.
    first, last = starts[:2]
    counts = [len({v.phrase for v in group if v.onset and len(v.phrase) >= 3}) for group in groups]
    weak = first if counts[0] < counts[1] else last
    candidates = [start for start in starts[2:] if start + 15 <= duration]
    if counts[0] == counts[1]:
        return next(iter(candidates), None)
    return min(candidates, key=lambda start: abs(start - weak), default=None)


LANGUAGES = ("en", "es", "fr", "de", "pt", "it", "hi", "ta", "te", "ml", "kn", "bn",
             "mr", "ur", "ja", "ko", "zh", "ar", "ru", "id", "tr")


def lyric_language(lines):
    # Hints only for strongly represented, distinctive scripts. Latin text,
    # mixed scripts and ambiguous alphabets still use speech detection.
    scripts = (("ml", 0x0D00, 0x0D7F), ("ta", 0x0B80, 0x0BFF), ("te", 0x0C00, 0x0C7F),
               ("kn", 0x0C80, 0x0CFF), ("ko", 0xAC00, 0xD7AF), ("ja", 0x3040, 0x30FF))
    letters = [ord(c) for _, phrase in lines[:100] for word in phrase for c in word if c.isalpha()]
    if len(letters) >= 30:
        for code, low, high in scripts:
            if sum(low <= c <= high for c in letters) >= .8 * len(letters):
                return code
    return None


def sync_recording(model, file, source, lines, quick, hint=""):
    """Return the alignment and reusable words, or None for an early stop."""
    starts = sample_starts(lines) if quick else None
    fixed = None if hint == "mixed" else (hint or lyric_language(lines))
    if not starts:
        words, _ = transcribe(model, file, language=fixed)
        return match_lines(source, lines, words), words

    # Decode once. On an uncertain result, fill only the gaps between clips.
    audio = decode_recording(file)
    duration = len(audio) / SAMPLE_RATE
    if duration < 100 or starts[1] + 15 > duration:
        words, _ = transcribe(model, audio, language=fixed)
        return match_lines(source, lines, words), words

    def clip(start, end, language):
        samples = audio[start * SAMPLE_RATE:end * SAMPLE_RATE]
        return transcribe(model, samples, start, language)

    sections = {}
    groups = []
    language = fixed
    for index in range(3):
        if index == 2:
            start = extra_window(starts, groups, duration) if duration >= 135 else None
            if start is None:
                break
        else:
            start = starts[index]
        section, info = clip(start, start + WINDOW, language)
        sections[start] = section
        # Match independently so a phrase cannot span the gap between clips.
        groups.append(candidate_votes(lines, section))
        if not hint and not fixed and info.language_probability >= 0.8 and any(v.onset for v in groups[-1]):
            language = info.language
        if len(sections) >= 2:
            result = sampled_result(source, lines, groups)
            if result is not None:
                return result, None

    words = []
    cursor = 0
    for start in sorted(sections):
        if cursor < start:
            more, _ = clip(cursor, start, language)
            words.extend(more)
        words.extend(sections[start])
        cursor = start + WINDOW
    if cursor < duration:
        more, _ = clip(cursor, math.ceil(duration), language)
        words.extend(more)
    return match_lines(source, lines, words), words


@app.post("/align", dependencies=[Depends(reserve_alignment)])
def align_lyrics(audio: UploadFile = File(...), query: str = Form(""),
                 lrc: UploadFile = File(None), allow_tentative: bool = Form(False),
                 quick: Annotated[bool, Form()] = False, language: Annotated[str, Form()] = ""):
    started = monotonic()
    logger.info("Alignment request received; MP3 upload parsed")
    duration = duration_difference = None
    if language and language != "mixed" and language not in LANGUAGES:
        raise HTTPException(422, "Choose a supported language or Auto.")
    if lrc is not None:
        try:
            data = lrc.file.read(4 * 1024 * 1024 + 1)
            if len(data) > 4 * 1024 * 1024:
                raise HTTPException(413, "Choose an LRC under 4 MB.")
            source = data.decode("utf-8-sig")
        except UnicodeDecodeError as exc:
            raise HTTPException(422, "Save the LRC file as UTF-8 and try again.") from exc
    elif query.strip():
        duration = recording_duration(audio)
        source, duration_difference = lookup(query.strip(), duration)
    else:
        raise HTTPException(422, "Provide a song name or an existing LRC file.")
    try:
        lines = lyric_lines(source)
    except ValueError as exc:
        raise HTTPException(422, str(exc)) from exc
    mismatch = duration_difference is not None and duration_difference > 2
    model = get_model()
    try:
        result, words = sync_recording(model, audio.file, source, lines, quick and not mismatch, language)
        stopped_early = words is None
        if duration is not None and not stopped_early and not mismatch:
            result, duration_difference = compare_timing(query, duration, lines, result, words, duration_difference)
    except NoPhraseMatch as exc:
        if not allow_tentative:
            raise HTTPException(422, str(exc)) from exc
        result = None
    except ValueError as exc:
        logger.warning("Alignment could not complete: %s", exc)
        raise HTTPException(422, str(exc)) from exc
    except Exception as exc:
        logger.exception("Audio transcription failed")
        raise HTTPException(422, "Could not transcribe this recording. Check that the MP3 plays correctly.") from exc
    name = query or (audio.filename or "lyrics").rsplit(".", 1)[0]
    duration_header = "unknown" if duration_difference is None else f"{duration_difference:.2f}"
    # A lone match in a long track can be a repeated hook in a different verse.
    # Return the original text, including any offset tags, without applying a guess.
    line_count = len({stamp for stamp, _ in lines})
    if result is None or (allow_tentative and result.matched_lines < 3 and line_count >= 20):
        matched = result.matched_lines if result else 0
        logger.info("Keeping original LRC timing with %d matching lines", matched)
        return download(source, name, "original.lrc", {
            "X-Sync-Mode": "original", "X-Alignment-Confidence": "low",
            "X-Timing-Shift-Ms": "0", "X-Timing-Sections": "0",
            "X-Matched-Lines": str(matched), "X-Candidate-Lines": str(line_count),
            "X-Duration-Difference-Seconds": duration_header,
        })
    if mismatch:
        result.confidence = "low"
    logger.info("Alignment finished in %.1f seconds; shift %d ms from %d lines; confidence %s",
                monotonic() - started, result.shift_ms, result.matched_lines, result.confidence)
    if result.confidence != "high" and not allow_tentative:
        raise HTTPException(409, "A tentative offset was found. Update the app to review and save it.")
    # Bound header size on long tracks. Only corrected clocks and d/p flags
    # leave the matcher, never the speech transcript.
    marks = result.line_matches
    visible = marks if len(marks) <= 180 else [marks[round(i*(len(marks)-1)/179)] for i in range(180)]
    return download(result.text, name, "lrc", {
        "X-Line-Count": str(len(lyric_lines(result.text))),
        "X-Direct-Starts": str(sum(d for _, d in marks)),
        "X-Line-Matches": ",".join(f"{t}{'d' if direct else 'p'}" for t, direct in visible),
        "X-Timing-Kind": result.timing_kind,
        "X-Timing-Shift-Ms": str(result.shift_ms), "X-Matched-Lines": str(result.matched_lines),
        "X-Candidate-Lines": str(result.candidate_lines), "X-Alignment-Confidence": result.confidence,
        "X-Offset-Spread-Ms": str(result.spread_ms),
        "X-Sync-Mode": "quick" if stopped_early else "full",
        "X-Timing-Sections": str(len(result.section_shifts)),
        "X-Duration-Difference-Seconds": duration_header,
    })
