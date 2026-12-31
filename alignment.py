"""Align lyric timestamps to a recording using transcribed words."""
import re
import unicodedata
from bisect import bisect_right
from collections import defaultdict
from dataclasses import dataclass
from difflib import SequenceMatcher
from statistics import median
from typing import NamedTuple

CLOCK = r"(\d+):([0-5]\d)(?:[.:](\d{1,3}))?"
LINE = re.compile(r"\[" + CLOCK + r"\]")
WORD = re.compile("<" + CLOCK + ">")
OFFSET = re.compile(r"(?im)^\s*\[offset:\s*([+-]?\d+)\s*\]\s*$")


class NoPhraseMatch(ValueError):
    """A valid timed LRC was available, but its phrases could not be aligned."""


class Vote(NamedTuple):
    delta: int
    stamp: int
    time: int
    score: float
    phrase: tuple
    onset: bool


def milliseconds(match):
    minutes, seconds, fraction = match.groups()
    return (int(minutes) * 60 + int(seconds)) * 1000 + int((fraction or "").ljust(3, "0"))


def tokens(text):
    text = unicodedata.normalize("NFKC", text).casefold()
    # Keep vowel signs and other combining marks attached to their base letters.
    cleaned = []
    for char in text:
        if char in ("’", "'", "\u200c", "\u200d"):
            continue
        if char.isalnum() or unicodedata.category(char).startswith("M"):
            cleaned.append(char)
        else:
            cleaned.append(" ")
    return "".join(cleaned).split()


@dataclass
class AlignmentResult:
    text: str
    shift_ms: int
    matched_lines: int
    candidate_lines: int
    confidence: str
    spread_ms: int
    coverage: float = 0
    unique_matches: int = 0
    section_shifts: tuple = ()
    close_phrases: frozenset = frozenset()
    timing_kind: str = "constant"
    line_matches: tuple = ()


def lyric_lines(lrc):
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
    return lines


def phrase_occurrences(phrase, stream, positions):
    """Find each occurrence once, even when a chorus has many timestamps."""
    size = len(phrase)
    if size < 4:
        # Short phrases require exact matches. Consecutive occurrences are valid.
        return [(1.0, start) for start in positions[phrase[0]]
                if tuple(word for word, _ in stream[start:start + size]) == phrase]

    # At the 0.72 threshold a 4–6 word window can miss at most one word.
    # One of the two rarest tokens must therefore match, within one position.
    anchors = sorted(enumerate(phrase), key=lambda pair: len(positions[pair[1]]))[:2]
    starts = set()
    for index, word in anchors:
        for position in positions[word]:
            expected = position - index
            starts.update((expected - 1, expected, expected + 1))
    matches = []
    distinct = set(phrase)
    for start in starts:
        if start < 0 or start > len(stream) - size + 1:
            continue
        # Even the largest window must contain all but one distinct token.
        window = stream[start:start + size + 1]
        if len(distinct.difference(word for word, _ in window)) > 1:
            continue
        score, aligned_start = phrase_similarity(phrase, stream, start)
        if score >= 0.72:
            matches.append((score, aligned_start))
    accepted = []
    nearby = set()
    for score, start in sorted(matches, key=lambda item: (-item[0], item[1])):
        if start not in nearby:
            accepted.append((score, start))
            nearby.update(range(start - 2, start + 3))
    return accepted


def estimate_alignment(lrc, words):
    return match_lines(lrc, lyric_lines(lrc), words)


def candidate_votes(lines, words):
    stream = [(token, round(start * 1000)) for word, start in words for token in tokens(word)]
    positions = defaultdict(list)
    for index, (word, _) in enumerate(stream):
        positions[word].append(index)
    occurrences = {}
    offsets = []
    for stamp, phrase in lines:
        if len(phrase) == 1:
            continue
        if phrase not in occurrences:
            occurrences[phrase] = phrase_occurrences(phrase, stream, positions)
        for score, start in occurrences[phrase]:
            time = stream[start][1]
            onset = stream[start][0] == phrase[0]
            offsets.append(Vote(time - stamp, stamp, time, score, phrase, onset))
    # A common filler word can outvote several much more specific phrases.
    if not offsets:
        for stamp, phrase in lines:
            if len(phrase) == 1:
                for index in positions[phrase[0]]:
                    time = stream[index][1]
                    offsets.append(Vote(time - stamp, stamp, time, 1.0, phrase, True))
    return offsets


def match_lines(lrc, lines, words):
    return match_votes(lrc, lines, candidate_votes(lines, words))


