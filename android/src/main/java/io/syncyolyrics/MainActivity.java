package io.syncyolyrics;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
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
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static android.view.View.GONE;
import static android.view.View.VISIBLE;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

public final class MainActivity extends Activity {
    private static final int PICK_MP3 = 1, PICK_LRC = 2, SAVE = 3;
    private static final int BACKGROUND = 0xff0d1017, SURFACE = 0xff191d29, BORDER = 0xff373e50;
    private static final int TEXT = 0xfff6f7fc, MUTED = 0xffb0b9cf, MINT = 0xff77f1cf;
    private static final int LILAC = 0xffc1b5ff, AMBER = 0xffffcf83, ERROR = 0xffffada6;
    private static final String UPLOAD_NOTICE = "Sync sends this MP3 to the server.";

    // Waking the service must never delay a file read or upload.
    private final ExecutorService worker = Executors.newFixedThreadPool(2);
    private Uri audio, lyrics;
    private LyricsClient.Result pending;
    private boolean warmingStarted, busy, resumed, autoSave;

    private ScrollView scroll;
    private View waveform;
    private LinearLayout fileRow, quickRow, progress, result;
    private TextView audioName, audioHint, lyricsName, progressLabel, title, detail, status;
    private EditText song;
    private Switch quick;
    private Chronometer elapsed;
    private Button reset, chooseAudio, chooseLyrics, removeLyrics, submit, save;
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
        scroll.addView(page, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        buildHeader(page);
        buildRecording(page);
        buildLyrics(page);
        buildActions(page);
        setContentView(scroll);
        inputs = new View[]{reset, chooseAudio, chooseLyrics, removeLyrics, song, quick, submit, save};
        if (state != null) restoreInputs(state);
        refreshInputs();
    }

    private void buildHeader(LinearLayout page) {
        LinearLayout header = row();
        View icon = new Waveform(true);
        icon.setBackground(shape(MINT, 13));
        header.addView(icon, dp(40), dp(40));
        TextView name = label("SyncYoLyrics", 23, TEXT, true);
        name.setPadding(dp(10), 0, 0, 0);
        expand(header, name);
        reset = button("Reset", MINT, Color.TRANSPARENT, v -> {
            audio = lyrics = null;
            song.setText("");
            quick.setChecked(true);
            clearResult();
            refreshInputs();
        });
        header.addView(reset);
        add(page, header, 0);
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
        chooseAudio = button("Choose MP3", 0xff25223d, 0xfff1eeff, v -> openFile(PICK_MP3));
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
            fetch();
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
        fileRow = row();
        lyricsName = label("", 15, TEXT, false);
        lyricsName.setMaxLines(2);
        lyricsName.setEllipsize(TextUtils.TruncateAt.END);
        expand(fileRow, lyricsName);
        removeLyrics = button("Remove", MUTED, Color.TRANSPARENT, v -> {
            lyrics = null;
            clearResult();
            refreshInputs();
        });
        fileRow.addView(removeLyrics);
        add(panel, fileRow, 8);
        add(page, panel, 16);
    }

