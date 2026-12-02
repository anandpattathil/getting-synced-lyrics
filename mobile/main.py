import asyncio
import os
from pathlib import Path

import flet as ft
import requests

DOWNLOAD_URL = os.getenv("LYRICS_DOWNLOAD_URL", "https://syncyolyrics.onrender.com/download")
ALIGN_URL = os.getenv("LYRICS_ALIGN_URL", "https://syncyolyrics.onrender.com/align")


def main(page: ft.Page):
    page.title = "Lyrics Downloader"
    page.scroll = ft.ScrollMode.AUTO
    page.padding = 20
    status = ft.Text()
    song = ft.TextField(label="Song and artist", width=350)
    picker = ft.FilePicker()
    page.services.append(picker)
    selected = {}

    async def choose(kind):
        files = await picker.pick_files(
            file_type=ft.FilePickerFileType.CUSTOM, allowed_extensions=[kind], with_data=True
        )
        if files:
            selected[kind] = files[0]
            buttons[kind].content = files[0].name
            status.value = ""
            page.update()

    async def choose_audio(e):
        await choose("mp3")

    async def choose_lyrics(e):
        await choose("lrc")

    buttons = {
        "mp3": ft.Button("Choose MP3", on_click=choose_audio),
        "lrc": ft.Button("Choose existing LRC (optional)", on_click=choose_lyrics),
    }

    async def download_lyrics(e):
        query = (song.value or "").strip()
        audio = selected.get("mp3")
        lyrics = selected.get("lrc")
        if lyrics and not audio:
            status.value = "Choose the MP3 that goes with this LRC."
        elif not query and not lyrics:
            status.value = "Enter the song and artist, or choose an MP3 and its LRC."
        else:
            submit.disabled = True
            status.value = "Matching lyrics to the recording…" if audio else "Searching for synced lyrics…"
            page.update()
            try:
                if audio:
                    files = {"audio": (audio.name, audio.bytes, "audio/mpeg")}
                    if lyrics:
                        files["lrc"] = (lyrics.name, lyrics.bytes, "text/plain")
                    response = await asyncio.to_thread(requests.post, ALIGN_URL, data={"query": query},
                                                       files=files, timeout=(10, 900))
                else:
                    response = await asyncio.to_thread(requests.get, DOWNLOAD_URL,
                                                       params={"query": query}, timeout=30)
                response.raise_for_status()
                name = Path(audio.name).stem if audio else query
                stem = "".join(c for c in name if c.isalnum() or c in " _-").strip() or "lyrics"
                filename = stem + (".aligned.lrc" if audio else ".txt")
                if audio:
                    shift = int(response.headers["X-Timing-Shift-Ms"]) / 1000
                    saved = await picker.save_file(file_name=filename, src_bytes=response.content)
                    status.value = f"Saved with a {shift:+.2f} s timing shift." if saved else "Save dialog closed."
                else:
                    folder = Path("/sdcard/Download")
                    dest = (folder if folder.exists() else Path.cwd()) / filename
                    dest.write_bytes(response.content)
                    status.value = f"Saved {dest}"
            except requests.HTTPError as err:
                try:
                    status.value = str(err.response.json()["detail"])
                except (ValueError, KeyError):
                    status.value = str(err)
            except requests.ConnectionError:
                status.value = f"Could not reach {ALIGN_URL if audio else DOWNLOAD_URL}. Check that the server is running."
            except Exception as err:
                status.value = str(err)
            finally:
                submit.disabled = False
        page.update()

    def clear_files(e):
        selected.clear()
        buttons["mp3"].content = "Choose MP3"
        buttons["lrc"].content = "Choose existing LRC (optional)"
        status.value = ""
        page.update()

    submit = ft.Button("Get lyrics", on_click=download_lyrics)
    page.add(ft.Text("SyncYoLyrics", size=26, weight="bold"), ft.Text("Choose an MP3 to send it to the lyrics server for timing correction."), song, *buttons.values(), ft.TextButton("Clear selected files", on_click=clear_files), submit, status)


if __name__ == "__main__":
    ft.run(main)

