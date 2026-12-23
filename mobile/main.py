import asyncio
import os
from pathlib import Path
from time import monotonic

import flet as ft
import requests

DOWNLOAD_URL = os.getenv("LYRICS_DOWNLOAD_URL", "https://syncyolyrics.onrender.com/download")
ALIGN_URL = os.getenv("LYRICS_ALIGN_URL", "https://syncyolyrics.onrender.com/align")
# Requests also uses the connection timeout while sending the multipart body.
ALIGN_TIMEOUT = (120, 900)

BACKGROUND = "#101522"
SURFACE = "#192233"
BORDER = "#303D53"
TEXT = "#F3F6FC"
MUTED = "#BBC7DA"
MINT = "#83EDC2"
AMBER = "#FFD285"
ERROR = "#FFB4AA"
INK = "#10241D"


def card(*controls):
    return ft.Container(
        bgcolor=SURFACE,
        border=ft.Border.all(1, BORDER),
        border_radius=20,
        padding=18,
        content=ft.Column(controls=list(controls), spacing=12),
    )


def main(page: ft.Page):
    page.title = "SyncYoLyrics"
    page.theme_mode = ft.ThemeMode.DARK
    page.theme = ft.Theme(color_scheme_seed=MINT)
    page.bgcolor = BACKGROUND
    page.scroll = ft.ScrollMode.AUTO
    page.padding = 0
    status = ft.Text(key="status", color=MUTED, selectable=True)
    progress = ft.ProgressBar(key="sync_progress", color=MINT, bgcolor=BORDER)
    progress_label = ft.Text(color=TEXT, weight=ft.FontWeight.W_600, expand=True)
    elapsed_label = ft.Text(color=MUTED, size=12)
    progress_card = card(ft.Row([progress_label, elapsed_label], spacing=12), progress)
    progress_card.key = "progress_card"
    progress_card.visible = False
    result_title = ft.Text(key="result_title", size=25, weight=ft.FontWeight.BOLD)
    result_detail = ft.Text(key="result_detail", color=MUTED)
    song = ft.TextField(
        key="song_query", label="Song and artist", hint_text="e.g. Adele — Hello",
        prefix_icon=ft.Icons.SEARCH, border_color=BORDER, border_radius=14,
    )
    audio_name = ft.Text("Choose a song", color=TEXT, size=18, weight=ft.FontWeight.BOLD,
                         max_lines=2, overflow=ft.TextOverflow.ELLIPSIS)
    audio_hint = ft.Text("MP3 recording", color=MUTED, size=13)
    picker = ft.FilePicker()
    page.services.append(picker)
    selected = {}
    pending = {}

    def clear_result():
        pending.clear()
        result_card.visible = False
        status.value = ""
        status.color = MUTED

    def refresh_inputs():
        audio = selected.get("mp3")
        lyrics = selected.get("lrc")
        audio_name.value = audio.name if audio else "Choose a song"
        size = getattr(audio, "size", None)
        audio_hint.value = f"MP3 · {size / (1024 * 1024):.1f} MB" if size else "MP3 recording"
        buttons["mp3"].content = "Replace MP3" if audio else "Choose MP3"
        lrc_name.value = lyrics.name if lyrics else ""
        lrc_name.visible = lyrics is not None
        buttons["lrc"].content = "Replace LRC" if lyrics else "Choose LRC"
        submit.content = "Sync lyrics" if audio else "Download lyrics"
        clear_button.visible = bool(selected)

    def song_changed(e):
        clear_result()
        page.update()

    song.on_change = song_changed

    async def save_result(e):
        result = dict(pending)
        if not result:
            return
        for control in [*busy_controls, save_button]:
            control.disabled = True
        page.update()
        try:
            saved = await picker.save_file(file_name=result["filename"], src_bytes=result["content"])
            status.value = f"Saved {result['filename']}" if saved else "Save dialog closed."
            if saved:
                pending.clear()
                save_button.visible = False
        except Exception as err:
            status.value = f"Could not save the file: {err}"
        finally:
            for control in [*busy_controls, save_button]:
                control.disabled = False
            page.update()

    async def choose(kind):
        files = await picker.pick_files(
            file_type=ft.FilePickerFileType.CUSTOM, allowed_extensions=[kind], with_data=True
        )
        if files:
            clear_result()
            selected[kind] = files[0]
            refresh_inputs()
            page.update()

    async def choose_audio(e):
        await choose("mp3")

    async def choose_lyrics(e):
        await choose("lrc")

    buttons = {
        "mp3": ft.OutlinedButton("Choose MP3", key="choose_audio", on_click=choose_audio),
        "lrc": ft.OutlinedButton("Choose LRC", on_click=choose_lyrics),
    }

    async def show_elapsed(started):
        while True:
            await asyncio.sleep(1)
            minutes, seconds = divmod(int(monotonic() - started), 60)
            elapsed_label.value = f"{minutes}:{seconds:02d}"
            page.update()

    async def download_lyrics(e):
        query = (song.value or "").strip()
        audio = selected.get("mp3")
        lyrics = selected.get("lrc")
        if lyrics and not audio:
            status.value = "Choose the MP3 that goes with this LRC."
            status.color = ERROR
        elif not query and not lyrics:
            status.value = "Enter the song and artist, or choose an MP3 and its LRC."
            status.color = ERROR
        else:
            clear_result()
            for control in busy_controls:
                control.disabled = True
            progress_label.value = "Sending MP3 and syncing lyrics…" if audio else "Searching LRCLIB…"
            elapsed_label.value = "0:00"
            progress_card.visible = True
            page.update()
            timer = asyncio.create_task(show_elapsed(monotonic()))
            try:
                if audio:
                    files = {"audio": (audio.name, audio.bytes, "audio/mpeg")}
                    if lyrics:
                        files["lrc"] = (lyrics.name, lyrics.bytes, "text/plain")
                    response = await asyncio.to_thread(requests.post, ALIGN_URL,
                                                       data={"query": query, "allow_tentative": "true"},
                                                       files=files, timeout=ALIGN_TIMEOUT)
                else:
                    response = await asyncio.to_thread(requests.get, DOWNLOAD_URL,
                                                       params={"query": query}, timeout=30)
                response.raise_for_status()
                name = Path(audio.name).stem if audio else query
                stem = "".join(c for c in name if c.isalnum() or c in " _-").strip() or "lyrics"
                filename = stem + (".aligned.lrc" if audio else ".txt")
                if audio:
                    shift = int(response.headers["X-Timing-Shift-Ms"]) / 1000
                    confidence = response.headers.get("X-Alignment-Confidence", "unknown")
                    matches = response.headers.get("X-Matched-Lines", "?")
                    candidates = response.headers.get("X-Candidate-Lines", "?")
                    detail = f"{confidence.capitalize()} confidence · {matches} of {candidates} matches agree"
                    difference = response.headers.get("X-Duration-Difference-Seconds", "unknown")
                    if difference != "unknown" and float(difference) > 2:
                        detail += f"\nClosest LRCLIB track differs by {difference} s."
                    if shift:
                        direction = "later" if shift > 0 else "earlier"
                        result_title.value = f"Lyrics shifted {abs(shift):.2f} s {direction}"
                    else:
                        result_title.value = "Lyrics already in sync"
                    result_title.color = MINT if confidence == "high" else AMBER
                    result_detail.value = detail
                    pending.update(filename=filename, content=response.content)
                    save_button.content = "Save corrected LRC" if confidence == "high" else "Save tentative LRC"
                    save_button.visible = True
                    save_button.disabled = False
                    result_card.visible = True
                    status.value = ""
                else:
                    folder = Path("/sdcard/Download")
                    dest = (folder if folder.exists() else Path.cwd()) / filename
                    dest.write_bytes(response.content)
                    status.value = f"Saved {dest}"
            except requests.HTTPError as err:
                status.color = ERROR
                try:
                    status.value = str(err.response.json()["detail"])
                except (ValueError, KeyError):
                    status.value = str(err)
            except requests.Timeout:
                status.value = "The request timed out. Try again."
                status.color = ERROR
            except requests.ConnectionError as err:
                if audio and "write operation timed out" in str(err).lower():
                    status.value = "The MP3 upload timed out. Try a faster connection and tap Sync lyrics again."
                else:
                    status.value = "The connection failed. Check your internet connection and try again."
                status.color = ERROR
            except Exception as err:
                status.value = str(err)
                status.color = ERROR
            finally:
                timer.cancel()
                progress_card.visible = False
                for control in busy_controls:
                    control.disabled = False
        page.update()

    def clear_files(e):
        clear_result()
        selected.clear()
        refresh_inputs()
        page.update()

    submit = ft.Button("Download lyrics", key="submit", icon=ft.Icons.GRAPHIC_EQ,
                       bgcolor=MINT, color=INK, height=52, on_click=download_lyrics)
    clear_button = ft.TextButton("Clear files", on_click=clear_files, visible=False)
    save_button = ft.OutlinedButton("Save tentative LRC", key="save_result", icon=ft.Icons.DOWNLOAD,
                                    on_click=save_result, visible=False)
    lrc_name = ft.Text(color=MUTED, visible=False)
    result_card = card(result_title, result_detail, save_button)
    result_card.key = "result_card"
    result_card.visible = False
    busy_controls = [song, *buttons.values(), clear_button, submit]
    header = ft.Row([
        ft.Container(ft.Icon(ft.Icons.GRAPHIC_EQ, color=INK), bgcolor=MINT,
                     padding=10, border_radius=14),
        ft.Text("SyncYoLyrics", color=TEXT, size=25, weight=ft.FontWeight.BOLD, expand=True),
    ], spacing=12)
    audio_card = card(
        ft.Row([
            ft.Icon(ft.Icons.AUDIO_FILE_OUTLINED, color=MINT, size=28),
            ft.Column([audio_name, audio_hint], spacing=3, expand=True),
        ], spacing=12),
        buttons["mp3"],
        ft.Text("Audio is sent to the server for timing correction.", color=MUTED, size=12),
    )
    lyrics_card = card(
        song,
        ft.ExpansionTile(
            title=ft.Text("Use an existing LRC", color=TEXT, size=14),
            leading=ft.Icon(ft.Icons.LYRICS_OUTLINED, color=MUTED),
            controls=[ft.Container(ft.Column([lrc_name, buttons["lrc"]], spacing=8),
                                   padding=ft.Padding.only(bottom=8))],
        ),
        clear_button,
    )
    page.add(ft.Container(
        alignment=ft.Alignment.TOP_CENTER,
        content=ft.Container(
            width=520, padding=ft.Padding.symmetric(horizontal=20, vertical=26),
            content=ft.SafeArea(content=ft.Column(
                [header, audio_card, lyrics_card, submit, progress_card, result_card, status],
                spacing=16, horizontal_alignment=ft.CrossAxisAlignment.STRETCH,
            )),
        ),
    ))


if __name__ == "__main__":
    ft.run(main)

