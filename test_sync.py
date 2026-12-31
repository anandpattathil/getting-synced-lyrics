import io
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from fastapi import HTTPException, UploadFile

from alignment import estimate_alignment, tokens
import main
from mobile import main as mobile


PHRASES = [
    "Turn the bright lights on tonight",
    "Birds are flying over our home",
    "Watch the rain fall near me",
    "Walk beside the quiet river now",
    "Keep the window open for tomorrow",
    "Find another place to rest awhile",
]
TIMES = [5, 15, 25, 35, 45, 55]


def lyrics():
    return "\n".join(f"[00:{time:02d}.00]{phrase}" for time, phrase in zip(TIMES, PHRASES))


def transcript(shifts, omit_word=False):
    return [(word, time + shift + index * 0.2)
            for time, phrase, shift in zip(TIMES, PHRASES, shifts)
            for index, word in enumerate(phrase.split())
            if not (omit_word and index == 3)]


def finish(coroutine):
    # Test async callbacks whose external IO is replaced by immediate test doubles.
    try:
        coroutine.send(None)
    except StopIteration as result:
        return result.value
    raise AssertionError("Unexpected asynchronous IO in a mocked callback")


class MatchingTests(unittest.TestCase):
    def test_repeated_hook_alone_is_never_high_confidence(self):
        stamps = [2, 13, 31, 54, 78]
        rows = [f"[{i*3//60:02}:{i*3%60:02}.00]" +
                ("test common marker phrase" if i in stamps else f"other line number {i}") for i in range(80)]
        words = [(w, i*3 + 0.4 + j*0.1) for i in stamps
                 for j, w in enumerate("test common marker phrase".split())]
        result = estimate_alignment("\n".join(rows), words)
        self.assertEqual(result.matched_lines, 5)
        self.assertNotEqual(result.confidence, "high")

    def test_consistent_drift_adjusts_line_and_word_clocks_but_jitter_does_not(self):
        rows = [f"[{i//6:02}:{i%6*10:02}.00]<{i//6:02}:{i%6*10:02}.00>row{i} text sample{i}"
                for i in range(13)]
        for drift in (True, False):
            words = [(w, i*10 + (0.2 + i*0.1 if drift else 0.2 + (i%2)*1.2) + j*0.1)
                     for i in range(13) for j, w in enumerate(f"row{i} text sample{i}".split())]
            result = estimate_alignment("\n".join(rows), words)
            self.assertEqual(result.timing_kind, "drift" if drift else "constant")
            if drift:
                self.assertIn("[01:00.80]<01:00.80>", result.text)
                self.assertIn("[02:01.40]<02:01.40>", result.text)
                self.assertEqual(result.confidence, "low")

    def test_separate_sections_correct_sustained_timing_changes(self):
        rows = [f"[{minute:02d}:{i * 5:02d}.00]section{minute} row{i} marker{minute}{i} three distinct words"
                for minute in (0, 1) for i in range(4)]
        words = [(word, minute * 60 + i * 5 + delay + j * 0.2)
                 for minute, delay in [(0, 1.2), (1, 0.1)] for i in range(4)
                 for j, word in enumerate(rows[minute * 4 + i].split("]")[1].split())]
        source = "\n".join(rows[:4] + ["[00:37.50]<00:37.50>middle"] + rows[4:])
        result = estimate_alignment(source, words)
        self.assertEqual(len(result.section_shifts), 2)
        self.assertEqual(result.confidence, "low")
        self.assertIn("[00:01.20]", result.text)
        self.assertIn("[00:38.15]<00:38.15>", result.text)
        self.assertIn("[01:00.10]", result.text)

    def test_missing_onsets_do_not_move_clear_phrases_later(self):
        words = [item for i, item in enumerate(transcript([2] * 6)) if i < 18 or i % 6]
        result = estimate_alignment(lyrics(), words)
        self.assertEqual(result.shift_ms, 2000)
        self.assertFalse(result.section_shifts)

    def test_missing_opening_words_do_not_pull_times_back_across_a_pause(self):
        words = [item for index, item in enumerate(transcript([2] * 6)) if index % 6]
        result = estimate_alignment(lyrics(), words)
        self.assertEqual(result.shift_ms, 2200)
        self.assertNotEqual(result.confidence, "high")

    def test_single_words_keep_adjacent_occurrences_but_stay_tentative(self):
        source = "\n".join(f"[00:{time:02d}.00]ok" for time in TIMES)
        result = estimate_alignment(source, [("ok", time + 1) for time in TIMES])
        self.assertEqual(result.shift_ms, 1000)
        self.assertEqual(result.matched_lines, 6)
        self.assertEqual(result.confidence, "low")

    def test_filler_words_do_not_outvote_matching_phrases(self):
        source = lyrics() + "\n" + "\n".join(f"[00:{time:02d}.00]oh" for time in TIMES)
        words = transcript([2] * 3) + [("oh", time + 5) for time in TIMES]
        result = estimate_alignment(source, sorted(words, key=lambda item: item[1]))
        self.assertEqual(result.shift_ms, 2000)
        self.assertEqual(result.matched_lines, 3)

    def test_vowel_marks_remain_part_of_the_word(self):
        self.assertEqual(tokens("മഴ, കാറ്റ്"), ["മഴ", "കാറ്റ്"])
        self.assertNotEqual(tokens("कल"), tokens("काल"))

    def test_rare_word_can_be_missing_or_follow_an_insertion(self):
        for replacement in ([], ["extra", "bright"]):
            words = [(part, time) for word, time in transcript([2])
                     for part in (replacement if word == "bright" else [word])]
            self.assertEqual(estimate_alignment(lyrics(), words).shift_ms, 2000)

    def test_exact_positive_negative_and_zero_offsets(self):
        for shift in (-2, 0, 2):
            result = estimate_alignment(lyrics(), transcript([shift] * 6))
            self.assertEqual(result.shift_ms, shift * 1000)
            self.assertEqual(result.matched_lines, 6)
            self.assertEqual(result.confidence, "high")

    def test_one_missing_word_per_phrase(self):
        result = estimate_alignment(lyrics(), transcript([2] * 6, omit_word=True))
        self.assertEqual(result.shift_ms, 2000)
        self.assertEqual(result.matched_lines, 6)

    def test_one_substituted_word_per_phrase(self):
        words = [("mistaken" if index % 6 == 3 else word, time)
                 for index, (word, time) in enumerate(transcript([2] * 6))]
        result = estimate_alignment(lyrics(), words)
        self.assertEqual(result.shift_ms, 2000)
        self.assertEqual(result.matched_lines, 6)

    def test_repeated_phrases_vote_once_per_lyric_time(self):
        source = "\n".join(f"[00:{time:02d}.00]{PHRASES[0]}" for time in TIMES)
        words = [(word, time + 2 + index * 0.2)
                 for time in TIMES for index, word in enumerate(PHRASES[0].split())]
        result = estimate_alignment(source, words)
        self.assertEqual(result.shift_ms, 2000)
        self.assertEqual(result.matched_lines, 6)
        # Nearby repeated verses produce competing offsets and reduce confidence.
        self.assertEqual(result.confidence, "low")

    def test_strongest_cluster_wins_despite_outliers(self):
        result = estimate_alignment(lyrics(), transcript([2, 2.1, 1.9, 8.5, -4, -12]))
        self.assertAlmostEqual(result.shift_ms, 2000, delta=200)
        self.assertEqual(result.matched_lines, 3)
        self.assertEqual(result.confidence, "low")

    def test_equal_competing_offsets_are_tentative(self):
        result = estimate_alignment(lyrics(), transcript([2, 2, 2, 8, 8, 8]))
        self.assertEqual(result.confidence, "low")

    def test_one_matching_line_returns_tentative_estimate(self):
        result = estimate_alignment(lyrics(), transcript([2]))
        self.assertEqual(result.confidence, "low")
        self.assertEqual(result.matched_lines, 1)

    def test_no_matching_words_still_errors(self):
        with self.assertRaisesRegex(ValueError, "No lyric phrases matched"):
            estimate_alignment(lyrics(), [("unrelated", 1)])

    def test_metadata_and_word_timestamps_are_preserved(self):
        source = "[ar:Example]\n[offset:500]\n[00:05.00]<00:05.00>Turn the bright lights on tonight"
        result = estimate_alignment(source, transcript([2]))
        self.assertIn("[ar:Example]", result.text)
        self.assertIn("[offset:0]", result.text)
        self.assertIn("[00:07.00]<00:07.00>", result.text)
        self.assertEqual(result.shift_ms, 2500)


