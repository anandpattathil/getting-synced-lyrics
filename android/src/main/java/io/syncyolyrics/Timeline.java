package io.syncyolyrics;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One editable point per distinct line clock, including repeated timestamps on a single row. */
final class Timeline {
    private static final Pattern CLOCK =
            Pattern.compile("(\\[|<)(\\d{1,6}):([0-5]\\d)(?:[.:](\\d{1,3}))?(\\]|>)");
    private static final Pattern OFFSET =
            Pattern.compile("(?i)\\[offset:\\s*([+-]?\\d{1,9})\\s*\\]");
    private static final Pattern INLINE = Pattern.compile("<\\d{1,6}:[0-5]\\d(?:[.:]\\d{1,3})?>");
    private final String text;
    private final int offset;
    private final long[] raw;
    private final long[] original;
    private final ArrayDeque<long[]> undo = new ArrayDeque<>();
    private final ArrayDeque<HashMap<Integer, long[]>> wordUndo = new ArrayDeque<>();
    private HashMap<Integer, long[]> wordEdits = new HashMap<>();
    private final HashMap<Long, long[]> existing = new HashMap<>();
    private final HashSet<Long> grouped = new HashSet<>();
    private static final Pattern TOKEN = Pattern.compile("\\S+");
    private long[] times;
    private final List<String> labels = new ArrayList<>();
    final char[] marks;

    Timeline(byte[] source, String matches, int initial) throws IOException {
        text = new String(source, UTF_8);
        Matcher tag = OFFSET.matcher(text);
        offset = tag.find() ? Integer.parseInt(tag.group(1)) : 0;
        TreeMap<Long, String> lines = new TreeMap<>();
        for (String row : text.split("[\\r\\n]+")) {
            Matcher m = CLOCK.matcher(row);
            int end = 0;
            List<Long> stamps = new ArrayList<>();
            while (m.find()) {
                if (isLine(m)) {
                    stamps.add(milliseconds(m));
                    end = m.end();
                }
            }
            if (stamps.isEmpty()) continue;
            String label = INLINE.matcher(row.substring(end)).replaceAll("").trim();
            if (label.isEmpty()) continue;
            if (stamps.size() == 1 && INLINE.matcher(row).find()) {
                Matcher clocks = CLOCK.matcher(row);
                ArrayList<Long> positions = new ArrayList<>();
                while (clocks.find())
                    if (clocks.group(1).equals("<") && clocks.group(5).equals(">"))
                        positions.add(milliseconds(clocks) - stamps.get(0));
                if (positions.size() == label.split("\\s+").length) {
                    long[] relative = new long[positions.size()];
                    for (int n = 0; n < relative.length; n++) relative[n] = positions.get(n);
                    existing.put(stamps.get(0), relative);
                }
            }
            for (Long stamp : stamps) {
                String before = lines.get(stamp);
                if (before != null || stamps.size() > 1 || INLINE.matcher(row).find())
                    grouped.add(stamp);
                if (before == null) lines.put(stamp, label);
                else if (before.length() < 512) lines.put(stamp, before + " / " + label);
            }
            if (lines.size() > 10000)
                throw new IOException("Choose a file with at most 10,000 lyric lines.");
        }
        if (lines.isEmpty()) throw new IOException("This file has no timed lyric lines.");
        raw = new long[lines.size()];
        original = new long[raw.length];
        marks = new char[raw.length];
        int i = 0;
        for (long stamp : lines.keySet()) {
            raw[i] = stamp;
            original[i++] = Math.max(0, stamp - offset);
            labels.add(lines.get(stamp));
        }
        times = original.clone();
        for (String part : matches.split(",")) {
            if (!part.matches("[0-9]{1,12}[dp]")) continue;
            int n = Arrays.binarySearch(raw, Long.parseLong(part.substring(0, part.length() - 1)));
            if (n >= 0) marks[n] = part.charAt(part.length() - 1);
        }
        if (initial != 0) shift(0, size() - 1, initial);
    }

    int size() {
        return times.length;
    }

    String label(int i) {
        return labels.get(i);
    }

    long at(int i) {
        return times[i];
    }

    long delta(int i) {
        return times[i] - original[i];
    }

    boolean changed() {
        return !Arrays.equals(times, original) || !wordEdits.isEmpty();
    }

    boolean canTimeWords(int i) {
        return !grouped.contains(raw[i]);
    }

    int wordAt(int index, long position) {
        if (index < 0 || index >= size()) return -1;
        long[] offsets = wordEdits.get(index);
        if (offsets == null) offsets = existing.get(raw[index]);
        if (offsets == null) return -1;
        int word = Arrays.binarySearch(offsets, position - at(index));
        return word < 0 ? -word - 2 : word;
    }

    String[] words(int i) {
        return label(i).split("\\s+");
    }

    boolean setWords(int i, long[] starts) {
        if (!canTimeWords(i) || starts.length != words(i).length || starts[0] < 0) return false;
        for (int k = 1; k < starts.length; k++) if (starts[k] <= starts[k - 1]) return false;
        if ((i > 0 && starts[0] <= times[i - 1])
                || (i + 1 < size() && starts[starts.length - 1] >= times[i + 1])) return false;
        long[] next = times.clone();
        next[i] = starts[0];
        if (!fitsWords(next)) return false;
        checkpoint();
        times = next;
        long[] relative = starts.clone();
        for (int k = 0; k < starts.length; k++) relative[k] -= starts[0];
        wordEdits.put(i, relative);
        return true;
    }

