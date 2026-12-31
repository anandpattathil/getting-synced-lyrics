# SyncYoLyrics

## Android 1.5 · Timing studio

Choose audio, then **Open LRC → Open offline editor** to work without uploading. An LRC also works on its own for manual adjustment. You can select MP3 (including .mp3.mpeg), M4A, FLAC, WAV, Ogg, Opus or AAC files. Local playback depends on the phone's decoder. The app can use tags or suggest a search from the filename.

**Compare versions** shows up to five timed LRCLIB entries with their duration, artist, album and first timestamp. Choose one to preview and save it or sync against that specific version. Compare sends only the search text. **Sync lyrics** sends the recording to the server. Set a singing language from the top bar, leave Auto on, or choose Multilingual to let Quick identify languages separately in different clips.

Turn on **Review before saving** to stay on the result screen, or dismiss the usual save picker and tap **Preview & edit timing**. The editor plays the selected local audio. Tap a row for a two-second lead-in. Direct marks indicate a detected first word, partial marks indicate that the beginning was uncertain. On very long tracks the server includes at most 180 marks.

* **Constant delay** — Choose Song. If lyrics appear late, tap Earlier. If they appear early, tap Later. Tap the step button to cycle between 50, 100, 500 and 1000 ms.
* **Calibration** — In Song mode, replay a line and tap **Tap start** on the first word. Repeat near the middle and end. **Check taps** offers the median shift and, for separated samples, a gradual blend between the first and last sample.
* **One line or verse** — Tap a line, then change Song to Selected line. Tap the first word as it plays to mark it and advance to the next line. For a verse, long-press its last row after selecting the first. You can also adjust all remaining lines. Edits that would reverse the line order are rejected.
* **Word timing** — Select an ordinary, single-timestamp line without word tags. Choose **Tap each word in this line** and tap once per word during playback. The editor writes enhanced LRC word times and highlights timed words. Playback support in other players varies.
* **Apply** returns to the result panel. Choose **Save as…** to export. **Use audio filename** suggests the recording's basename for players that pair matching files. Original files remain unchanged unless you replace a file in the system picker.

**History** holds the 12 most recent results privately on the device, including edited versions. To replay a past result, select the corresponding audio first. Clear history to remove these copies and the in-memory caches. A repeated sync with the same recording, lyrics or query, language and mode can reuse the latest successful scan for ten minutes. No recording is stored in History.

**Batch** queues 1–10 audio files. Confirm before any upload. The service processes them sequentially using each file's tags or filename and keeps results in History. With Auto-save on, it also exports to Downloads/SyncYoLyrics. Otherwise, open individual results in History and choose a destination. Cancel from the progress screen or notification to stop the local transfer and skip remaining songs. A server that already received audio may still finish its scan.

Enter the song title and artist and choose **Find lyrics** to download timed lyrics. Choose a folder and filename in the save dialog. On Android, both **Find lyrics** and **Sync lyrics** ask where to save by default. If you switch apps, tap the completion notification or reopen the app to choose a location. Canceling leaves **Save as…** available until you change the inputs, reset or start another request. Turn on **Auto-save** to save future results directly in **Downloads/SyncYoLyrics**. The app remembers the switch.

## Correct a song's timing

Choose an MP3, check the artist and title, or use **Open LRC** to supply your own UTF-8 file. Android reads embedded tags to suggest a search and recognizes MP3s shared with a second `.mpeg` extension. Tap **Sync lyrics**. The app sends the recording to the lyrics server, which uses Whisper to estimate a timing adjustment. When several lines in different sections consistently require different adjustments, a full scan can apply separate corrections and interpolate between them. These results are marked tentative.

On Android, allow notifications to see upload progress, elapsed time during matching and a completion or failure message. You can switch apps or lock the phone while the foreground service runs. Force-stopping the app interrupts the request. Corrected files end in `.aligned.lrc`, and tentative results end in `.tentative.lrc`. If automatic saving fails, tap the notification to choose a folder. Use **Earlier** or **Later** to adjust the result by 0.1 seconds per tap and save a separate copy without uploading again.