    private void buildActions(LinearLayout page) {
        quickRow = row();
        LinearLayout explanation = new LinearLayout(this);
        explanation.setOrientation(LinearLayout.VERTICAL);
        explanation.setPadding(0, 0, dp(12), 0);
        add(explanation, label("Quick sync", 16, TEXT, true), 0);
        add(explanation, label("Check short sections first. Scan the full track if needed.", 13, MUTED, false), 3);
        expand(quickRow, explanation);
        quick = new Switch(this);
        quick.setContentDescription("Quick sync");
        quick.setChecked(true);
        quick.setMinHeight(dp(48));
        quick.setOnCheckedChangeListener((view, checked) -> clearResult());
        quickRow.addView(quick);
        add(page, quickRow, 18);

        submit = button("Find lyrics", 0xff08251f, MINT, v -> fetch());
        submit.setMinHeight(dp(52));
        add(page, submit, 18);

        progress = card();
        LinearLayout row = row();
        progressLabel = label("", 15, TEXT, true);
        expand(row, progressLabel);
        elapsed = new Chronometer(this);
        elapsed.setTextColor(MUTED);
        elapsed.setPadding(dp(8), 0, 0, 0);
        row.addView(elapsed);
        add(progress, row, 0);
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        bar.setIndeterminateTintList(ColorStateList.valueOf(MINT));
        add(progress, bar, 8);
        progress.setVisibility(GONE);
        add(page, progress, 16);

        result = card();
        title = label("", 23, MINT, true);
        detail = label("", 14, MUTED, false);
        save = button("Save LRC", MINT, SURFACE, v -> chooseDestination());
        save.setBackground(ripple(outline(SURFACE, MUTED)));
        add(result, title, 0);
        add(result, detail, 8);
        add(result, save, 14);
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
            audioHint.setText("Add an MP3 to correct lyric timing.");
        }
        chooseAudio.setText(audio == null ? "Choose MP3" : "Replace MP3");
        chooseLyrics.setText(lyrics == null ? "Open LRC" : "Replace");
        fileRow.setVisibility(lyrics == null ? GONE : VISIBLE);
        song.setVisibility(lyrics == null ? VISIBLE : GONE);
        quickRow.setVisibility(audio == null ? GONE : VISIBLE);
        submit.setText(audio == null && lyrics == null ? "Find lyrics" : "Sync lyrics");
        updateReset();
    }

    private void updateReset() {
        reset.setVisibility(audio != null || lyrics != null || song.length() > 0 ? VISIBLE : GONE);
    }

    private void clearResult() {
        pending = null;
        autoSave = false;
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
        busy = label != null;
        for (View input : inputs) input.setEnabled(!busy);
        submit.setAlpha(busy ? 0.55f : 1f);
        if (busy) {
            status.setVisibility(GONE);
            waveform.setVisibility(GONE);
            progressLabel.setText(label);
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
        launchPicker(intent, request);
    }

    private void chooseDestination() {
        if (pending == null || busy) return;
        autoSave = false;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE);
        // A text/plain MIME type can make providers append .txt to the LRC name.
        intent.setType("application/octet-stream");
        intent.putExtra(Intent.EXTRA_TITLE, pending.filename);
        launchPicker(intent, SAVE);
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
        if (request != PICK_MP3 && request != PICK_LRC && request != SAVE) return;
        if (code != RESULT_OK || data == null || data.getData() == null) {
            if (request == SAVE) message("Save canceled. You can save again below.", false);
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
        runJob("Opening file…", () -> {
            ContentResolver resolver = getContentResolver();
            LyricsClient.Document file = new LyricsClient.Document(resolver, uri);
            String extension = recording ? ".mp3" : ".lrc";
            if (!file.name.toLowerCase(Locale.ROOT).endsWith(extension)) {
                String type = resolver.getType(uri);
                boolean recognized = recording ? "audio/mpeg".equals(type) || "audio/mp3".equals(type)
                        : "application/x-lrc".equals(type) || "text/lrc".equals(type);
                if (!recognized) throw new IOException("Choose a " + extension + " file.");
            }
            String size = file.size < 0 ? "" : Formatter.formatShortFileSize(this, file.size) + " · ";
            return () -> {
                clearResult();
                if (recording) {
                    audio = uri;
                    audioName.setText(file.name);
                    audioHint.setText(size + UPLOAD_NOTICE);
                    if (!warmingStarted) {
                        warmingStarted = true;
                        worker.execute(LyricsClient::warmUp);
                    }
                } else {
                    lyrics = uri;
                    lyricsName.setText(file.name);
                }
                refreshInputs();
            };
        });
    }

    private void fetch() {
        if (busy) return;
        String query = lyrics == null ? song.getText().toString().trim() : "";
        if (lyrics != null && audio == null) {
            message("Choose the MP3 that goes with this LRC.", true);
            return;
        }
        if (lyrics == null && query.isEmpty()) {
            message("Enter the song title and artist, or open an LRC.", true);
            return;
        }
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(song.getWindowToken(), 0);
        song.clearFocus();
        clearResult();
        boolean quickSync = quick.isChecked();
        String label = audio == null ? "Searching for lyrics…" : "Sending MP3 and syncing lyrics…";
        runJob(label, () -> {
            LyricsClient.Result fetched = LyricsClient.fetch(getContentResolver(), audio, lyrics, query, quickSync);
            return () -> {
                showResult(fetched);
                autoSave = !fetched.tentative;
                if (resumed && autoSave) chooseDestination();
            };
        });
    }

    private void showResult(LyricsClient.Result fetched) {
        pending = fetched;
        title.setText(fetched.title);
        title.setTextColor(fetched.tentative ? AMBER : MINT);
        detail.setText(fetched.detail);
        save.setText(audio == null ? "Save LRC" : fetched.tentative ? "Save tentative LRC" : "Save corrected LRC");
        save.setVisibility(VISIBLE);
        result.setVisibility(VISIBLE);
        waveform.setVisibility(GONE);
        scrollToBottom();
    }

    private void writeResult(Uri uri) {
        LyricsClient.Result current = pending;
        if (current == null) {
            message("The previous result expired. Run the search or sync again.", true);
            return;
        }
        runJob("Saving LRC…", () -> {
            try (OutputStream stream = getContentResolver().openOutputStream(uri, "wt")) {
                if (stream == null) throw new IOException();
                stream.write(current.content);
            } catch (IOException | SecurityException e) {
                throw new IOException("Could not save the LRC. Try a different folder.", e);
            }
            return () -> {
                pending = null;
                save.setVisibility(GONE);
                message("Saved " + current.filename, false);
            };
        });
    }

    // The worker returns the UI action to run after the operation succeeds.
    private interface Job {
        Runnable run() throws IOException;
    }

    private void runJob(String label, Job job) {
        setBusy(label);
        worker.execute(() -> {
            Runnable action;
            try {
                action = job.run();
            } catch (IOException e) {
                String reason = e.getMessage();
                action = () -> message(reason == null ? "Could not finish. Try again." : reason, true);
            } catch (RuntimeException e) {
                action = () -> message("Could not access the file or server. Try again.", true);
            }
            Runnable complete = action;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                setBusy(null);
                complete.run();
            });
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (autoSave) chooseDestination();
    }

    @Override
    protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putParcelable("audio", audio);
        out.putParcelable("lyrics", lyrics);
        out.putString("audioName", audioName.getText().toString());
        out.putString("audioHint", audioHint.getText().toString());
        out.putString("lyricsName", lyricsName.getText().toString());
        out.putString("song", song.getText().toString());
        out.putBoolean("quick", quick.isChecked());
        // The system may reclaim this activity while its document picker is open.
        // Never put the recording or an oversized response in the state bundle.
        if (pending != null && pending.content.length <= 256 * 1024) {
            out.putByteArray("content", pending.content);
            out.putString("title", pending.title);
            out.putString("detail", pending.detail);
            out.putString("filename", pending.filename);
            out.putBoolean("tentative", pending.tentative);
        }
    }

    private void restoreInputs(Bundle state) {
        audio = state.getParcelable("audio");
        lyrics = state.getParcelable("lyrics");
        audioName.setText(state.getString("audioName"));
        audioHint.setText(state.getString("audioHint"));
        lyricsName.setText(state.getString("lyricsName"));
        song.setText(state.getString("song"));
        quick.setChecked(state.getBoolean("quick", true));
        byte[] content = state.getByteArray("content");
        if (content != null) {
            showResult(new LyricsClient.Result(content, state.getString("title"), state.getString("detail"),
                    state.getBoolean("tentative"), state.getString("filename")));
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