    private boolean fitsWords(long[] next) {
        for (int i : wordEdits.keySet()) {
            long[] offsets = wordEdits.get(i);
            if (i + 1 < next.length && next[i] + offsets[offsets.length - 1] >= next[i + 1])
                return false;
        }
        return true;
    }

    int index(long ms) {
        int i = Arrays.binarySearch(times, ms);
        return i < 0 ? -i - 2 : i;
    }

    boolean shift(int first, int last, long delta) {
        return stretch(first, last, delta, delta);
    }

    boolean stretch(int first, int last, long from, long to) {
        if (first < 0 || first > last || last >= times.length) return false;
        long[] next = times.clone();
        for (int i = first; i <= last; i++) {
            double ratio =
                    (times[i] - times[first]) / (double) Math.max(1, times[last] - times[first]);
            next[i] = Math.max(0, times[i] + Math.round(from + (to - from) * ratio));
        }
        for (int i = Math.max(1, first); i <= Math.min(last + 1, size() - 1); i++) {
            if (next[i] < next[i - 1] || (next[i] == next[i - 1] && times[i] != times[i - 1]))
                return false;
        }
        if (!fitsWords(next)) return false;
        if (!Arrays.equals(next, times)) {
            checkpoint();
            times = next;
        }
        return true;
    }

    private void checkpoint() {
        if (undo.size() == 40) {
            undo.removeFirst();
            wordUndo.removeFirst();
        }
        undo.addLast(times);
        wordUndo.addLast(new HashMap<>(wordEdits));
    }

    void reset() {
        if (changed()) {
            checkpoint();
            times = original.clone();
            wordEdits.clear();
        }
    }

    void undo() {
        if (!undo.isEmpty()) {
            times = undo.removeLast();
            wordEdits = wordUndo.removeLast();
        }
    }

    static String clock(long ms) {
        return String.format(Locale.ROOT, "%02d:%02d.%03d", ms / 60000, ms / 1000 % 60, ms % 1000);
    }

    private static long milliseconds(Matcher m) {
        String frac = m.group(4);
        return Long.parseLong(m.group(2)) * 60000
                + Long.parseLong(m.group(3)) * 1000
                + (frac == null ? 0 : Integer.parseInt((frac + "00").substring(0, 3)));
    }

    private static boolean isLine(Matcher m) {
        return m.group(1).equals("[") && m.group(5).equals("]");
    }

    // Move blank separator tags with the surrounding lyrics. Word tags keep their
    // distance from the line start. Apply the player's offset exactly once.
    private long map(long stamp) {
        int i = Arrays.binarySearch(raw, stamp);
        if (i >= 0) return times[i];
        i = -i - 1;
        if (i == 0) return stamp + times[0] - raw[0];
        if (i == raw.length) return stamp + times[i - 1] - raw[i - 1];
        double f = (stamp - raw[i - 1]) / (double) (raw[i] - raw[i - 1]);
        return times[i - 1] + Math.round(f * (times[i] - times[i - 1]));
    }

    byte[] export() {
        if (!changed()) return text.getBytes(UTF_8);
        Matcher m = CLOCK.matcher(OFFSET.matcher(text).replaceAll("[offset:0]"));
        StringBuffer out = new StringBuffer();
        long lineDelta = -offset;
        while (m.find()) {
            long stamp = milliseconds(m);
            boolean line = isLine(m);
            if (line) lineDelta = map(stamp) - stamp;
            else if (!m.group(1).equals("<") || !m.group(5).equals(">")) continue;
            m.appendReplacement(
                    out, m.group(1) + clock(Math.max(0, stamp + lineDelta)) + m.group(5));
        }
        String edited = m.appendTail(out).toString();
        if (wordEdits.isEmpty()) return edited.getBytes(UTF_8);
        // Only simple single-clock rows can receive newly tapped word tags.
        Matcher row =
                Pattern.compile("(?m)^([\\uFEFF \\t]*\\[\\d+:[0-5]\\d\\.\\d{3}\\])([^\\r\\n]*)")
                        .matcher(edited);
        StringBuffer enhanced = new StringBuffer();
        while (row.find()) {
            Matcher stamp = CLOCK.matcher(row.group(1));
            if (!stamp.find()) continue;
            int index = Arrays.binarySearch(times, milliseconds(stamp));
            long[] offsets = wordEdits.get(index);
            if (offsets == null || !row.group(2).trim().equals(label(index))) continue;
            Matcher word = TOKEN.matcher(row.group(2));
            StringBuffer timed = new StringBuffer();
            int k = 0;
            while (word.find())
                word.appendReplacement(
                        timed,
                        Matcher.quoteReplacement(
                                "<" + clock(times[index] + offsets[k++]) + ">" + word.group()));
            row.appendReplacement(
                    enhanced, Matcher.quoteReplacement(row.group(1) + word.appendTail(timed)));
        }
        return row.appendTail(enhanced).toString().getBytes(UTF_8);
    }
}
