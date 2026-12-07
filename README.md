# SyncYoLyrics

Push the project to GitHub, including the `.github/workflows` folder. Open **Actions → Build Android APK**, select the completed run, and download **SyncYoLyrics-Android** under **Artifacts**. Extract the ZIP and open the APK on your Android phone. You can also start a build with **Run workflow**.

## Correct a song's timing

Choose an MP3 in the app. Enter the artist and song title to look up synchronized lyrics, or choose an existing UTF-8 LRC. Tap **Get lyrics** and save the corrected file. The app sends the recording to the lyrics server, which uses Whisper to estimate a single shift from matching lines across the track.

Search uses LRCLIB directly and selects synchronized lyrics with the closest track duration to the uploaded audio. A difference greater than two seconds is flagged as tentative. An uploaded LRC skips the search.

Matching allows small word differences in each line's opening phrase and groups timing offsets within a 1.5-second range. Each lyric timestamp and audio occurrence contributes at most one vote per group. The largest group determines the shift, using its median offset. Repeated phrases can contribute when their timing supports the group.

The app shows the estimated shift, confidence level, and how many matched lines support it. Confidence reflects agreement, competing groups, timing spread, and coverage across the lyrics. It is a heuristic rather than a measured accuracy percentage. High-confidence results open the save dialog automatically. Other results offer **Save tentative LRC**, allowing review before saving. No matched phrases still returns an error because there is no offset to estimate.

## Update the existing GitHub project

Replace root `main.py`, root `alignment.py`, root `requirements.txt`, and `mobile/main.py`. Update this README for the new behavior. Deploy the latest backend commit on Render, using the existing single-worker start command below. The server's home page reports revision `offset-clusters-v2` after deployment.

Download the newly built APK from GitHub Actions and install it to get confidence display and tentative saving. Older app builds can receive high-confidence corrections, but tentative results require the updated app. The existing workflow and mobile dependency files support this change.

## Run the alignment server

Deploy the repository root to the app's existing Render service at `syncyolyrics.onrender.com`. Use `python -m pip install -r requirements.txt` as the build command and `uvicorn main:app --host 0.0.0.0 --port $PORT --workers 1` as the start command. A single process keeps one model in memory and accepts one alignment at a time.

The first alignment request downloads the Whisper tiny model. The smaller model reduces resource use and can recognize fewer lyric lines accurately. Set the server environment variable `WHISPER_MODEL=base` to use the larger model when sufficient memory is available. Memory use for a full recording still needs verification on the 512 MB server. If you host the service elsewhere, update the URLs in `mobile/main.py` before building.
