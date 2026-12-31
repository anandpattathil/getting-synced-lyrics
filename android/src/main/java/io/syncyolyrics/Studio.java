package io.syncyolyrics;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableString;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Locale;
import java.util.TreeMap;

/** Local playback only. Editing never sends audio, and changes are committed explicitly. */
final class Studio extends Dialog {
    interface Apply {
        void accept(byte[] content, String marks);
    }

    private static final int BG = 0xff0d1017,
            PANEL = 0xff202537,
            MINT = 0xff77f1cf,
            TEXT = 0xfff6f7fc,
            MUTED = 0xffb0b9cf,
            LILAC = 0xffc1b5ff;
    private final Activity host;
    private final Timeline track;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ListView list;
    private final Rows rows = new Rows();
    private final TextView info, time;
    private final SeekBar seek;
    private final Button play, tap, target, step, listen;
    private MediaPlayer player;
    private boolean ready, seeking;
    private int active = -1, activeWord = -1, selected, end, amount = 50;
    private int scope = 0; // 0 song, 1 line, 2 range, 3 tap each word
    private int nextWord;
    private long[] wordTimes;
    private String[] words;
    private final TreeMap<Integer, Long> taps = new TreeMap<>();

    Studio(Activity host, Uri audio, Timeline timeline, Apply apply) {
        super(host, android.R.style.Theme_Material_NoActionBar);
        this.host = host;
        track = timeline;
        setOwnerActivity(host);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout page = new LinearLayout(host);
        page.setFitsSystemWindows(true);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(BG);
        page.setPadding(dp(12), dp(10), dp(12), dp(12));
        LinearLayout top = row(page);
        action(top, "Close", PANEL, v -> cancel());
        TextView title = text("Timing studio", 17, TEXT);
        title.setGravity(Gravity.CENTER);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(title, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.6f));
        action(
                top,
                "Apply",
                MINT,
                v -> {
                    StringBuilder marks = new StringBuilder();
                    for (int i = 0; i < track.size(); i++)
                        if (track.marks[i] != 0) {
                            if (marks.length() > 0) marks.append(',');
                            marks.append(track.at(i)).append(track.marks[i]);
                        }
                    dismiss();
                    apply.accept(track.export(), marks.toString());
                });
        info = text("Tap a line to listen. Hold it to select through that line.", 13, MUTED);
        info.setPadding(dp(6), dp(8), dp(6), dp(8));
        page.addView(info, MATCH_PARENT, WRAP_CONTENT);
        list = new ListView(host);
        list.setDivider(null);
        list.setAdapter(rows);
        list.setOnItemClickListener(
                (p, v, i, id) -> {
                    selected = end = i;
                    if (scope >= 2) scope = 1;
                    refresh();
                    audition();
                });
        list.setOnItemLongClickListener(
                (p, v, i, id) -> {
                    end = Math.max(selected, i);
                    selected = Math.min(selected, i);
                    scope = 2;
                    refresh();
                    return true;
                });
        page.addView(list, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        LinearLayout rail = row(page);
        time = text("00:00.000", 13, MINT);
        rail.addView(time);
        seek = new SeekBar(host);
        seek.setTag("studio-seek");
        seek.setContentDescription("Playback position");
        rail.addView(seek, new LinearLayout.LayoutParams(0, dp(40), 1));
        seek.setOnSeekBarChangeListener(
                new SeekBar.OnSeekBarChangeListener() {
                    public void onStartTrackingTouch(SeekBar bar) {
                        seeking = true;
                    }

                    public void onStopTrackingTouch(SeekBar bar) {
                        seeking = false;
                        if (ready) jump(bar.getProgress());
                    }

                    public void onProgressChanged(SeekBar bar, int pos, boolean user) {
                        if (user) time.setText(Timeline.clock(pos));
                    }
                });
        LinearLayout transport = row(page);
        play = action(transport, "Play", MINT, v -> toggle());
        listen = action(transport, "Replay line", PANEL, v -> audition());
        tap = action(transport, "Tap start", PANEL, v -> tapStart());
        LinearLayout tools = row(page);
        target = action(tools, "Song ▾", PANEL, v -> chooseScope());
        step = action(tools, "50 ms", PANEL, v -> cycleStep());
        action(
                tools,
                "Undo",
                PANEL,
                v -> {
                    track.undo();
                    taps.clear();
                    refresh();
                });
        action(
                tools,
                "Reset",
                PANEL,
                v -> {
                    track.reset();
                    taps.clear();
                    refresh();
                });
        LinearLayout edit = row(page);
        action(edit, "− Earlier", PANEL, v -> move(-amount));
        action(edit, "Check taps", PANEL, v -> calibrate());
        action(edit, "Later +", PANEL, v -> move(amount));
        setContentView(page);
        setOnDismissListener(d -> release());
        enabled(false);
        if (audio != null) prepare(audio);
        else time.setText("Offline edit");
        refresh();
    }

