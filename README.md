# SyncYoLyrics

Push the project to GitHub, including the `.github/workflows` folder. Open **Actions → Build Android APK**, select the completed run, and download **SyncYoLyrics-Android** under **Artifacts**. Extract the ZIP and open the APK on your Android phone. You can also start a build with **Run workflow**.

## Correct a song's timing

Choose an MP3 in the app. Enter the artist and song title to look up synchronized lyrics, or choose an existing UTF-8 LRC. Tap **Get lyrics** and save the corrected file. The app sends the recording to the lyrics server, which uses Whisper to estimate a single shift from matching lines across the track.

## Run the alignment server

Deploy the repository root to the app's existing Render service at `syncyolyrics.onrender.com`. Use `python -m pip install -r requirements.txt` as the build command and `uvicorn main:app --host 0.0.0.0 --port $PORT` as the start command. The first alignment request downloads the Whisper base model. Allow enough server memory for CPU inference. If you host the service elsewhere, update the URLs in `mobile/main.py` before building.
