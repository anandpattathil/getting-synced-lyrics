"""Estimate one recording-wide shift from timestamped, transcribed words."""
import re
import unicodedata
from bisect import bisect_right
from collections import defaultdict
from dataclasses import dataclass
from difflib import SequenceMatcher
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


@dataclass
class AlignmentResult:
    text: str
    shift_ms: int
    matched_lines: int
    candidate_lines: int
    confidence: str
    spread_ms: int


def estimate_alignment(lrc, words):
    lines = []
    for line in lrc.splitlines():
        stamps = list(LINE.finditer(line))
        if stamps:
            phrase = tokens(WORD.sub("", line[stamps[-1].end():]))
            if phrase:
                lines.extend((milliseconds(stamp), tuple(phrase[:6])) for stamp in stamps)
    # Multiple lyric rows at the same time contribute a single vote.
    lines = list(dict.fromkeys(lines))
    if not lines:
        raise ValueError("The lyrics contain no timestamped lines.")
    stream = [(token, round(start * 1000)) for word, start in words for token in tokens(word)]
    positions = defaultdict(list)
    for index, (word, _) in enumerate(stream):
        positions[word].append(index)
    offsets = []
    for stamp, phrase in lines:
        starts = set()
        for word_index, word in enumerate(phrase):
            for position in positions[word]:
                starts.update(position - word_index + adjustment for adjustment in (-1, 0, 1))
        matches = []
        for start in sorted(starts):
            if start < 0 or start >= len(stream):
                continue
            score, aligned_start = phrase_similarity(phrase, stream, start)
            if score >= (1.0 if len(phrase) < 4 else 0.72):
                matches.append((score, aligned_start))
        # Retain one best start per nearby occurrence, including repeated choruses.
        accepted = []
        for score, start in sorted(matches, key=lambda item: (-item[0], item[1])):
            if all(abs(start - other) > 2 for other in accepted):
                accepted.append(start)
                offsets.append((stream[start][1] - stamp, stamp, stream[start][1], score))
    if not offsets:
        raise ValueError("No lyric phrases matched the recording. Check the lyrics and song version.")

    # Each lyric timestamp and each audio occurrence can vote only once per cluster.
    offsets.sort()
    deltas = [item[0] for item in offsets]
    clusters = []
    for left, delta in enumerate(deltas):
        right = bisect_right(deltas, delta + 1500)
        votes = []
        used_lines, used_audio = set(), set()
        for item in sorted(offsets[left:right], key=lambda item: -item[3]):
            if item[1] not in used_lines and item[2] not in used_audio:
                votes.append(item)
                used_lines.add(item[1])
                used_audio.add(item[2])
        clusters.append(votes)
    winning = max(clusters, key=lambda group: (len(group), sum(item[3] for item in group)))
    shift = round(median(item[0] for item in winning))
    competing = max((len(group) for group in clusters
                     if abs(median(item[0] for item in group) - shift) > 1500), default=0)
    candidate_lines = len({item[1] for item in offsets})
    support = len(winning) / candidate_lines
    times = [item[1] for item in winning]
    track_times = [stamp for stamp, _ in lines]
    coverage = (max(times) - min(times)) / max(1, max(track_times) - min(track_times))
    spread = max(item[0] for item in winning) - min(item[0] for item in winning)
    confidence = "low"
    if len(winning) >= 3 and support >= 0.6 and competing < len(winning) * 0.75:
        confidence = "medium"
        if len(winning) >= 5 and support >= 0.7 and coverage >= 0.4 and spread <= 1000:
            confidence = "high"

    def shifted(match):
        ms = max(0, milliseconds(match) + shift)
        minute, ms = divmod(ms, 60000)
        second, ms = divmod(ms, 1000)
        fraction = f"{ms:03d}" if ms % 10 else f"{ms // 10:02d}"
        return f"{match[0][0]}{minute:02d}:{second:02d}.{fraction}{match[0][-1]}"

    result = WORD.sub(shifted, LINE.sub(shifted, lrc))
    # Shift is measured against the written timestamps, so remove player offsets.
    old_offset = OFFSET.search(lrc)
    result = re.sub(r"(?i)\[offset:\s*[+-]?\d+\s*\]", "[offset:0]", result)
    reported_shift = shift + (int(old_offset[1]) if old_offset else 0)
    return AlignmentResult(result, reported_shift, len(winning), candidate_lines, confidence, spread)


def phrase_similarity(phrase, stream, start):
    scores = []
    sizes = (len(phrase),) if len(phrase) < 4 else (len(phrase) - 1, len(phrase), len(phrase) + 1)
    for size in sizes:
        window = tuple(word for word, _ in stream[start:start + size])
        if len(window) == size:
            matcher = SequenceMatcher(None, phrase, window, autojunk=False)
            score = matcher.ratio() - 0.12 * abs(size - len(phrase))
            first_match = matcher.get_matching_blocks()[0]
            # Skip preceding words from another line instead of using their time.
            aligned_start = start + max(0, first_match.b - first_match.a)
            scores.append((score, aligned_start))
    return max(scores, default=(0.0, start))


def align(lrc, words):
    """Retain the original three-value interface for existing callers."""
    result = estimate_alignment(lrc, words)
    return result.text, result.shift_ms, result.matched_lines
