package io.syncyolyrics;

import static android.view.View.GONE;
import static android.view.View.VISIBLE;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.Chronometer;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity implements SyncService.Listener {
    private static final int PICK_MP3 = 1, PICK_LRC = 2, SAVE = 3, BATCH = 5;
    private static final int SYNC_PERMISSION = 4;
    private static final int BACKGROUND = 0xff0d1017, SURFACE = 0xff191d29, BORDER = 0xff373e50;
    private static final int TEXT = 0xfff6f7fc, MUTED = 0xffb0b9cf, MINT = 0xff77f1cf;
    private static final int LILAC = 0xffc1b5ff, AMBER = 0xffffcf83, ERROR = 0xffffada6;
    private static final String UPLOAD_NOTICE =
            "Sync sends audio to the server. Preview stays on this device.";
    private Studio studio;
    private Button offline, versions, edit, history, languageButton, batch, cancel;
    private byte[] choice;
    private String language = "";
    private Switch matchName;
    private ArrayList<Uri> queue;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Uri audio, lyrics, deferredSave;
    private LyricsClient.Result pending;
    private boolean busy, resumed, startWhenResumed, restoring, lookupOnly;
    private long durationMs;
    private SyncService.Job lastRendered;
    private ProgressBar bar;

    private ScrollView scroll;
    private View waveform;
    private LinearLayout fileRow, quickRow, progress, result;
    private TextView audioName, audioHint, lyricsName, progressLabel, title, detail, status;
    private EditText song;
    private String suggestedQuery = "";
    private Switch quick, autoSave;
    private Chronometer elapsed;
    private Button reset, chooseAudio, chooseLyrics, removeLyrics, submit, findOnly, save;
    private Button earlier, later;
    private TextView adjustment;
    private int adjustmentMs;
    private View[] inputs;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        scroll = new ScrollView(this);
        scroll.setBackgroundColor(BACKGROUND);
        scroll.setFitsSystemWindows(true);
        LinearLayout page = new LinearLayout(this) {
            @Override
            protected void onMeasure(int width, int height) {
                int capped = Math.min(MeasureSpec.getSize(width), dp(500));
                super.onMeasure(MeasureSpec.makeMeasureSpec(capped, MeasureSpec.EXACTLY), height);
            }
        };
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(18), dp(20), dp(18), dp(24));
        page.setFocusableInTouchMode(true);
        language = getSharedPreferences("sync", MODE_PRIVATE).getString("language", "");
        scroll.addView(page, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        buildHeader(page);
        buildRecording(page);
        buildLyrics(page);
        buildActions(page);
        setContentView(scroll);
        inputs =
                new View[] {
                    reset,
                    chooseAudio,
                    chooseLyrics,
                    removeLyrics,
                    song,
                    quick,
                    submit,
                    save,
                    earlier,
                    later,
                    autoSave,
                    findOnly,
                    offline,
                    versions,
                    edit,
                    history,
                    languageButton,
                    batch
                };
        if (state != null) {
            // Restoring fields fires their change listeners. Keep the service's
            // result if the job finished while this activity was being recreated.
            restoring = true;
            restoreInputs(state);
            restoring = false;
        }
        refreshInputs();
        openLatest(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (SyncService.SHOW_RESULT.equals(intent.getAction())) openLatest(intent);
    }

    private void openLatest(Intent intent) {
        if (busy || pending != null || SyncService.hasJob()) {
            scrollToBottom();
            return;
        }
        SharedPreferences prefs = getSharedPreferences("sync", MODE_PRIVATE);
        if (prefs.getBoolean("retry", false)) {
            runJob("Restoring LRC…", () -> {
                LyricsClient.Result restored = LrcStorage.readRetry(this);
                return () -> {
                    showResult(restored);
                    if (deferredSave != null) {
                        Uri destination = deferredSave;
                        deferredSave = null;
                        writeResult(destination);
                    } else {
                        message("Choose a folder to save this LRC.", false);
                        promptForDestination();
                    }
                };
            });
        } else if (SyncService.SHOW_RESULT.equals(intent.getAction())) {
            String last = prefs.getString("last", null);
            if (last != null) message(last, false);
        }
    }

    private void buildHeader(LinearLayout page) {
        LinearLayout header = row();
        View icon = new Waveform(true);
        icon.setBackground(shape(MINT, 13));
        header.addView(icon, dp(40), dp(40));
        TextView name = label("SyncYoLyrics", 23, TEXT, true);
        name.setPadding(dp(10), 0, 0, 0);
        expand(header, name);
        reset =
                button(
                        "Reset",
                        MINT,
                        Color.TRANSPARENT,
                        v -> {
                            audio = lyrics = null;
                            choice = null;
                            durationMs = 0;
                            song.setText("");
                            quick.setChecked(true);
                            clearResult();
                            refreshInputs();
                        });
        header.addView(reset);
        add(page, header, 0);
        LinearLayout actions = row();
        history = button("History", LILAC, SURFACE, v -> openHistory());
        batch = button("Batch", LILAC, SURFACE, v -> openFile(BATCH));
        languageButton = button(languageLabel(), LILAC, SURFACE, v -> chooseLanguage());
        expand(actions, history);
        expand(actions, batch);
        expand(actions, languageButton);
        add(page, actions, 12);
    }

    private void buildRecording(LinearLayout page) {
        LinearLayout panel = card();
        GradientDrawable gradient = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xff173538, 0xff22273d, 0xff322951});
        gradient.setCornerRadius(dp(20));
        gradient.setStroke(dp(1), BORDER);
        panel.setBackground(gradient);
        waveform = new Waveform(false);
        panel.addView(waveform, MATCH_PARENT, dp(58));
        audioName = label("", 21, TEXT, true);
        audioName.setMaxLines(2);
        audioName.setEllipsize(TextUtils.TruncateAt.END);
        audioHint = label("", 13, MUTED, false);
        add(panel, audioName, 10);
        add(panel, audioHint, 4);
        chooseAudio = button("Choose audio", 0xff25223d, 0xfff1eeff, v -> openFile(PICK_MP3));
        add(panel, chooseAudio, 14);
        add(page, panel, 16);
    }

    private void buildLyrics(LinearLayout page) {
        LinearLayout panel = card();
        LinearLayout heading = row();
        expand(heading, label("Lyrics", 18, TEXT, true));
        chooseLyrics = button("Open LRC", LILAC, Color.TRANSPARENT, v -> openFile(PICK_LRC));
        heading.addView(chooseLyrics);
        add(panel, heading, 0);

        song = new EditText(this);
        song.setHint("Song title and artist");
        song.setHintTextColor(MUTED);
        song.setTextColor(TEXT);
        song.setTextSize(16);
        song.setSingleLine();
        song.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        song.setBackground(outline(BACKGROUND, BORDER));
        song.setOnFocusChangeListener((view, focused) ->
                song.setBackground(outline(BACKGROUND, focused ? MINT : BORDER)));
        song.setPadding(dp(14), dp(14), dp(14), dp(14));
        song.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            fetch(false);
            return true;
        });
        song.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            public void onTextChanged(CharSequence text, int start, int before, int count) {}
            public void afterTextChanged(Editable text) {
                clearResult();
                updateReset();
            }
        });
        add(panel, song, 8);
        versions = button("Compare versions", LILAC, Color.TRANSPARENT, v -> compareVersions());
        add(panel, versions, 4);
        fileRow = row();
        lyricsName = label("", 15, TEXT, false);
        lyricsName.setMaxLines(2);
        lyricsName.setEllipsize(TextUtils.TruncateAt.END);
        expand(fileRow, lyricsName);
        removeLyrics =
                button(
                        "Remove",
                        MUTED,
                        Color.TRANSPARENT,
                        v -> {
                            lyrics = null;
                            choice = null;
                            clearResult();
                            refreshInputs();
                        });
        fileRow.addView(removeLyrics);
        add(panel, fileRow, 8);
        offline = button("Open offline editor", MINT, BACKGROUND, v -> editLocal());
        add(panel, offline, 8);
        add(page, panel, 16);
    }

    private void buildActions(LinearLayout page) {
        quickRow = row();
        LinearLayout explanation = new LinearLayout(this);
        explanation.setOrientation(LinearLayout.VERTICAL);
        explanation.setPadding(0, 0, dp(12), 0);
        add(explanation, label("Quick sync", 16, TEXT, true), 0);
        add(
                explanation,
                label(
                        "Check short sections first. Scan the full track if needed.",
                        13,
                        MUTED,
                        false),
                3);
        expand(quickRow, explanation);
        quick = new Switch(this);
        quick.setContentDescription("Quick sync");
        quick.setChecked(true);
        quick.setMinHeight(dp(48));
        quick.setOnCheckedChangeListener((view, checked) -> clearResult());
        quickRow.addView(quick);
        add(page, quickRow, 18);

        SharedPreferences prefs = getSharedPreferences("sync", MODE_PRIVATE);
        autoSave = new Switch(this);
        autoSave.setText("Auto-save");
        autoSave.setTextColor(TEXT);
        autoSave.setTextSize(16);
        autoSave.setMinHeight(dp(48));
        autoSave.setChecked(prefs.getBoolean("autoSave", false));
        TextView location = label("", 13, MUTED, false);
        updateLocation(location);
        add(page, autoSave, 12);
        add(page, location, 0);
        Switch review = new Switch(this);
        review.setText("Review before saving");
        review.setTextColor(TEXT);
        review.setMinHeight(dp(46));
        review.setChecked(prefs.getBoolean("review", false));
        review.setVisibility(autoSave.isChecked() ? GONE : VISIBLE);
        review.setOnCheckedChangeListener((v, on) -> prefs.edit().putBoolean("review", on).apply());
        autoSave.setOnCheckedChangeListener(
                (view, on) -> {
                    prefs.edit().putBoolean("autoSave", on).apply();
                    updateLocation(location);
                    review.setVisibility(on ? GONE : VISIBLE);
                });
        add(page, review, 0);

        submit = button("Find lyrics", 0xff08251f, MINT, v -> fetch(false));
        submit.setMinHeight(dp(52));
        add(page, submit, 18);
        findOnly =
                button("Find lyrics without uploading", LILAC, Color.TRANSPARENT, v -> fetch(true));
        add(page, findOnly, 4);

        progress = card();
        LinearLayout row = row();
        progressLabel = label("", 15, TEXT, true);
        expand(row, progressLabel);
        elapsed = new Chronometer(this);
        elapsed.setTextColor(MUTED);
        elapsed.setPadding(dp(8), 0, 0, 0);
        row.addView(elapsed);
        add(progress, row, 0);
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        bar.setIndeterminateTintList(ColorStateList.valueOf(MINT));
        bar.setProgressTintList(ColorStateList.valueOf(MINT));
        add(progress, bar, 8);
        cancel =
                button(
                        "Cancel transfer",
                        AMBER,
                        Color.TRANSPARENT,
                        v -> SyncService.cancelCurrent());
        add(progress, cancel, 6);
        progress.setVisibility(GONE);
        add(page, progress, 16);

        result = card();
        title = label("", 23, MINT, true);
        detail = label("", 14, MUTED, false);
        save = button("Save LRC", MINT, SURFACE, v -> chooseDestination());
        save.setBackground(ripple(outline(SURFACE, MUTED)));
        add(result, title, 0);
        add(result, detail, 8);
        edit = button("Preview & edit timing", BACKGROUND, MINT, v -> openStudio());
        add(result, edit, 14);
        LinearLayout timing = row();
        earlier = button("Earlier", LILAC, Color.TRANSPARENT, v -> adjust(-100));
        later = button("Later", LILAC, Color.TRANSPARENT, v -> adjust(100));
        adjustment = label("0.0 s", 15, TEXT, true);
        adjustment.setGravity(Gravity.CENTER);
        timing.addView(earlier);
        expand(timing, adjustment);
        timing.addView(later);
        add(result, timing, 8);
        matchName = new Switch(this);
        matchName.setText("Use audio filename");
        matchName.setTextColor(MUTED);
        matchName.setMinHeight(dp(44));
        matchName.setChecked(prefs.getBoolean("matchName", false));
        matchName.setOnCheckedChangeListener(
                (v, on) -> prefs.edit().putBoolean("matchName", on).apply());
        add(result, matchName, 6);
        add(result, save, 6);
        result.setVisibility(GONE);
        add(page, result, 16);
        status = label("", 14, MUTED, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setVisibility(GONE);
        add(page, status, 12);
    }

    private void refreshInputs() {
        if (audio == null) {
            audioName.setText("Match your recording");
            audioHint.setText("MP3, M4A, WAV, FLAC, Ogg or AAC · Open an LRC to edit offline.");
        }
        boolean local = lyrics != null || choice != null;
        chooseAudio.setText(audio == null ? "Choose audio" : "Replace audio");
        chooseLyrics.setText(local ? "Replace" : "Open LRC");
        fileRow.setVisibility(local ? VISIBLE : GONE);
        song.setVisibility(local ? GONE : VISIBLE);
        offline.setVisibility(local ? VISIBLE : GONE);
        versions.setVisibility(lyrics == null ? VISIBLE : GONE);
        versions.setText(choice != null ? "Change version" : "Compare versions");
        submit.setVisibility(local && audio == null ? GONE : VISIBLE);
        quickRow.setVisibility(audio == null ? GONE : VISIBLE);
        findOnly.setVisibility(audio != null && !local ? VISIBLE : GONE);
        submit.setText(audio == null && lyrics == null ? "Find lyrics" : "Sync lyrics");
        updateReset();
    }

    private void updateReset() {
        reset.setVisibility(
                audio != null
                                || lyrics != null
                                || choice != null
                                || pending != null
                                || song.length() > 0
                        ? VISIBLE
                        : GONE);
    }

    private void clearResult() {
        if (restoring) return;
        pending = null;
        deferredSave = null;
        SyncService.clearFinished(this);
        lastRendered = null;
        result.setVisibility(GONE);
        status.setVisibility(GONE);
        waveform.setVisibility(VISIBLE);
    }

    private void message(String text, boolean error) {
        status.setTextColor(error ? ERROR : MUTED);
        status.setText(text);
        status.setVisibility(VISIBLE);
        scrollToBottom();
    }

    private void scrollToBottom() {
        scroll.post(() -> scroll.smoothScrollTo(0, scroll.getChildAt(0).getBottom()));
    }

    private void setBusy(String label) {
        cancel.setVisibility(GONE);
        busy = label != null;
        for (View input : inputs) input.setEnabled(!busy);
        submit.setAlpha(busy ? 0.55f : 1f);
        if (busy) {
            status.setVisibility(GONE);
            waveform.setVisibility(GONE);
            progressLabel.setText(label);
            bar.setIndeterminate(true);
            elapsed.setBase(SystemClock.elapsedRealtime());
            elapsed.start();
            progress.setVisibility(VISIBLE);
            scrollToBottom();
        } else {
            elapsed.stop();
            progress.setVisibility(GONE);
            waveform.setVisibility(result.getVisibility() == VISIBLE ? GONE : VISIBLE);
        }
    }

    private void openFile(int request) {
        // Many providers use a generic MIME type for LRC or MP3 files.
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        if (request == BATCH) intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        launchPicker(intent, request);
    }

    private void updateLocation(TextView location) {
        location.setText(autoSave.isChecked() ? "Save to Downloads/SyncYoLyrics"
                : "Choose a folder and filename when the LRC is ready.");
    }

    private void promptForDestination() {
        if (!resumed || busy || pending == null || isFinishing()) return;
        SharedPreferences prefs = getSharedPreferences("sync", MODE_PRIVATE);
        if (!prefs.getBoolean("prompt", false)) return;
        // Consume once so canceling the picker leaves the Save as button available.
        prefs.edit().remove("prompt").apply();
        if (!autoSave.isChecked() && prefs.getBoolean("review", false)) return;
        chooseDestination();
    }

    private void chooseDestination() {
        if (pending == null || busy) return;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE);
        // A text/plain MIME type can make providers append .txt to the LRC name.
        intent.setType(LrcStorage.mimeType());
        intent.putExtra(Intent.EXTRA_TITLE, outputName());
        launchPicker(intent, SAVE);
    }

    private String outputName() {
        if (audio != null && matchName.isChecked())
            return LyricsClient.audioStem(audioName.getText().toString()) + ".lrc";
        if (adjustmentMs == 0) return pending.filename;
        return pending.filename.substring(0, pending.filename.length() - 4) + ".adjusted.lrc";
    }

    private void adjust(int step) {
        if (pending == null || busy) return;
        adjustmentMs += step;
        adjustment.setText(adjustmentMs == 0 ? "0.0 s" :
                String.format(Locale.ROOT, "%+.1f s", adjustmentMs / 1000.0));
        save.setText(adjustmentMs == 0 ? "Save as…" : "Save adjusted LRC");
        save.setVisibility(VISIBLE);
    }

    private void launchPicker(Intent intent, int request) {
        try {
            startActivityForResult(intent, request);
        } catch (ActivityNotFoundException | SecurityException e) {
            message("Could not open the system file picker. Try again.", true);
        }
    }

    @Override
    protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if (request == BATCH) {
            if (code == RESULT_OK && data != null) confirmBatch(data);
            return;
        }
        if (request != PICK_MP3 && request != PICK_LRC && request != SAVE) return;
        if (code != RESULT_OK || data == null || data.getData() == null) {
            if (request == SAVE) message("Save canceled. You can try again.", false);
            return;
        }
        Uri uri = data.getData();
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            message("Choose a file from a document provider.", true);
            return;
        }
        if (request == SAVE) writeResult(uri);
        else loadSelection(uri, request == PICK_MP3);
    }

    private void loadSelection(Uri uri, boolean recording) {
        runJob(
                "Opening file…",
                () -> {
                    ContentResolver resolver = getContentResolver();
                    LyricsClient.Document file = new LyricsClient.Document(resolver, uri);
                    RecordingInfo info = recording ? recordingInfo(this, file) : null;
                    if (!recording && !file.name.toLowerCase(Locale.ROOT).endsWith(".lrc")) {
                        String type = resolver.getType(uri);
                        if (!"application/lrc".equals(type)
                                && !"application/x-lrc".equals(type)
                                && !"text/lrc".equals(type))
                            throw new IOException("Choose an LRC file.");
                    }
                    String size =
                            file.size < 0
                                    ? ""
                                    : Formatter.formatShortFileSize(this, file.size) + " · ";
                    return () -> {
                        clearResult();
                        if (recording) {
                            if (audio != null) choice = null;
                            audio = uri;
                            String entered = song.getText().toString().trim();
                            if (entered.isEmpty() || entered.equals(suggestedQuery))
                                song.setText(info.query);
                            suggestedQuery = info.query;
                            durationMs = info.durationMs;
                            audioName.setText(file.name);
                            audioHint.setText(size + UPLOAD_NOTICE);
                        } else {
                            choice = null;
                            lyrics = uri;
                            lyricsName.setText(file.name);
                        }
                        refreshInputs();
                    };
                });
    }

    static final class RecordingInfo {
        String query = "";
        long durationMs;
    }

    static RecordingInfo recordingInfo(android.content.Context context, LyricsClient.Document file)
            throws IOException {
        ContentResolver resolver = context.getContentResolver();
        RecordingInfo info = new RecordingInfo();
        String name = file.name.toLowerCase(Locale.ROOT);
        String type = resolver.getType(file.uri);
        boolean mp3 =
                name.endsWith(".mp3") || "audio/mpeg".equals(type) || "audio/mp3".equals(type);
        String title = null;
        String artist = null;
        // A messaging app may append .mpeg and report an MP3 as video/mpeg.
        MediaMetadataRetriever tags = new MediaMetadataRetriever();
        try {
            tags.setDataSource(context, file.uri);
            String detected = tags.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
            mp3 |= "audio/mpeg".equals(detected) || "audio/mp3".equals(detected);
            title = tags.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
            artist = tags.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
            String duration = tags.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (duration != null) info.durationMs = Math.max(0, Long.parseLong(duration));
        } catch (RuntimeException ignored) {
            // Some providers expose only a stream, without a seekable descriptor.
        } finally {
            tags.release();
        }
        if (!mp3 && name.endsWith(".mpeg")) {
            try (java.io.InputStream stream = resolver.openInputStream(file.uri)) {
                if (stream != null) {
                    int a = stream.read(), b = stream.read(), c = stream.read();
                    mp3 = (a == 'I' && b == 'D' && c == '3')
                            || (a == 255 && b >= 0 && (b & 0xe6) == 0xe2 && c >= 0 && (c & 0xf0) != 0xf0);
                }
            }
        }
        if (!mp3 && !name.matches(".+\\.(m4a|wav|flac|ogg|oga|aac|opus)"))
            throw new IOException("Choose MP3, M4A, WAV, FLAC, Ogg, Opus or AAC audio.");
        if (title != null && !title.trim().isEmpty()) {
            info.query = (title.trim() + " " + (artist == null ? "" : artist.trim())).trim();
        } else
            info.query =
                    LyricsClient.audioStem(file.name)
                            .replaceFirst("^\\d{1,3}[._ -]+", "")
                            .replace('_', ' ')
                            .trim();
        return info;
    }

    private String languageLabel() {
        return language.isEmpty()
                ? "Auto language"
                : language.equals("mixed")
                        ? "Multilingual"
                        : "Voice · " + language.toUpperCase(Locale.ROOT);
    }

    private void chooseLanguage() {
        String[] codes = {
            "", "mixed", "en", "es", "fr", "de", "pt", "it", "hi", "ta", "te", "ml", "kn", "bn",
            "mr", "ur", "ja", "ko", "zh", "ar", "ru", "id", "tr"
        };
        String[] names = {
            "Auto",
            "Multilingual · detect each Quick clip",
            "English",
            "Spanish",
            "French",
            "German",
            "Portuguese",
            "Italian",
            "Hindi",
            "Tamil",
            "Telugu",
            "Malayalam",
            "Kannada",
            "Bengali",
            "Marathi",
            "Urdu",
            "Japanese",
            "Korean",
            "Chinese",
            "Arabic",
            "Russian",
            "Indonesian",
            "Turkish"
        };
        new AlertDialog.Builder(this)
                .setTitle("Singing language")
                .setItems(
                        names,
                        (d, i) -> {
                            language = codes[i];
                            languageButton.setText(languageLabel());
                            getSharedPreferences("sync", MODE_PRIVATE)
                                    .edit()
                                    .putString("language", language)
                                    .apply();
                        })
                .show();
    }

    private void confirmBatch(Intent intent) {
        ArrayList<Uri> items = new ArrayList<>();
        android.content.ClipData clip = intent.getClipData();
        if (clip == null && intent.getData() != null) items.add(intent.getData());
        if (clip != null)
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null && !items.contains(uri)) items.add(uri);
            }
        if (items.isEmpty() || items.size() > 10) {
            message("Choose 1–10 audio files for a batch.", true);
            return;
        }
        for (Uri uri : items)
            if (!"content".equals(uri.getScheme())) {
                message("Choose files from a document provider.", true);
                return;
            }
        new AlertDialog.Builder(this)
                .setTitle("Sync " + items.size() + " recordings?")
                .setMessage(
                        "Upload one at a time and find lyrics from each file’s tags or filename. "
                                + "Results go to private History. "
                                + (autoSave.isChecked()
                                        ? "Auto-save is on."
                                        : "Open History to save individual files."))
                .setNegativeButton("Cancel", null)
                .setPositiveButton(
                        "Start batch",
                        (d, i) -> {
                            queue = items;
                            clearResult();
                            requestTransfer();
                        })
                .show();
    }

    private void openHistory() {
        runJob(
                "Reading history…",
                () -> {
                    List<String> ids = LrcStorage.history(this);
                    String[] labels = new String[ids.size()];
                    for (int i = 0; i < ids.size(); i++)
                        labels[i] = LrcStorage.summary(this, ids.get(i));
                    return () -> {
                        AlertDialog.Builder dialog =
                                new AlertDialog.Builder(this)
                                        .setTitle("History · Last 12 results")
                                        .setNegativeButton("Close", null)
                                        .setNeutralButton(
                                                "Clear history",
                                                (d, n) ->
                                                        new AlertDialog.Builder(this)
                                                                .setMessage(
                                                                        "Remove private history and"
                                                                            + " cached results?"
                                                                            + " Your exported files"
                                                                            + " stay where you"
                                                                            + " saved them.")
                                                                .setNegativeButton("Cancel", null)
                                                                .setPositiveButton(
                                                                        "Clear",
                                                                        (a, b) ->
                                                                                runJob(
                                                                                        "Clearing…",
                                                                                        () -> {
                                                                                            LrcStorage
                                                                                                    .clearHistory(
                                                                                                            this);
                                                                                            return () ->
                                                                                                    message(
                                                                                                            "History"
                                                                                                                + " cleared.",
                                                                                                            false);
                                                                                        }))
                                                                .show());
                        if (ids.isEmpty())
                            dialog.setMessage(
                                    "New results appear here. Audio is never saved in History.");
                        else
                            dialog.setItems(
                                    labels,
                                    (d, n) ->
                                            runJob(
                                                    "Opening result…",
                                                    () -> {
                                                        LyricsClient.Result r =
                                                                LrcStorage.read(this, ids.get(n));
                                                        return () -> {
                                                            clearResult();
                                                            showResult(r);
                                                            message(
                                                                    audio == null
                                                                            ? "Save or edit this"
                                                                                  + " LRC offline."
                                                                                  + " To listen,"
                                                                                  + " select audio"
                                                                                  + " before"
                                                                                  + " opening"
                                                                                  + " History."
                                                                            : "Preview uses the"
                                                                                  + " currently"
                                                                                  + " selected"
                                                                                  + " audio.",
                                                                    false);
                                                        };
                                                    }));
                        dialog.show();
                    };
                });
    }

    private void compareVersions() {
        String query = song.getText().toString().trim();
        if (query.isEmpty()) {
            message("Enter a song title and artist.", true);
            return;
        }
        runJob(
                "Finding timed versions…",
                () -> {
                    List<CatalogMatch> found =
                            LyricsClient.versions(query, durationMs, (s, p) -> {});
                    String[] names = new String[found.size()];
                    for (int i = 0; i < names.length; i++) names[i] = found.get(i).description();
                    return () ->
                            new AlertDialog.Builder(this)
                                    .setTitle("Choose a timed version")
                                    .setItems(
                                            names,
                                            (d, i) -> {
                                                String base =
                                                        audio == null
                                                                ? LyricsClient.stem(query)
                                                                : LyricsClient.audioStem(
                                                                        audioName
                                                                                .getText()
                                                                                .toString());
                                                LyricsClient.Result r =
                                                        found.get(i).result(base, null);
                                                clearResult();
                                                choice = r.content;
                                                lyricsName.setText(names[i]);
                                                refreshInputs();
                                                showResult(r);
                                                message(
                                                        "Version selected. Preview locally or sync"
                                                            + " this version against your audio.",
                                                        false);
                                            })
                                    .setNegativeButton("Cancel", null)
                                    .show();
                });
    }

    private void editLocal() {
        if (pending != null) {
            openStudio();
            return;
        }
        runJob(
                "Opening offline…",
                () -> {
                    byte[] bytes =
                            choice != null
                                    ? choice
                                    : LyricsClient.localLyrics(getContentResolver(), lyrics);
                    String file = "lyrics.lrc";
                    if (audio != null)
                        file =
                                LyricsClient.audioStem(
                                                new LyricsClient.Document(
                                                                getContentResolver(), audio)
                                                        .name)
                                        + ".lrc";
                    else if (lyrics != null)
                        file = new LyricsClient.Document(getContentResolver(), lyrics).name;
                    final String output = file;
                    return () -> {
                        showResult(
                                new LyricsClient.Result(
                                        bytes,
                                        "Local timing",
                                        "Editing on this device.",
                                        false,
                                        output));
                        openStudio();
                    };
                });
    }

    private void openStudio() {
        LyricsClient.Result r = pending;
        if (r == null) return;
        int shift = adjustmentMs;
        String recordingName = audioName.getText().toString();
        runJob(
                "Preparing timeline…",
                () -> {
                    Timeline timeline = new Timeline(r.content, r.marks, shift);
                    return () -> {
                        studio =
                                new Studio(
                                        this,
                                        audio,
                                        timeline,
                                        (content, marks) -> {
                                            String file =
                                                    audio == null
                                                            ? r.filename
                                                            : LyricsClient.audioStem(recordingName)
                                                                    + ".lrc";
                                            LyricsClient.Result editResult =
                                                    new LyricsClient.Result(
                                                            content,
                                                            "Timing applied",
                                                            "Save a copy to keep your changes.",
                                                            false,
                                                            file,
                                                            marks);
                                            SyncService.clearFinished(this);
                                            showResult(editResult);
                                            worker.execute(
                                                    () -> LrcStorage.remember(this, editResult));
                                            message(
                                                    "Edited locally. Choose Save as… to export.",
                                                    false);
                                        });
                        studio.show();
                    };
                });
    }

    private void fetch(boolean withoutUpload) {
        if (busy) return;
        lookupOnly = withoutUpload;
        String query = lyrics == null ? song.getText().toString().trim() : "";
        if ((lyrics != null || choice != null) && audio == null) {
            editLocal();
            return;
        }
        if (lyrics == null && choice == null && query.isEmpty()) {
            message("Enter the song title and artist, or open an LRC.", true);
            return;
        }
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(song.getWindowToken(), 0);
        song.clearFocus();
        clearResult();
        requestTransfer();
    }

    private void requestTransfer() {
        String permission = null;
        if (Build.VERSION.SDK_INT >= 33) permission = Manifest.permission.POST_NOTIFICATIONS;
        else if (Build.VERSION.SDK_INT < 29 && autoSave.isChecked()) {
            permission = Manifest.permission.WRITE_EXTERNAL_STORAGE;
        }
        if (permission != null && checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
                && !getSharedPreferences("sync", MODE_PRIVATE).getBoolean("asked", false)) {
            getSharedPreferences("sync", MODE_PRIVATE).edit().putBoolean("asked", true).apply();
            requestPermissions(new String[]{permission}, SYNC_PERMISSION);
            return;
        }
        startTransfer();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request != SYNC_PERMISSION) return;
        // Declining notifications still allows a foreground transfer.
        if (resumed) startTransfer();
        else startWhenResumed = true;
    }

    private void startTransfer() {
        startWhenResumed = false;
        try {
            if (queue != null) {
                ArrayList<Uri> selected = queue;
                queue = null;
                SyncService.start(
                        this,
                        selected.get(0),
                        null,
                        "",
                        quick.isChecked(),
                        0,
                        null,
                        language,
                        selected);
            } else
                SyncService.start(
                        this,
                        lookupOnly ? null : audio,
                        lyrics,
                        song.getText().toString().trim(),
                        quick.isChecked(),
                        durationMs,
                        choice,
                        language,
                        null);
        } catch (IllegalStateException | SecurityException failure) {
            message("Could not start background sync. Try again with the app open.", true);
        }
    }

    @Override
    public void render(SyncService.Job job) {
        if (job.stage != null) {
            if (!busy) setBusy(job.stage);
            cancel.setVisibility(VISIBLE);
            elapsed.setBase(job.started);
            bar.setIndeterminate(job.percent < 0);
            if (job.percent >= 0) bar.setProgress(job.percent);
            progressLabel.setText(
                    job.percent < 0 ? job.stage : job.stage + " · " + job.percent + "%");
            return;
        }
        if (lastRendered == job) return;
        lastRendered = job;
        setBusy(null);
        if (job.result != null) {
            if (audio == null && job.audio != null) {
                audio = job.audio;
                audioName.setText(job.result.filename);
                audioHint.setText(UPLOAD_NOTICE);
                refreshInputs();
            }
            showResult(job.result);
            if (job.saved) save.setText("Save a copy");
        }
        message(job.message, job.result == null && !job.batch && !job.canceled);
        promptForDestination();
    }

    private void showResult(LyricsClient.Result fetched) {
        pending = fetched;
        matchName.setVisibility(audio == null ? GONE : VISIBLE);
        updateReset();
        adjustmentMs = 0;
        adjustment.setText("0.0 s");
        title.setText(fetched.title);
        title.setTextColor(fetched.tentative ? AMBER : MINT);
        detail.setText(fetched.detail);
        save.setText(fetched.tentative ? "Save tentative LRC as…" : "Save as…");
        save.setVisibility(VISIBLE);
        result.setVisibility(VISIBLE);
        waveform.setVisibility(GONE);
        scrollToBottom();
    }

    private void writeResult(Uri uri) {
        LyricsClient.Result current = pending;
        // A document picker can return before a large retry file is restored.
        if (current == null && busy) {
            deferredSave = uri;
            return;
        }
        if (current == null) {
            message("The previous result expired. Run the search or sync again.", true);
            return;
        }
        int offset = adjustmentMs;
        runJob("Saving LRC…", () -> {
            try (OutputStream stream = getContentResolver().openOutputStream(uri, "wt")) {
                if (stream == null) throw new IOException();
                stream.write(LrcTiming.adjust(current.content, offset));
            } catch (IOException | SecurityException e) {
                throw new IOException("Could not save the LRC. Try a different folder.", e);
            }
            return () -> {
                SyncService.clearFinished(this);
                lastRendered = null;
                save.setText("Save a copy");
                message("LRC saved.", false);
            };
        });
    }

    // The worker returns the UI action to run after the operation succeeds.
    private interface Job {
        Runnable run() throws IOException;
    }

    private void runJob(String label, Job job) {
        setBusy(label);
        worker.execute(
                () -> {
                    Runnable action;
                    try {
                        action = job.run();
                    } catch (IOException e) {
                        String reason = e.getMessage();
                        action =
                                () ->
                                        message(
                                                reason == null
                                                        ? "Could not finish. Try again."
                                                        : reason,
                                                true);
                    } catch (RuntimeException e) {
                        action =
                                () ->
                                        message(
                                                "Could not access the file or server. Try again.",
                                                true);
                    }
                    Runnable complete = action;
                    runOnUiThread(
                            () -> {
                                if (isDestroyed() || isFinishing()) return;
                                setBusy(null);
                                complete.run();
                            });
                });
    }

    @Override
    protected void onStart() {
        super.onStart();
        SyncService.attach(this);
    }

    @Override
    protected void onStop() {
        SyncService.detach(this);
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (startWhenResumed) startTransfer();
        else promptForDestination();
    }

    @Override
    protected void onPause() {
        if (studio != null) studio.pause();
        resumed = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (studio != null) studio.dismiss();
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putParcelable("audio", audio);
        out.putLong("durationMs", durationMs);
        out.putBoolean("lookupOnly", lookupOnly);
        out.putParcelable("lyrics", lyrics);
        out.putString("audioName", audioName.getText().toString());
        out.putString("audioHint", audioHint.getText().toString());
        out.putString("lyricsName", lyricsName.getText().toString());
        out.putString("song", song.getText().toString());
        out.putString("suggestedQuery", suggestedQuery);
        if (choice != null && choice.length <= 64 * 1024) out.putByteArray("choice", choice);
        if (queue != null) out.putParcelableArrayList("queue", queue);
        out.putBoolean("quick", quick.isChecked());
        // The system may reclaim this activity while its document picker is open.
        // Never put the recording or an oversized response in the state bundle.
        if (pending != null && pending.content.length <= 256 * 1024) {
            out.putByteArray("content", pending.content);
            out.putString("title", pending.title);
            out.putString("detail", pending.detail);
            out.putString("filename", pending.filename);
            out.putBoolean("tentative", pending.tentative);
            out.putString("marks", pending.marks);
            out.putInt("adjustment", adjustmentMs);
        }
    }

    private void restoreInputs(Bundle state) {
        audio = state.getParcelable("audio");
        durationMs = state.getLong("durationMs");
        lookupOnly = state.getBoolean("lookupOnly");
        lyrics = state.getParcelable("lyrics");
        audioName.setText(state.getString("audioName"));
        audioHint.setText(state.getString("audioHint"));
        lyricsName.setText(state.getString("lyricsName"));
        song.setText(state.getString("song"));
        suggestedQuery = state.getString("suggestedQuery", "");
        choice = state.getByteArray("choice");
        queue = state.getParcelableArrayList("queue");
        quick.setChecked(state.getBoolean("quick", true));
        byte[] content = state.getByteArray("content");
        if (content != null) {
            showResult(
                    new LyricsClient.Result(
                            content,
                            state.getString("title"),
                            state.getString("detail"),
                            state.getBoolean("tentative"),
                            state.getString("filename"),
                            state.getString("marks", "")));
            if (state.getInt("adjustment") != 0) adjust(state.getInt("adjustment"));
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private GradientDrawable outline(int color, int stroke) {
        GradientDrawable background = shape(color, 14);
        background.setStroke(dp(1), stroke);
        return background;
    }

    private RippleDrawable ripple(GradientDrawable background) {
        return new RippleDrawable(ColorStateList.valueOf(0x3694a8bd), background, shape(Color.WHITE, 26));
    }

    private Button button(String text, int color, int background, View.OnClickListener action) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTextColor(color);
        button.setText(text);
        button.setGravity(Gravity.CENTER);
        button.setMinWidth(dp(48));
        button.setMinHeight(dp(48));
        button.setStateListAnimator(null);
        button.setBackground(ripple(shape(background, 26)));
        button.setPadding(dp(12), dp(8), dp(12), dp(8));
        button.setOnClickListener(action);
        return button;
    }

    private TextView label(String text, int size, int color, boolean bold) {
        TextView label = new TextView(this);
        label.setTextColor(color);
        label.setTextSize(size);
        label.setText(text);
        if (bold) label.setTypeface(Typeface.DEFAULT_BOLD);
        return label;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private LinearLayout card() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable background = shape(SURFACE, 20);
        background.setStroke(dp(1), BORDER);
        panel.setBackground(background);
        panel.setPadding(dp(18), dp(16), dp(18), dp(16));
        return panel;
    }

    private void add(LinearLayout parent, View child, int marginTop) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        params.topMargin = dp(marginTop);
        parent.addView(child, params);
    }

    private void expand(LinearLayout parent, View child) {
        parent.addView(child, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
    }

    private final class Waveform extends View {
        private final int[] bars;
        private final boolean icon;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Waveform(boolean icon) {
            super(MainActivity.this);
            this.icon = icon;
            bars = icon ? new int[]{12, 36, 56, 26, 15} : new int[]{
                    6, 10, 19, 12, 24, 34, 18, 10, 16, 8, 20, 35, 48, 30, 54, 39, 17,
                    28, 15, 9, 6, 12, 18, 30, 46, 23, 40, 29, 17, 23, 15, 9, 22, 34,
                    55, 40, 28, 42, 24, 12, 20, 10, 6, 11, 18, 26, 14, 20, 9, 5};
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int inset = icon ? dp(9) : 0;
            float step = (getWidth() - 2f * inset) / bars.length;
            float center = getHeight() / 2f;
            paint.setStrokeWidth(step * 0.52f);
            for (int i = 0; i < bars.length; i++) {
                paint.setColor(icon ? 0xff08251f : i < 30 ? MINT : LILAC);
                float half = bars[i] * (center - inset) / 60f;
                float x = inset + (i + 0.5f) * step;
                canvas.drawLine(x, center - half, x, center + half, paint);
            }
        }
    }
}