    @Override
    public void cancel() {
        if (!track.changed()) {
            super.cancel();
            return;
        }
        pause();
        new AlertDialog.Builder(host)
                .setTitle("Discard timing edits?")
                .setNegativeButton("Keep editing", null)
                .setPositiveButton("Discard", (d, i) -> dismiss())
                .show();
    }

    private int dp(int n) {
        return Math.round(n * host.getResources().getDisplayMetrics().density);
    }

    private LinearLayout row(LinearLayout page) {
        LinearLayout r = new LinearLayout(host);
        r.setGravity(Gravity.CENTER_VERTICAL);
        page.addView(r, MATCH_PARENT, WRAP_CONTENT);
        return r;
    }

    private TextView text(String s, int size, int color) {
        TextView t = new TextView(host);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(size);
        return t;
    }

    private Button action(LinearLayout r, String caption, int bg, View.OnClickListener action) {
        Button b = new Button(host);
        b.setText(caption);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTextColor(bg == MINT ? BG : TEXT);
        b.setPadding(dp(3), 0, dp(3), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(16));
        shape.setColor(bg);
        b.setBackground(shape);
        b.setOnClickListener(action);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(48), 1);
        params.setMargins(dp(2), dp(3), dp(2), dp(3));
        r.addView(b, params);
        return b;
    }

    private void enabled(boolean yes) {
        for (View view : new View[] {play, tap, listen, seek}) {
            view.setEnabled(yes);
            view.setAlpha(yes ? 1f : .42f);
        }
    }

    private void prepare(Uri audio) {
        player = new MediaPlayer();
        player.setAudioAttributes(
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build());
        player.setOnPreparedListener(
                p -> {
                    if (p != player) return;
                    ready = true;
                    enabled(true);
                    seek.setMax(Math.max(1, p.getDuration()));
                    update();
                });
        player.setOnCompletionListener(
                p -> {
                    play.setText("Play");
                    update();
                });
        player.setOnErrorListener(
                (p, w, e) -> {
                    unavailable();
                    return true;
                });
        try {
            player.setDataSource(host, audio);
            player.prepareAsync();
        } catch (IOException | RuntimeException ex) {
            unavailable();
        }
    }

    private void unavailable() {
        release();
        enabled(false);
        info.setText(
                "Playback unavailable. Reopen the recording to listen. Timing edits still work.");
    }

    void pause() {
        handler.removeCallbacks(tick);
        if (ready && player.isPlaying()) player.pause();
        play.setText("Play");
    }

    private void release() {
        handler.removeCallbacks(tick);
        ready = false;
        if (player != null) {
            player.release();
            player = null;
        }
    }

    private void jump(long ms) {
        int dest = (int) Math.min(seek.getMax(), Math.max(0, ms));
        if (Build.VERSION.SDK_INT >= 26) player.seekTo(dest, MediaPlayer.SEEK_CLOSEST);
        else player.seekTo(dest);
    }

    private void toggle() {
        if (!ready) return;
        if (player.isPlaying()) {
            pause();
            return;
        }
        start();
    }

    private void start() {
        player.start();
        play.setText("Pause");
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    private void audition() {
        if (!ready) return;
        if (scope == 3) {
            nextWord = 0;
            wordPrompt();
        }
        jump(track.at(selected) - 2000);
        start();
    }

    private final Runnable tick =
            new Runnable() {
                public void run() {
                    if (!ready) return;
                    update();
                    if (player.isPlaying()) handler.postDelayed(this, 35);
                }
            };

    private void update() {
        if (!ready || seeking) return;
        int pos = player.getCurrentPosition();
        seek.setProgress(pos);
        time.setText(Timeline.clock(pos));
        int line = track.index(pos);
        int word = track.wordAt(line, pos);
        if (word != activeWord) {
            activeWord = word;
            rows.notifyDataSetChanged();
        }
        if (line != active) {
            active = line;
            rows.notifyDataSetChanged();
            if (active >= 0 && !list.isPressed())
                list.setSelectionFromTop(active, list.getHeight() / 3);
        }
    }

    private void cycleStep() {
        amount = amount == 50 ? 100 : amount == 100 ? 500 : amount == 500 ? 1000 : 50;
        step.setText(amount + " ms");
    }

    private void chooseScope() {
        pause();
        new AlertDialog.Builder(host)
                .setTitle("Adjust timing for")
                .setItems(
                        new String[] {
                            "Whole song",
                            "Selected line",
                            "Verse through…",
                            "From this line onwards",
                            "Tap each word in this line"
                        },
                        (d, i) -> {
                            if (i == 4) {
                                if (!ready || !track.canTimeWords(selected)) {
                                    info.setText(
                                            "Choose a line with one timestamp and no existing word"
                                                + " tags, then load audio.");
                                    return;
                                }
                                words = track.words(selected);
                                wordTimes = new long[words.length];
                                scope = 3;
                                end = selected;
                                refresh();
                                audition();
                            } else if (i == 2) {
                                String[] choices = new String[track.size() - selected];
                                for (int j = selected; j < track.size(); j++)
                                    choices[j - selected] = (j + 1) + "   " + track.label(j);
                                new AlertDialog.Builder(host)
                                        .setTitle("Last line in verse")
                                        .setItems(
                                                choices,
                                                (dialog, n) -> {
                                                    scope = 2;
                                                    end = selected + n;
                                                    refresh();
                                                })
                                        .show();
                            } else {
                                scope = i == 3 ? 2 : i;
                                end = i == 3 ? track.size() - 1 : selected;
                                refresh();
                            }
                        })
                .show();
    }

    private void move(int change) {
        if (!track.shift(scope == 0 ? 0 : selected, scope == 0 ? track.size() - 1 : end, change)) {
            info.setText("That would cross another line. Try a smaller step.");
            return;
        }
        taps.clear();
        refresh();
    }

    private void refresh() {
        target.setText(
                scope == 0 ? "Song ▾" : scope == 1 ? "Line ▾" : scope == 2 ? "Verse ▾" : "Words ▾");
        tap.setText(scope == 3 ? "Tap word" : "Tap start");
        String range =
                scope == 0
                        ? "Whole song"
                        : scope == 1
                                ? "Line " + (selected + 1)
                                : "Lines " + (selected + 1) + "–" + (end + 1);
        info.setText(
                range
                        + "  ·  "
                        + String.format(Locale.ROOT, "%+d ms", track.delta(selected))
                        + " at line "
                        + (selected + 1)
                        + "\nTap a line to replay. Hold another to select a verse.");
        rows.notifyDataSetChanged();
        update();
    }

    private void tapStart() {
        if (!ready || !player.isPlaying()) {
            info.setText("Play the audio first, then tap as the selected line starts.");
            return;
        }
        long now = player.getCurrentPosition();
        if (scope == 3) {
            wordTimes[nextWord++] = now;
            if (nextWord < words.length) {
                wordPrompt();
                return;
            }
            pause();
            boolean success = track.setWords(selected, wordTimes);
            scope = 1;
            nextWord = 0;
            taps.clear();
            refresh();
            info.setText(
                    success
                            ? "Word timestamps added. Apply to keep the enhanced LRC."
                            : "Words must fit between adjacent lines. Replay and tap again.");
            return;
        }
        if (scope == 0) {
            taps.put(selected, now - track.at(selected));
            info.setText(
                    taps.size()
                            + " sample(s) · Select another line and tap its first word, then Check"
                            + " taps.");
            return;
        }
        if (!track.shift(selected, end, now - track.at(selected))) {
            info.setText("That would cross a neighboring line. Try moving the verse instead.");
            return;
        }
        taps.clear();
        if (scope == 1 && selected + 1 < track.size()) end = ++selected;
        refresh();
    }

    private void wordPrompt() {
        info.setText(
                "Tap word "
                        + (nextWord + 1)
                        + " of "
                        + words.length
                        + " as you hear it\n"
                        + words[nextWord]);
    }

    private void calibrate() {
        if (taps.isEmpty()) {
            info.setText(
                    "In Song mode, use Tap start on the first word. Repeat near the middle and"
                        + " end.");
            return;
        }
        pause();
        ArrayList<Long> values = new ArrayList<>(taps.values());
        java.util.Collections.sort(values);
        int n = values.size();
        long median = (values.get(n / 2) + values.get((n - 1) / 2)) / 2;
        long lo = taps.firstEntry().getValue(), hi = taps.lastEntry().getValue();
        int a = taps.firstKey(), b = taps.lastKey();
        AlertDialog.Builder dialog =
                new AlertDialog.Builder(host)
                        .setTitle("Check " + n + " timing sample(s)")
                        .setMessage(
                                "Median shift "
                                        + median
                                        + " ms\nFirst sample "
                                        + lo
                                        + " ms · Last "
                                        + hi
                                        + " ms\n"
                                        + (n < 3
                                                ? "Try three widely spaced lines for a stronger"
                                                      + " check."
                                                : values.get(n - 1) - values.get(0) > 300
                                                        ? "The offsets vary. Check for drift or an"
                                                              + " edit."
                                                        : "The taps suggest a steady delay."))
                        .setNegativeButton("Keep checking", null)
                        .setPositiveButton(
                                "Shift song",
                                (d, i) -> applyTaps(0, track.size() - 1, median, median));
        if (n >= 2 && track.at(b) - track.at(a) >= 10000)
            dialog.setNeutralButton("Blend", (d, i) -> applyTaps(a, b, lo, hi));
        dialog.show();
    }

    private void applyTaps(int first, int last, long from, long to) {
        if (track.stretch(first, last, from, to)) {
            taps.clear();
            refresh();
        } else info.setText("The adjustment would cross another line. Try again.");
    }

    private final class Rows extends BaseAdapter {
        public int getCount() {
            return track.size();
        }

        public Object getItem(int i) {
            return track.label(i);
        }

        public long getItemId(int i) {
            return i;
        }

        public View getView(int i, View recycled, ViewGroup parent) {
            TextView label = recycled == null ? text("", 16, TEXT) : (TextView) recycled;
            boolean chosen = i >= selected && i <= end;
            label.setPadding(dp(10), dp(9), dp(8), dp(9));
            label.setBackgroundColor(chosen ? PANEL : Color.TRANSPARENT);
            label.setTextColor(i == active ? MINT : chosen ? LILAC : MUTED);
            label.setTypeface(i == active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            String mark =
                    track.marks[i] == 'd'
                            ? "  ·  Direct"
                            : track.marks[i] == 'p' ? "  ·  Partial" : "";
            String heading = (i + 1) + "    " + Timeline.clock(track.at(i)) + mark + "\n";
            SpannableString body = new SpannableString(heading + track.label(i));
            if (i == active && activeWord >= 0) {
                java.util.regex.Matcher token =
                        java.util.regex.Pattern.compile("\\S+").matcher(track.label(i));
                for (int w = 0; token.find(); w++)
                    if (w == activeWord) {
                        int a = heading.length() + token.start(),
                                b = heading.length() + token.end();
                        body.setSpan(new BackgroundColorSpan(MINT), a, b, 33);
                        body.setSpan(new ForegroundColorSpan(BG), a, b, 33);
                        break;
                    }
            }
            label.setText(body);
            return label;
        }
    }
}
