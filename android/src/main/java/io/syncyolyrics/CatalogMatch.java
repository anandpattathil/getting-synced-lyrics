package io.syncyolyrics;

import static java.nio.charset.StandardCharsets.UTF_8;

import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One timed LRCLIB entry, selected using the server's two-second tolerance. */
final class CatalogMatch {
    private static final Pattern TIMESTAMP =
            Pattern.compile("\\[\\d+:[0-5]\\d(?:[.:]\\d{1,3})?\\]");
    private final long fetchedAt = SystemClock.elapsedRealtime();
    private final String query;
    private final long durationMs;
    private final String track;
    private final byte[] content;
    private final double difference;
    private final String album;
    private final int seconds;

    private CatalogMatch(String query, long durationMs, JSONObject entry, double difference) {
        this.query = query;
        this.durationMs = durationMs;
        this.difference = difference;
        seconds = entry.optInt("duration", 0);
        album = entry.optString("albumName", "");
        track = (entry.optString("trackName") + " " + entry.optString("artistName")).trim();
        content = entry.optString("syncedLyrics").getBytes(UTF_8);
    }

    boolean matches(String search, long duration) {
        return duration == durationMs && query.equalsIgnoreCase(search)
                && SystemClock.elapsedRealtime() - fetchedAt < 10 * 60_000L;
    }

    static boolean hasTiming(String text) {
        return TIMESTAMP.matcher(text).find();
    }

    static List<String> searchParams(String query) throws UnsupportedEncodingException {
        List<String> searches = new ArrayList<>();
        searches.add("q=" + URLEncoder.encode(query, "UTF-8"));
        String clean =
                query.replaceFirst("(?i)\\.(?:mp3(?:\\.mpeg)?|lrc)$", "")
                        .replaceAll(
                                "(?i)[(\\[]\\s*(?:official\\s+)?(?:audio|music"
                                    + " video|video|lyrics?|lyric video)\\s*[)\\]]",
                                " ")
                        .replaceAll("\\s+", " ")
                        .trim();
        if (!clean.isEmpty() && !clean.equals(query)) {
            searches.add("q=" + URLEncoder.encode(clean, "UTF-8"));
        }
        Matcher parts = Pattern.compile("(?i)(.+) by (.+)").matcher(clean);
        if (parts.matches()) {
            searches.add("track_name=" + URLEncoder.encode(parts.group(1), "UTF-8")
                    + "&artist_name=" + URLEncoder.encode(parts.group(2), "UTF-8"));
        }
        return searches;
    }

    private static Set<String> words(String value) {
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[’'\\u200c\\u200d]", "");
        return new HashSet<>(Arrays.asList(normalized.split("[^\\p{L}\\p{N}\\p{M}]+")));
    }

    static CatalogMatch select(byte[] response, String query, long durationMs) throws IOException {
        List<CatalogMatch> ranked = rank(response, query, durationMs);
        return ranked.isEmpty() ? null : ranked.get(0);
    }

    String description() {
        Matcher m = TIMESTAMP.matcher(new String(content, UTF_8));
        String duration =
                seconds > 0
                        ? String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
                        : "?";
        return track
                + (album.isEmpty() ? "" : "\n" + album)
                + "\n"
                + duration
                + (Double.isInfinite(difference)
                        ? ""
                        : String.format(Locale.ROOT, " · %.2f s difference", difference))
                + (m.find() ? " · First stamp " + m.group() : "");
    }

    static List<CatalogMatch> rank(byte[] response, String query, long durationMs)
            throws IOException {
        JSONArray entries;
        try {
            entries = new JSONArray(new String(response, UTF_8));
        } catch (JSONException error) {
            throw new IOException("Could not read results from LRCLIB.", error);
        }
        Set<String> wanted = words(query);
        List<CatalogMatch> ranked = new ArrayList<>();
        List<Integer> scores = new ArrayList<>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null || !(entry.opt("syncedLyrics") instanceof String)
                    || !hasTiming(entry.optString("syncedLyrics"))) continue;
            double seconds = entry.optDouble("duration", 0);
            double difference = durationMs > 0 && seconds > 0
                    ? Math.abs(seconds - durationMs / 1000.0) : Double.POSITIVE_INFINITY;
            Set<String> found =
                    words(entry.optString("trackName") + " " + entry.optString("artistName"));
            found.retainAll(wanted);
            int overlap = found.size();
            // Prefer title and artist when several versions are close in length.
            int pos = 0;
            while (pos < ranked.size()) {
                double prior = ranked.get(pos).difference;
                int order = Double.compare(Math.max(2, difference), Math.max(2, prior));
                if (order < 0
                        || (order == 0
                                && (overlap > scores.get(pos)
                                        || (overlap == scores.get(pos) && difference < prior))))
                    break;
                pos++;
            }
            if (pos < 5) {
                ranked.add(pos, new CatalogMatch(query, durationMs, entry, difference));
                scores.add(pos, overlap);
                if (ranked.size() > 5) {
                    ranked.remove(5);
                    scores.remove(5);
                }
            }
        }
        return ranked;
    }

    LyricsClient.Result result(String base, String syncFailure) {
        boolean fallback = syncFailure != null;
        boolean mismatch = durationMs > 0 && difference > 2;
        String title = fallback ? "Original LRCLIB timing" : "Timed lyrics found";
        String detail = track.isEmpty() ? query : track;
        if (fallback) detail += "\n" + syncFailure + " Timing is unverified for this recording.";
        if (mismatch) {
            detail += Double.isInfinite(difference) ? "\nTrack length unavailable."
                    : String.format(Locale.ROOT, "\nTrack length differs by %.1f s.", difference);
        }
        String suffix = fallback ? ".original.lrc" : mismatch ? ".tentative.lrc" : ".lrc";
        return new LyricsClient.Result(content, title, detail, fallback || mismatch, base + suffix);
    }
}