def section_shifts(votes, shift):
    """Find sustained timing changes in a full scan, ignoring isolated matches."""
    anchors = []
    used_lines, used_audio = set(), set()
    for vote in sorted(votes, key=lambda v: (-v.score, abs(v.delta - shift))):
        if not vote.onset or len(vote.phrase) < 3 or abs(vote.delta - shift) > 2000:
            continue
        if vote.stamp in used_lines or vote.time in used_audio:
            continue
        anchors.append(vote)
        used_lines.add(vote.stamp)
        used_audio.add(vote.time)

    # Require three distinct phrases in a local group and a clear time gap
    # between groups. This avoids mistaking normal word jitter for drift.
    groups = []
    for vote in sorted(anchors, key=lambda v: v.stamp):
        if not groups or vote.stamp - groups[-1][-1].stamp > 25000:
            groups.append([])
        groups[-1].append(vote)
    sections = []
    for group in groups:
        # Find the densest interval before taking the median. A single noisy
        # word should not pull the interval away from its other observations.
        ordered = sorted(group, key=lambda v: v.delta)
        deltas = [v.delta for v in ordered]
        left = max(range(len(ordered)), key=lambda i: bisect_right(deltas, deltas[i] + 800) - i)
        right = bisect_right(deltas, deltas[left] + 800)
        reliable = sorted(ordered[left:right], key=lambda v: v.stamp)
        if len(reliable) < 0.7 * len(group) or len({v.phrase for v in reliable}) < 3:
            continue
        start, end = reliable[0].stamp, reliable[-1].stamp
        if end - start >= 5000:
            sections.append((start, end, round(median(v.delta for v in reliable))))
    if len(sections) < 2 or sections[-1][0] - sections[0][0] < 45000:
        return ()
    shifts = [delta for _, _, delta in sections]
    return tuple(sections) if max(shifts) - min(shifts) >= 650 else ()


def sustained_change(direct, track_span):
    """Fit a ramp or a single cut, only with independent starts and little residual noise."""
    points = sorted((v.stamp, v.delta) for v in direct if len(v.phrase) >= 3 and v.score >= .8)
    if len(points) < 9 or len({v.phrase for v in direct if len(v.phrase) >= 3}) < 7:
        return (), "constant"
    start, end = points[0][0], points[-1][0]
    if end - start < max(60000, track_span * .55):
        return (), "constant"
    third = len(points) // 3
    first, last = points[:third], points[-third:]
    def center(group):
        return median(t for t, _ in group), median(d for _, d in group)
    t1, a = center(first)
    t2, b = center(last)
    if abs(b - a) < 400:
        return (), "constant"
    # For an edit between verses, require stable timing on both sides of the cut.
    left = [i for i, (_, d) in enumerate(points) if abs(d - a) < 180]
    right = [i for i, (_, d) in enumerate(points) if abs(d - b) < 180]
    if (abs(b - a) >= 650 and min(len(left), len(right)) >= 4
            and len(left) + len(right) >= .9 * len(points) and left[-1] < right[0]):
        before, after = points[left[-1]][0], points[right[0]][0]
        if after - before > 2 * abs(b - a):
            return ((start, before, round(a)), (after, end, round(b))), "sections"
    slope = (b - a) / (t2 - t1)
    if abs(slope) > .025 or abs(slope * (end - start)) < 600:
        return (), "constant"
    intercept = median(d - slope * (t - start) for t, d in points)
    errors = [abs(d - intercept - slope * (t - start)) for t, d in points]
    if median(errors) > 100 or sum(e <= 200 for e in errors) < .85 * len(points):
        return (), "constant"
    return ((start, start, round(intercept)),
            (end, end, round(intercept + slope * (end - start)))), "drift"


def local_shift(stamp, sections):
    """Keep the correction steady inside a section and blend across gaps."""
    previous_end, previous_shift = sections[0][1:]
    for start, end, delta in sections[1:]:
        if stamp <= previous_end:
            return previous_shift
        if stamp < start:
            fraction = (stamp - previous_end) / (start - previous_end)
            return round(previous_shift + fraction * (delta - previous_shift))
        previous_end, previous_shift = end, delta
    return previous_shift


