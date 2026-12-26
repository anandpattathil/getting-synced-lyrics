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

BACKGROUND = "#0D1017"
SURFACE = "#191D29"
BORDER = "#373E50"
TEXT = "#F6F7FC"
MUTED = "#B0B9CF"
MINT = "#77F1CF"
LILAC = "#C1B5FF"
AMBER = "#FFCF83"
ERROR = "#FFADA6"
INK = "#08251F"


def card(*controls):
    return ft.Container(
        bgcolor=SURFACE,
        border=ft.Border.all(1, BORDER),
        border_radius=20,
        padding=18,
        content=ft.Column(controls=list(controls), spacing=12,
                          horizontal_alignment=ft.CrossAxisAlignment.STRETCH),
    )


def waveform():
    heights = (6, 10, 19, 12, 24, 34, 18, 10, 16, 8, 20, 35, 48, 30, 54, 39, 17,
               28, 15, 9, 6, 12, 18, 30, 46, 23, 40, 29, 17, 23, 15, 9, 22, 34,
               55, 40, 28, 42, 24, 12, 20, 10, 6, 11, 18, 26, 14, 20, 9, 5)
    return ft.Row([
        ft.Container(expand=True, height=height, border_radius=6,
                     bgcolor=MINT if index < 30 else LILAC)
        for index, height in enumerate(heights)
    ], spacing=3, height=58, vertical_alignment=ft.CrossAxisAlignment.CENTER)