Android searches LRCLIB directly for **Find lyrics**. With an MP3 selected, **Find lyrics without uploading** sends only the search text to LRCLIB and uses the duration on your phone to pick a version. Among tracks within two seconds of your recording, it prefers the closest title and artist match, then the closest duration. The app keeps the last match in memory for ten minutes.

For **Sync lyrics**, a long title with promotional labels or duplicate artist credits can lead to uneven timestamps. If the matching lines disagree by more than a second after a full scan, the server can try one shorter search. It reuses the same transcription and compares the same phrases in both versions. It switches only when the alternative is close in duration, has more consistent timing and puts at least two additional distinct phrase starts within 0.45 seconds of the vocals. If the extra search fails, the first result is kept. **Open LRC** always uses your file.

If audio sync returns HTTP 429, Android waits for the server’s Retry-After interval before allowing another upload, defaulting to 60 seconds when unspecified. It offers the original timed lyrics from LRCLIB or your supplied LRC for manual adjustment. These files end in `.original.lrc` and use the original timestamps. Only **Sync lyrics** can check timing against the recording. A supplied LRC skips the catalog search.

**Quick sync** is on by default in the new apps. For eligible recordings of at least 100 seconds, the server checks two lyric-rich sections of up to 30 seconds each. On longer recordings it can check a third section if needed. Both halves of the lyrics must support the same adjustment with high confidence, at least five distinct matching phrases, at least 80% agreement and at most 450 ms of spread. When the evidence is weak, the server scans the remaining audio and reuses the sampled words. Short songs, sparse lyrics and known duration mismatches go straight to a full scan. Turn off Quick sync to check an edited recording in one continuous pass. Both modes upload the complete MP3.

Matching allows small word differences in each line's opening phrase and groups timing offsets within a 1.5-second range. Each lyric timestamp and audio occurrence contributes at most one vote per group. The largest group determines the shift, using its median offset. Repeated phrases can contribute when their timing supports the group. Single-word lines are a fallback and always produce tentative results.

The app shows the timing correction and how many matched lines support it. When a timed LRC exists but speech recognition finds no matching phrases, both apps offer the original timestamps as an **.original.lrc** file. This also applies when fewer than three lines agree in a song with at least 20 distinct lyric timestamps. **Original timing kept** means the app could not verify the timing against your recording. On desktop, use **Save original LRC**. Android uses your usual save setting.

## Test and build

Install the server and app dependencies with `python -m pip install -r requirements.txt -r mobile/requirements.txt`. Run `python -m unittest -v` from the repository root. The tests use simulated transcripts and service responses. Start the desktop app with `python app.py`.

The Android workflow runs on pushes to `main` or manually under **Actions → Build Android APK → Run workflow**. Download **app-release** from the completed run and extract `SyncYoLyrics.apk`. This native Android app uses the system file picker and streams uploads. It installs separately from the older Flet build. Each GitHub runner uses a temporary signing key, so future builds may require removing a previous native test build before installing. Saved LRC files stay in the folder you chose.

To build locally, run `gradle assembleRelease` from `android/` with Gradle 8.9, JDK 17 and Android SDK 35. The Android app supports Android 6 and newer. The desktop interface runs from `mobile/main.py`. Check the server's home page for revision `studio-v10`. Older clients request a full scan.

The full matcher now requires independent phrases for high confidence. It looks for gradual drift or a sustained change between verses when direct starts span enough of the song. These changes are flagged for review. With Auto selected, strongly represented scripts can provide a language hint. Low-confidence or unmatched samples cannot lock the language for later clips. The studio and batch controls are Android features. Automatic speech recognition still runs on the server.

## Run the alignment server

Deploy the repository root to the app's existing Render service at `syncyolyrics.onrender.com`. Use `python -m pip install -r requirements.txt` as the build command and `uvicorn main:app --host 0.0.0.0 --port $PORT --workers 1` as the start command. A single process keeps one model in memory and accepts one alignment at a time.

Android reads MP3 tags locally and contacts the sync server when you tap **Sync lyrics**. The server downloads Whisper tiny on first use. Set `WHISPER_MODEL=base` to use the larger model when sufficient memory is available. Memory use for a full recording still needs verification on the 512 MB server. For other hosts, update the URLs in `mobile/main.py` and `android/src/main/java/io/syncyolyrics/LyricsClient.java`.
