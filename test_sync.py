import io
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from fastapi import HTTPException, UploadFile

from alignment import estimate_alignment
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


class AppTests(unittest.TestCase):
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