class ApiTests(unittest.TestCase):
    def test_language_hint_and_auto_detect(self):
        self.assertEqual(main.lyric_language([(1, ("മലയാളം" * 30,))]), "ml")
        self.assertIsNone(main.lyric_language(main.lyric_lines(lyrics())))
        for hint,expected in (("mixed",None),("es","es")):
            with patch.object(main,"transcribe",return_value=(transcript([1]*6),None)) as scan:
                main.sync_recording(None,None,lyrics(),main.lyric_lines(lyrics()),False,hint)
                self.assertEqual(scan.call_args.kwargs["language"], expected)

    def test_direct_and_partial_matches_are_distinct_in_editor(self):
        words = transcript([0.4] * 6)
        words[0] = ("mistaken", words[0][1])
        with patch.object(main, "get_model"), patch.object(main, "transcribe", return_value=(words, None)):
            result = main.align_lyrics(UploadFile(filename="a", file=io.BytesIO()), "",
                                       UploadFile(file=io.BytesIO(lyrics().encode())), True)
        self.assertEqual(result.headers["X-Line-Count"], "6")
        self.assertEqual(result.headers["X-Direct-Starts"], "5")
        self.assertIn("5400p", result.headers["X-Line-Matches"])
        self.assertIn("15400d", result.headers["X-Line-Matches"])

    def test_uneven_timing_rechecks_shared_phrases_without_another_scan(self):
        query = "Daylight (Home Again) [The Official 2020 Cup (TM) Song] (feat. Guest) Singer/Guest"
        # A single shift cannot correct alternating early and late timestamps.
        uneven = "\n".join(f"[00:{time + i % 2:02}.{'20' if i % 2 else '00'}]{phrase}"
                           for i, (time, phrase) in enumerate(zip(TIMES, PHRASES)))
        original = {"duration": 60, "syncedLyrics": uneven}
        alternative = {"duration": 61, "syncedLyrics": lyrics()}
        with patch.object(main, "recording_duration", return_value=60), \
                patch.object(main, "get_model"), \
                patch.object(main, "transcribe", return_value=(transcript([2] * 6), None)) as scan, \
                patch.object(main, "catalog_search", side_effect=[[original], [alternative]]) as search:
            audio = UploadFile(filename="track.mp3", file=io.BytesIO())
            result = main.align_lyrics(audio, query, None, True, True)
            self.assertEqual(result.headers["X-Timing-Shift-Ms"], "2000")
            self.assertEqual(result.headers["X-Duration-Difference-Seconds"], "1.00")
            self.assertEqual(result.body.decode(), estimate_alignment(lyrics(), transcript([2] * 6)).text)
            self.assertEqual([call.args[0] for call in search.call_args_list],
                             [{"q": query}, {"q": "Daylight (Home Again) Singer Guest"}])
            scan.assert_called_once()

    def test_alternate_catalog_timing_is_optional_and_must_be_better(self):
        query = "Daylight [Official Music Video] Singer"
        words = transcript([2, 3.2] * 3)
        original = {"duration": 60, "syncedLyrics": lyrics()}
        exact = "\n".join(f"[00:{time + i % 2:02}.{'20' if i % 2 else '00'}]{phrase}"
                          for i, (time, phrase) in enumerate(zip(TIMES, PHRASES)))
        for other in ([], HTTPException(502), [{"duration": 60, "syncedLyrics": "[00:01.00]"}],
                      [{"duration": 60, "syncedLyrics": lyrics() + "\n[ar:Equal]"}],
                      [{"duration": 66, "syncedLyrics": exact}],
                      [{"duration": 60, "syncedLyrics": "\n".join(exact.splitlines()[:3])}]):
            with self.subTest(other=other), patch.object(main, "recording_duration", return_value=60), \
                    patch.object(main, "get_model"), patch.object(main, "transcribe", return_value=(words, None)), \
                    patch.object(main, "catalog_search", side_effect=[[original], other]) as search:
                audio = UploadFile(filename="track.mp3", file=io.BytesIO())
                result = main.align_lyrics(audio, query, None, True, False)
                self.assertEqual(search.call_count, 2)
                self.assertEqual(result.body.decode(), estimate_alignment(lyrics(), words).text)

    def test_no_extra_search_for_good_timing_simple_titles_or_supplied_lrc(self):
        tagged = "Daylight [Official Audio] Singer"
        for title, shifts, supplied in [(tagged, [2] * 6, False), ("Daylight (Live) Singer", [2, 3.2] * 3, False),
                                        (tagged, [2, 3.2] * 3, True)]:
            with self.subTest(title=title), patch.object(main, "recording_duration", return_value=60), \
                    patch.object(main, "get_model"), \
                    patch.object(main, "transcribe", return_value=(transcript(shifts), None)), \
                    patch.object(main, "catalog_search", return_value=[{"duration": 60, "syncedLyrics": lyrics()}]) as search:
                audio = UploadFile(filename="track.mp3", file=io.BytesIO())
                lrc = UploadFile(filename="track.lrc", file=io.BytesIO(lyrics().encode())) if supplied else None
                main.align_lyrics(audio, title, lrc, True, False)
                self.assertEqual(search.call_count, 0 if supplied else 1)

    def test_unmatched_recording_keeps_timed_text_only_with_opt_in(self):
        source = "[offset:125]\n" + lyrics()
        with patch.object(main, "recording_duration", return_value=60), \
                patch.object(main, "lookup", return_value=(source, 0.5)) as lookup, \
                patch.object(main, "get_model"), \
                patch.object(main, "transcribe", return_value=([("unrelated", 1)], None)):
            audio = UploadFile(filename="song.mp3", file=io.BytesIO())
            response = main.align_lyrics(audio, "Sample Example", None, True, True)
            lookup.assert_called_once()
            self.assertEqual(response.body, source.encode())
            self.assertEqual(response.headers["X-Sync-Mode"], "original")
            self.assertEqual(response.headers["X-Matched-Lines"], "0")
            self.assertEqual(response.headers["X-Timing-Shift-Ms"], "0")
            self.assertIn(".original.lrc", response.headers["Content-Disposition"])
            with self.assertRaises(HTTPException) as error:
                main.align_lyrics(audio, "Sample Example", None, False, False)
            self.assertEqual(error.exception.status_code, 422)

    def test_one_match_cannot_shift_eighty_lines(self):
        source = lyrics() + "".join(f"\n[01:{i // 10:02}.{i % 10}0]other phrase {i}" for i in range(74))
        with patch.object(main, "get_model"), \
                patch.object(main, "transcribe", return_value=(transcript([2]), None)):
            audio = UploadFile(filename="song.mp3", file=io.BytesIO())
            uploaded = UploadFile(filename="song.lrc", file=io.BytesIO(source.encode()))
            response = main.align_lyrics(audio, "", uploaded, True, False)
            self.assertEqual(response.body, source.encode())
            self.assertEqual(response.headers["X-Sync-Mode"], "original")
            self.assertEqual(response.headers["X-Matched-Lines"], "1")
            self.assertEqual(response.headers["X-Candidate-Lines"], "80")

    def test_search_relaxes_only_after_a_miss(self):
        original = Mock()
        original.json.return_value = [{"syncedLyrics": None}]
        match = Mock()
        match.json.return_value = [{"syncedLyrics": lyrics()}]
        with patch.object(main.requests, "get", side_effect=[original, match]) as get:
            self.assertEqual(main.lookup("Way To You by MAAPS")[0], lyrics())
            self.assertEqual(get.call_args.kwargs["params"], {"track_name": "Way To You", "artist_name": "MAAPS"})
        with patch.object(main.requests, "get", return_value=match) as get:
            main.lookup("Stand By Me")
            get.assert_called_once()
        self.assertEqual(list(main.search_queries("Song (Official Audio) Example.mp3"))[-1],
                         {"q": "Song Example"})
        with self.assertLogs(main.logger, level="ERROR"), \
                patch.object(main.requests, "get", side_effect=main.requests.Timeout) as get, \
                self.assertRaises(HTTPException) as error:
            main.lookup("Song by Example")
        self.assertEqual(error.exception.status_code, 502)
        get.assert_called_once()

    def test_invalid_lrc_fails_before_loading_whisper(self):
        audio = UploadFile(filename="song.mp3", file=io.BytesIO())
        source = UploadFile(filename="song.lrc", file=io.BytesIO(b"no timestamps"))
        with patch.object(main, "speech_model") as load, self.assertRaises(HTTPException) as error:
            main.align_lyrics(audio, "", source, True)
        self.assertEqual(error.exception.status_code, 422)
        load.assert_not_called()

    def test_quick_sync_checks_two_sections_and_reuses_them_on_fallback(self):
        rows = [f"item{i} marker number index{i}" for i in range(18)]
        source = "\n".join(f"[{i // 6:02}:{i % 6 * 10:02}.00]{row}" for i, row in enumerate(rows))
        for quick, noisy, expected in [(True, False, "quick"), (False, False, "full"),
                                       (True, True, "full")]:
            with self.subTest(quick=quick, noisy=noisy):
                spans = []

                def transcribe(samples, **kwargs):
                    if not quick:
                        samples = range(180 * main.SAMPLE_RATE)
                    begin = samples.start / main.SAMPLE_RATE
                    end = samples.stop / main.SAMPLE_RATE
                    spans.append((begin, end))
                    words = []
                    for i, row in enumerate(rows):
                        start = 10 * i + (1.8 if noisy and i % 2 else 1)
                        if begin <= start < end:
                            words.extend(SimpleNamespace(word=word, start=start - begin + j * 0.2)
                                         for j, word in enumerate(row.split()))
                    return [SimpleNamespace(words=words)], SimpleNamespace(language="en", language_probability=0.9)

                model = Mock()
                model.transcribe.side_effect = transcribe
                audio = UploadFile(filename="song.mp3", file=io.BytesIO())
                lrc = UploadFile(filename="song.lrc", file=io.BytesIO(source.encode()))
                with patch.object(main, "speech_model", return_value=model), \
                        patch.object(main, "decode_recording", return_value=range(180 * main.SAMPLE_RATE)):
                    response = main.align_lyrics(audio, "", lrc, True, quick)
                self.assertEqual(response.headers["X-Sync-Mode"], expected)
                if quick:
                    self.assertEqual(spans[:2], [(0, 30), (150, 180)])
                self.assertEqual(sum(end - start for start, end in spans), 60 if expected == "quick" else 180)
                self.assertEqual(response.headers["X-Timing-Shift-Ms"], "1400" if noisy else "1000")

    def test_quick_sync_rejects_a_strong_match_from_just_one_section(self):
        lines = main.lyric_lines(lyrics())
        votes = main.candidate_votes(lines, transcript([2] * 6))
        self.assertIsNone(main.sampled_result(lyrics(), lines, [votes, []]))

    def test_extra_window_favors_the_half_with_fewer_reliable_anchors(self):
        lines = main.lyric_lines(lyrics())
        votes = main.candidate_votes(lines, transcript([2] * 6))
        starts = [0, 150, 30, 120]
        self.assertEqual(main.extra_window(starts, [votes, votes[:1]], 180), 120)
        self.assertEqual(main.extra_window(starts, [votes[:2], votes], 180), 30)

    def test_third_window_resolves_incomplete_evidence(self):
        source = "\n".join(f"[{i // 6:02}:{10 * (i % 6):02}.00]row{i} marker number index{i}"
                           for i in range(18))
        calls = []

        def recognize(model, samples, offset, language):
            calls.append(offset)
            words = []
            for start in (0, 10):
                i = (start + offset) // 10
                row = f"row{i} marker number index{i}"
                words.extend((word, start + offset + 2 + j * 0.1) for j, word in enumerate(row.split()))
            return words, SimpleNamespace(language="en", language_probability=0.9)

        with patch.object(main, "transcribe", side_effect=recognize), \
                patch.object(main, "decode_recording", return_value=range(180 * main.SAMPLE_RATE)):
            result, words = main.sync_recording(None, None, source, main.lyric_lines(source), True)
        self.assertIsNone(words)
        self.assertEqual(result.shift_ms, 2000)
        self.assertEqual(len(set(calls)), 3)

    def test_one_missed_onset_can_be_corroborated_by_both_sections(self):
        words = transcript([2] * 5)
        lines = main.lyric_lines(lyrics())

        def estimate():
            groups = [main.candidate_votes(lines, part) for part in (words[:18], words[18:])]
            return main.sampled_result(lyrics(), lines, groups)

        words[18] = ("mistaken", words[18][1])
        result = estimate()
        self.assertEqual(result.shift_ms, 2000)
        words[24] = ("mistaken", words[24][1])
        self.assertIsNone(estimate())

    def test_sparse_or_repeated_lyrics_skip_sampling(self):
        self.assertIsNone(main.sample_starts([(i * 10000, ("same", "opening", "phrase")) for i in range(20)]))
        self.assertIsNone(main.sample_starts(main.lyric_lines(lyrics())))

    def test_close_durations_prefer_the_requested_artist(self):
        response = Mock()
        response.json.return_value = [
            {"duration": 180, "artistName": "Other", "trackName": "Sample", "syncedLyrics": lyrics()},
            {"duration": 181, "artistName": "Example", "trackName": "Sample",
             "syncedLyrics": lyrics() + "\n[ar:Example]"},
        ]
        with patch.object(main.requests, "get", return_value=response):
            source, difference = main.lookup("Sample Example", 180)
        self.assertIn("[ar:Example]", source)
        self.assertEqual(difference, 1)

    def test_lrclib_prefers_closest_duration(self):
        response = Mock()
        response.json.return_value = [
            {"duration": 200, "syncedLyrics": lyrics()},
            {"duration": 300, "syncedLyrics": lyrics() + "\n[ar:Closer]"},
            {"duration": 301, "syncedLyrics": None},
        ]
        with patch.object(main.requests, "get", return_value=response) as get:
            source, difference = main.lookup("Song artist", 301)
        self.assertIn("Closer", source)
        self.assertEqual(difference, 1)
        self.assertEqual(get.call_args.args[0], "https://lrclib.net/api/search")

    def test_duration_mismatch_downgrades_an_otherwise_strong_result(self):
        words = transcript([2] * 6)
        segment = SimpleNamespace(end=60, words=[SimpleNamespace(word=w, start=t) for w, t in words])
        model = Mock()
        model.transcribe.return_value = (iter([segment]), SimpleNamespace(duration=60))
        with patch.object(main, "speech_model", return_value=model), \
                patch.object(main, "recording_duration", return_value=60), \
                patch.object(main, "lookup", return_value=(lyrics(), 10)) as lookup:
            response = main.align_lyrics(UploadFile(filename="song.mp3", file=io.BytesIO()),
                                         "Example", None, True)
        lookup.assert_called_once_with("Example", 60)
        self.assertEqual(response.headers["X-Alignment-Confidence"], "low")
        self.assertEqual(response.headers["X-Duration-Difference-Seconds"], "10.00")

    def test_tentative_result_requires_opt_in(self):
        words = transcript([2])
        segment = SimpleNamespace(end=10, words=[SimpleNamespace(word=w, start=t) for w, t in words])
        model = Mock()
        model.transcribe.side_effect = lambda *args, **kwargs: (iter([segment]), SimpleNamespace(duration=60))
        for allow in (False, True):
            audio = UploadFile(filename="song.mp3", file=io.BytesIO(b"test"))
            source = UploadFile(filename="song.lrc", file=io.BytesIO(lyrics().encode()))
            with patch.object(main, "speech_model", return_value=model):
                if allow:
                    response = main.align_lyrics(audio, "", source, True)
                    self.assertEqual(response.headers["X-Alignment-Confidence"], "low")
                    self.assertEqual(response.headers["X-Matched-Lines"], "1")
                else:
                    with self.assertRaises(HTTPException) as error:
                        main.align_lyrics(audio, "", source, False)
                    self.assertEqual(error.exception.status_code, 409)