def match_votes(lrc, lines, offsets, sampled=False):
    if not offsets:
        raise NoPhraseMatch("No lyric phrases matched the recording. The original timed lyrics are available.")
    offsets.sort()
    deltas = [vote.delta for vote in offsets]
    clusters = []
    winning = []
    best_rank = (0, 0)
    # An outlier near a good cluster shouldn't stretch the quick estimate.
    # It still counts against the fraction of lines supporting that cluster.
    tolerance = 450 if sampled else 1500
    for left, delta in enumerate(deltas):
        if left and delta == deltas[left - 1]:
            continue
        right = bisect_right(deltas, delta + tolerance)
        votes = []
        used_lines, used_audio = set(), set()
        # Each lyric timestamp and audio occurrence can vote once per cluster.
        for vote in sorted(offsets[left:right], key=lambda vote: -vote.score):
            if vote.stamp not in used_lines and vote.time not in used_audio:
                votes.append(vote)
                used_lines.add(vote.stamp)
                used_audio.add(vote.time)
        rank = (len(votes), sum(vote.score for vote in votes))
        if rank > best_rank:
            best_rank = rank
            winning = votes
        clusters.append((len(votes), median(vote.delta for vote in votes)))
    direct = [v for v in winning if v.onset]
    # Missing opening words can confirm a match but move its onset too late.
    timing = direct if len({v.phrase for v in direct}) >= 3 else winning
    shift = round(median(vote.delta for vote in timing))
    competing = max((count for count, center in clusters if abs(center - shift) > tolerance), default=0)
    candidate_lines = len({vote.stamp for vote in offsets})
    support = len(winning) / candidate_lines
    times = [vote.stamp for vote in winning]
    track_times = [stamp for stamp, _ in lines]
    coverage = (max(times) - min(times)) / max(1, max(track_times) - min(track_times))
    spread = max(vote.delta for vote in winning) - min(vote.delta for vote in winning)
    onsets = sum(vote.onset for vote in winning)
    single_words_only = len(winning[0].phrase) == 1
    confidence = "low"
    distinct_starts = {v.phrase for v in direct if len(v.phrase) >= 3}
    if (not single_words_only and len(winning) >= 3 and support >= 0.6
            and len({v.phrase for v in winning}) >= 3 and competing < len(winning) * 0.75):
        confidence = "medium"
        if (len(winning) >= 5 and onsets >= 3 and len(distinct_starts) >= 4 and support >= 0.7
                and coverage >= 0.4 and spread <= 1000):
            confidence = "high"

    sections = ()
    kind = "constant"
    if not sampled and competing < len(winning) * 0.75 and spread >= 650:
        sections = section_shifts(offsets, shift)
        if sections:
            kind = "sections"
        else:
            sections, kind = sustained_change(direct, max(track_times) - min(track_times))
        if sections:
            confidence = "low"

    def corrected_time(stamp):
        delta = local_shift(stamp, sections) if sections else shift
        return max(0, stamp + delta)

    def shifted(match):
        ms = corrected_time(milliseconds(match))
        minute, ms = divmod(ms, 60000)
        second, ms = divmod(ms, 1000)
        fraction = f"{ms:03d}" if ms % 10 else f"{ms // 10:02d}"
        return f"{match[0][0]}{minute:02d}:{second:02d}.{fraction}{match[0][-1]}"

    result = WORD.sub(shifted, LINE.sub(shifted, lrc))
    # Shift is measured against the written timestamps, so remove player offsets.
    old_offset = OFFSET.search(lrc)
    result = re.sub(r"(?i)\[offset:\s*[+-]?\d+\s*\]", "[offset:0]", result)
    reported_shift = shift + (int(old_offset[1]) if old_offset else 0)
    # A repeated chorus alone gives weak evidence for stopping transcription.
    unique_matches = {v.phrase for v in winning if len(v.phrase) >= 3}
    if sampled:
        # Allow a missed first word only when independent, clear onsets agree.
        midpoint = (min(track_times) + max(track_times)) / 2
        early = [v for v in winning if v.stamp < midpoint]
        late = [v for v in winning if v.stamp >= midpoint]
        if (len({v.phrase for v in winning if v.onset}) < 4
                or any(len({v.phrase for v in side}) < 2 or not any(v.onset for v in side)
                       for side in (early, late))):
            confidence = "low"
    # Count direct starts close to the applied shift once per distinct phrase.
    # Use the raw shift here, before accounting for the player's offset tag.
    close_phrases = frozenset(v.phrase for v in direct
                              if len(v.phrase) >= 3 and abs(v.delta - shift) <= 450)
    matches = tuple(sorted((corrected_time(v.stamp), v.onset) for v in winning))
    return AlignmentResult(result, reported_shift, len(winning), candidate_lines, confidence,
                           spread, coverage, len(unique_matches), sections, close_phrases, kind, matches)


def phrase_similarity(phrase, stream, start):
    if tuple(word for word, _ in stream[start:start + len(phrase)]) == phrase:
        return 1.0, start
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
            # If Whisper missed the opening word, the previous line's last word
            # can look like a substitution. Never bridge a long pause for it.
            if (first_match.a == first_match.b == 1
                    and stream[start + 1][1] - stream[start][1] > 1500):
                aligned_start = start + 1
            scores.append((score, aligned_start))
    return max(scores, default=(0.0, start))


def align(lrc, words):
    """Retain the original three-value interface for existing callers."""
    result = estimate_alignment(lrc, words)
    return result.text, result.shift_ms, result.matched_lines