def main(page: ft.Page):
    page.title = "SyncYoLyrics"
    page.theme_mode = ft.ThemeMode.DARK
    page.theme = ft.Theme(color_scheme_seed=MINT)
    page.bgcolor = BACKGROUND
    page.scroll = ft.ScrollMode.AUTO
    page.padding = 0
    status = ft.Text(key="status", color=MUTED, size=14, selectable=True)
    progress = ft.ProgressBar(key="sync_progress", color=MINT, bgcolor=BORDER)
    progress_label = ft.Text(color=TEXT, weight=ft.FontWeight.W_600, expand=True)
    elapsed_label = ft.Text(color=MUTED, size=12)
    progress_card = card(ft.Row([progress_label, elapsed_label], spacing=12), progress)
    progress_card.key = "progress_card"
    progress_card.visible = False
    result_title = ft.Text(key="result_title", size=23, weight=ft.FontWeight.BOLD)
    result_detail = ft.Text(key="result_detail", color=MUTED)
    song = ft.TextField(
        key="song_query", hint_text="Song title and artist", text_size=15,
        prefix_icon=ft.Icons.SEARCH_ROUNDED, border_color=BORDER, border_radius=14,
        focused_border_color=MINT, bgcolor=BACKGROUND, color=TEXT,
    )
    audio_name = ft.Text(color=TEXT, size=21, weight=ft.FontWeight.BOLD,
                         max_lines=2, overflow=ft.TextOverflow.ELLIPSIS)
    audio_hint = ft.Text(color=MUTED, size=13)
    quick = ft.Switch(key="quick", value=True, active_color=MINT)
    picker = ft.FilePicker()
    page.services.append(picker)
    selected = {}
    pending = {}

    def clear_result():
        pending.clear()
        result_card.visible = False
        save_button.visible = False
        wave.visible = True
        status.value = ""
        status.color = MUTED

    def refresh_inputs():
        audio = selected.get("mp3")
        lyrics = selected.get("lrc")
        audio_name.value = audio.name if audio else "Match your recording"
        size = getattr(audio, "size", None)
        audio_hint.value = "Add an MP3 to correct lyric timing."
        if audio:
            size_text = f"{size / (1024 * 1024):.1f} MB · " if size else ""
            audio_hint.value = size_text + "Sync sends this MP3 to the server."
        buttons["mp3"].content = "Replace MP3" if audio else "Choose MP3"
        lrc_name.value = lyrics.name if lyrics else ""
        file_row.visible = lyrics is not None
        song.visible = lyrics is None
        buttons["lrc"].content = "Replace" if lyrics else "Open LRC"
        quick_row.visible = audio is not None
        submit.content = "Sync lyrics" if audio or lyrics else "Find lyrics"
        submit.icon = ft.Icons.GRAPHIC_EQ_ROUNDED if audio or lyrics else ft.Icons.SEARCH_ROUNDED
        clear_button.visible = bool(selected or song.value)

    def song_changed(e):
        clear_result()
        clear_button.visible = bool(selected or song.value)
        page.update()

    song.on_change = song_changed
    quick.on_change = song_changed

    async def save_result(e):
        result = dict(pending)
        if not result or save_button.disabled:
            return
        status.color = MUTED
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
            status.color = ERROR
            status.value = f"Could not save the file: {err}"
        finally:
            for control in [*busy_controls, save_button]:
                control.disabled = False
            page.update()

    async def choose(kind):
        try:
            files = await picker.pick_files(
                file_type=ft.FilePickerFileType.CUSTOM,
                allowed_extensions=["mp3", "mpeg"] if kind == "mp3" else ["lrc"], with_data=True
            )
        except Exception:
            status.color = ERROR
            status.value = "Could not open the file picker. Try again."
            page.update()
            return
        if files:
            if not files[0].bytes:
                status.color = ERROR
                status.value = "The file is empty or unreadable. Choose another file."
                page.update()
                return
            clear_result()
            selected[kind] = files[0]
            refresh_inputs()
            page.update()

    async def choose_audio(e):
        await choose("mp3")

    async def choose_lyrics(e):
        await choose("lrc")

    def remove_lyrics(e):
        selected.pop("lrc", None)
        clear_result()
        refresh_inputs()
        page.update()

    buttons = {
        "mp3": ft.Button("Choose MP3", key="choose_audio", icon=ft.Icons.AUDIO_FILE_ROUNDED,
                         bgcolor="#F1EEFF", color="#25223D", height=44, on_click=choose_audio),
        "lrc": ft.TextButton("Open LRC", key="choose_lrc", icon=ft.Icons.FOLDER_OPEN_ROUNDED,
                             style=ft.ButtonStyle(color=LILAC), on_click=choose_lyrics),
    }

    async def show_elapsed(started):
        while True:
            await asyncio.sleep(1)
            minutes, seconds = divmod(int(monotonic() - started), 60)
            elapsed_label.value = f"{minutes}:{seconds:02d}"
            page.update()

    async def download_lyrics(e):
        if submit.disabled:
            return
        audio = selected.get("mp3")
        lyrics = selected.get("lrc")
        query = "" if lyrics else (song.value or "").strip()
        open_save = False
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
            wave.visible = False
            progress_card.visible = True
            page.update()
            timer = asyncio.create_task(show_elapsed(monotonic()))
            try:
                if audio:
                    files = {"audio": (audio.name, audio.bytes, "audio/mpeg")}
                    if lyrics:
                        files["lrc"] = (lyrics.name, lyrics.bytes, "text/plain")
                    response = await asyncio.to_thread(requests.post, ALIGN_URL,
                                                       data={"query": query, "allow_tentative": "true",
                                                             "quick": str(quick.value).lower()},
                                                       files=files, timeout=ALIGN_TIMEOUT)
                else:
                    response = await asyncio.to_thread(requests.get, DOWNLOAD_URL,
                                                       params={"query": query}, timeout=30)
                response.raise_for_status()
                name = Path(audio.name).stem if audio else query
                if audio and audio.name.lower().endswith(".mp3.mpeg"):
                    name = name[:-4]
                stem = "".join(c for c in name if c.isalnum() or c in " _-").strip() or "lyrics"
                filename = stem + (".aligned.lrc" if audio else ".lrc")
                if audio:
                    shift = int(response.headers["X-Timing-Shift-Ms"]) / 1000
                    confidence = response.headers.get("X-Alignment-Confidence", "unknown")
                    matches = response.headers.get("X-Matched-Lines", "?")
                    candidates = response.headers.get("X-Candidate-Lines", "?")
                    detail = f"{confidence.capitalize()} confidence · {matches} of {candidates} matches agree"
                    original = response.headers.get("X-Sync-Mode") == "original"
                    if original:
                        filename = stem + ".original.lrc"
                        detail = "Timed lyrics found. Too few phrases matched to adjust the timing."
                    elif response.headers.get("X-Sync-Mode") == "quick":
                        detail += "\nQuick sync found consistent timing across the recording."
                    difference = response.headers.get("X-Duration-Difference-Seconds", "unknown")
                    if difference != "unknown" and float(difference) > 2:
                        detail += f"\nClosest LRCLIB track differs by {difference} s."
                    if original:
                        result_title.value = "Original timing kept"
                    elif response.headers.get("X-Timing-Sections", "0") != "0":
                        result_title.value = "Timing adjusted by section"
                    elif shift:
                        direction = "later" if shift > 0 else "earlier"
                        amount = f"{abs(shift):.3f}".rstrip("0").rstrip(".")
                        result_title.value = f"{amount} s {direction}"
                    else:
                        result_title.value = "No shift detected"
                    result_title.color = MINT if confidence == "high" else AMBER
                    result_detail.value = detail
                    save_button.content = "Save corrected LRC" if confidence == "high" else "Save tentative LRC"
                    if original:
                        save_button.content = "Save original LRC"
                    open_save = confidence == "high"
                else:
                    result_title.value = "Timed lyrics found"
                    result_title.color = MINT
                    result_detail.value = filename
                    save_button.content = "Save LRC"
                    open_save = True
                pending.update(filename=filename, content=response.content)
                save_button.visible = True
                result_card.visible = True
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
                wave.visible = not result_card.visible
                for control in busy_controls:
                    control.disabled = False
        if open_save:
            await save_result(None)
        page.update()

    def clear_files(e):
        clear_result()
        selected.clear()
        song.value = ""
        quick.value = True
        refresh_inputs()
        page.update()

    submit = ft.Button("Find lyrics", key="submit", icon=ft.Icons.SEARCH_ROUNDED,
                       bgcolor=MINT, color=INK, height=52, on_click=download_lyrics)
    clear_button = ft.TextButton("Reset", key="reset", on_click=clear_files, visible=False)
    save_button = ft.OutlinedButton("Save tentative LRC", key="save_result", icon=ft.Icons.DOWNLOAD_ROUNDED,
                                    height=46, on_click=save_result, visible=False)
    lrc_name = ft.Text(color=TEXT, max_lines=2, overflow=ft.TextOverflow.ELLIPSIS, expand=True)
    remove_button = ft.IconButton(ft.Icons.CLOSE_ROUNDED, key="remove_lrc", icon_color=MUTED,
                                  tooltip="Remove LRC", on_click=remove_lyrics)
    file_row = ft.Row([ft.Icon(ft.Icons.LYRICS_OUTLINED, color=LILAC), lrc_name, remove_button])
    quick_row = ft.Row([
        ft.Column([
            ft.Text("Quick sync", color=TEXT, size=16, weight=ft.FontWeight.W_600),
            ft.Text("Check short sections first. Scan the full track if needed.", color=MUTED, size=13),
        ], spacing=3, expand=True),
        quick,
    ])
    result_card = card(result_title, result_detail, save_button)
    result_card.key = "result_card"
    result_card.visible = False
    busy_controls = [song, *buttons.values(), remove_button, quick, clear_button, submit]
    header = ft.Row([
        ft.Container(ft.Icon(ft.Icons.GRAPHIC_EQ_ROUNDED, color=INK, size=23),
                     bgcolor=MINT, padding=8, border_radius=13),
        ft.Text("SyncYoLyrics", color=TEXT, size=23, weight=ft.FontWeight.BOLD, expand=True),
        clear_button,
    ], spacing=10)
    wave = waveform()
    audio_card = card(
        wave,
        ft.Column([audio_name, audio_hint], spacing=4),
        buttons["mp3"],
    )
    audio_card.gradient = ft.LinearGradient(
        begin=ft.Alignment.TOP_LEFT, end=ft.Alignment.BOTTOM_RIGHT,
        colors=["#173538", "#22273D", "#322951"],
    )
    lyrics_card = card(
        ft.Row([ft.Text("Lyrics", color=TEXT, size=18, weight=ft.FontWeight.BOLD, expand=True),
                buttons["lrc"]]),
        song, file_row,
    )
    refresh_inputs()
    page.add(ft.Container(
        alignment=ft.Alignment.TOP_CENTER,
        content=ft.Container(
            width=500, padding=ft.Padding.symmetric(horizontal=18, vertical=24),
            content=ft.SafeArea(content=ft.Column(
                [header, audio_card, lyrics_card, quick_row, submit, progress_card, result_card, status],
                spacing=18, horizontal_alignment=ft.CrossAxisAlignment.STRETCH,
            )),
        ),
    ))


if __name__ == "__main__":
    ft.run(main)

