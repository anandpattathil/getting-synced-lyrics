"""Estimate one recording-wide shift from timestamped, transcribed words."""
import re
import unicodedata
from collections import Counter, defaultdict
from statistics import median

CLOCK = r"(\d+):([0-5]\d)(?:[.:](\d{1,3}))?"
LINE = re.compile(r"\[" + CLOCK + r"\]")
WORD = re.compile("<" + CLOCK + ">")
OFFSET = re.compile(r"(?im)^\s*\[offset:\s*([+-]?\d+)\s*\]\s*$")


def milliseconds(match):
    minutes, seconds, fraction = match.groups()
    return (int(minutes) * 60 + int(seconds)) * 1000 + int((fraction or "").ljust(3, "0"))


def tokens(text):
    text = unicodedata.normalize("NFKC", text).casefold()
    return re.findall(r"[^\W_]+", text.replace("’", "").replace("'", ""), re.UNICODE)


def align(lrc, words):
    # Use unique line openings so a repeated chorus cannot vote for the wrong verse.
    lines = []
    for line in lrc.splitlines():
        stamps = list(LINE.finditer(line))
        if stamps:
            phrase = tokens(WORD.sub("", line[stamps[-1].end():]))
            if phrase:
                lines.extend((milliseconds(stamp), tuple(phrase[:4])) for stamp in stamps)
    if not lines:
        raise ValueError("The lyrics contain no timestamped lines.")
    stream = [(token, round(start * 1000)) for word, start in words for token in tokens(word)]
    counts = Counter(phrase for _, phrase in lines)
    starts = defaultdict(list)
    for i, (_, start) in enumerate(stream):
        for size in (2, 3, 4):
            if i + size <= len(stream):
                phrase = tuple(word for word, _ in stream[i:i + size])
                if counts[phrase] == 1:
                    starts[phrase].append(start)

    offsets = [(starts[p][0] - stamp, stamp) for stamp, p in lines if len(starts[p]) == 1]
    if offsets:
        shift = median(delta for delta, _ in offsets)
        agreeing = [(d, t) for d, t in offsets if abs(d - shift) <= 750]
        if len(agreeing) >= max(3, len(offsets) * 0.7):
            times = [t for _, t in agreeing]
            track_times = [t for t, _ in lines]
            if max(times) - min(times) >= max(5000, (max(track_times) - min(track_times)) / 2):
                shift = round(median(d for d, _ in agreeing))
                break_even = OFFSET.search(lrc)
                old_offset = int(break_even[1]) if break_even else 0

                def shifted(match):
                    ms = max(0, milliseconds(match) + shift)
                    minute, ms = divmod(ms, 60000)
                    second, ms = divmod(ms, 1000)
                    precision = 3 if ms % 10 else 2
                    fraction = f"{ms:03d}"[:precision]
                    return f"{match[0][0]}{minute:02d}:{second:02d}.{fraction}{match[0][-1]}"

                result = WORD.sub(shifted, LINE.sub(shifted, lrc))
                # Times now refer directly to the recording, so neutralize player offsets.
                result = re.sub(r"(?i)\[offset:\s*[+-]?\d+\s*\]", "[offset:0]", result)
                return result, shift + old_offset, len(agreeing)
    raise ValueError("Too few lines across the recording agree on one timing shift. Check the song version.")