def find_control(control, key):
    if getattr(control, "key", None) == key:
        return control
    children = [*getattr(control, "controls", [])]
    content = getattr(control, "content", None)
    if isinstance(content, mobile.ft.Control):
        children.append(content)
    for child in children:
        match = find_control(child, key)
        if match is not None:
            return match
    return None


class AppTests(unittest.IsolatedAsyncioTestCase):
    async def test_original_timing_is_labeled_and_savable(self):
        page = SimpleNamespace(services=[], update=Mock(), add=Mock())
        response = Mock(content=lyrics().encode(), headers={"X-Sync-Mode": "original",
                        "X-Timing-Shift-Ms": "0", "X-Alignment-Confidence": "low"})
        with patch.object(mobile.ft.FilePicker, "pick_files",
                          return_value=[SimpleNamespace(name="sample.mp3", bytes=b"audio")]), \
                patch.object(mobile.ft.FilePicker, "save_file", return_value=None) as save, \
                patch.object(mobile.requests, "post", return_value=response):
            mobile.main(page)
            root = page.add.call_args.args[0]
            find_control(root, "song_query").value = "Sample"
            await find_control(root, "choose_audio").on_click(None)
            await find_control(root, "submit").on_click(None)
            self.assertEqual(find_control(root, "result_title").value, "Original timing kept")
            await find_control(root, "save_result").on_click(None)
            save.assert_awaited_once_with(file_name="sample.original.lrc", src_bytes=response.content)

    async def test_cancelled_search_save_can_be_retried_without_another_search(self):
        page = SimpleNamespace(services=[], update=Mock(), add=Mock())
        response = Mock(content=b"timed text")
        with patch.object(mobile.ft.FilePicker, "save_file", side_effect=[None, "track.lrc"]) as save, \
                patch.object(mobile.requests, "get", return_value=response) as search:
            mobile.main(page)
            root = page.add.call_args.args[0]
            find_control(root, "song_query").value = "track"
            await find_control(root, "submit").on_click(None)
            save_button = find_control(root, "save_result")
            self.assertTrue(save_button.visible)
            await save_button.on_click(None)
            self.assertFalse(save_button.visible)
            self.assertEqual(save.call_args.kwargs, {"file_name": "track.lrc", "src_bytes": b"timed text"})
            search.assert_called_once()

    async def test_local_lrc_overrides_search_and_quick_sync_can_be_disabled(self):
        page = SimpleNamespace(services=[], update=Mock(), add=Mock())
        response = Mock(content=b"corrected", headers={"X-Alignment-Confidence": "high",
                                                       "X-Timing-Shift-Ms": "1"})
        files = [[SimpleNamespace(name="track.mp3", bytes=b"audio")],
                 [SimpleNamespace(name="track.lrc", bytes=b"timed text")]]
        with patch.object(mobile.ft.FilePicker, "pick_files", side_effect=files), \
                patch.object(mobile.ft.FilePicker, "save_file", return_value=None) as save, \
                patch.object(mobile.requests, "post", return_value=response) as post:
            mobile.main(page)
            root = page.add.call_args.args[0]
            song = find_control(root, "song_query")
            song.value = "old query"
            await find_control(root, "choose_audio").on_click(None)
            await find_control(root, "choose_lrc").on_click(None)
            self.assertFalse(song.visible)
            quick = find_control(root, "quick")
            self.assertTrue(quick.value)
            quick.value = False
            await find_control(root, "submit").on_click(None)
            self.assertEqual(post.call_args.kwargs["data"]["query"], "")
            self.assertEqual(post.call_args.kwargs["data"]["quick"], "false")
            self.assertIn("0.001 s later", find_control(root, "result_title").value)
            save.assert_awaited_once()
            find_control(root, "remove_lrc").on_click(None)
            self.assertTrue(song.visible)
            self.assertEqual(song.value, "old query")
            self.assertFalse(find_control(root, "save_result").visible)

    def test_upload_timeout_allows_retry_and_tentative_save_requires_click(self):
        picker = Mock()
        async def pick_files(**kwargs):
            return [SimpleNamespace(name="song.mp3", bytes=b"audio")]
        async def save_file(**kwargs):
            picker.saved = kwargs
            return "/Download/song.lrc"
        async def immediate(function, *args, **kwargs):
            self.assertTrue(progress_card.visible)
            self.assertIsNone(progress_bar.value)
            self.assertTrue(submit.disabled)
            return function(*args, **kwargs)
        timer = Mock()

        def start_timer(coroutine):
            coroutine.close()
            return timer

        picker.pick_files = pick_files
        picker.save_file = save_file
        picker.saved = None
        page = SimpleNamespace(services=[], update=Mock(), add=Mock())
        response = Mock(headers={"X-Timing-Shift-Ms": "2000", "X-Matched-Lines": "2",
                                 "X-Candidate-Lines": "5", "X-Alignment-Confidence": "low"},
                        content=b"corrected lyrics")
        upload_timeout = mobile.requests.ConnectionError(
            "Connection aborted.", TimeoutError("The write operation timed out")
        )
        with patch.object(mobile.ft, "FilePicker", return_value=picker), \
                patch.object(mobile.requests, "post", side_effect=[upload_timeout, response]) as post, \
                patch.object(mobile.asyncio, "create_task", side_effect=start_timer), \
                patch.object(mobile.asyncio, "to_thread", immediate):
            mobile.main(page)
            root = page.add.call_args.args[0]
            progress_card = find_control(root, "progress_card")
            progress_bar = find_control(root, "sync_progress")
            submit = find_control(root, "submit")
            save = find_control(root, "save_result")
            find_control(root, "song_query").value = "Example song"
            finish(find_control(root, "choose_audio").on_click(None))
            self.assertFalse(progress_card.visible)
            finish(submit.on_click(None))
            self.assertIn("MP3 upload timed out", find_control(root, "status").value)
            self.assertFalse(progress_card.visible)
            self.assertFalse(submit.disabled)
            self.assertFalse(save.visible)
            self.assertGreater(post.call_args.kwargs["timeout"][0], 10)
            timer.cancel.assert_called_once()
            timer.reset_mock()
            finish(submit.on_click(None))
            self.assertFalse(progress_card.visible)
            self.assertFalse(submit.disabled)
            timer.cancel.assert_called_once()
            self.assertIsNone(picker.saved)
            self.assertTrue(save.visible)
            self.assertIn("2 of 5", find_control(root, "result_detail").value)
            finish(save.on_click(None))
            self.assertEqual(picker.saved["src_bytes"], b"corrected lyrics")
            self.assertFalse(save.visible)


if __name__ == "__main__":
    unittest.main()
