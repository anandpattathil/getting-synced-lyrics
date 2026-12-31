package io.syncyolyrics;

import static java.nio.charset.StandardCharsets.UTF_8;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.OpenableColumns;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class LyricsClient {
    private static final String ALIGN = "https://syncyolyrics.onrender.com/align";
    private static final String SEARCH = "https://lrclib.net/api/search?";
    private static final int BUFFER_SIZE = 32 * 1024;
    private static final int MAX_LYRICS_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ERROR_BYTES = 16 * 1024;
    private static final RateLimit syncLimit = new RateLimit("Audio sync");
    private static final RateLimit searchLimit = new RateLimit("LRCLIB");
    private static volatile List<CatalogMatch> cached;

    static void clearCache() {
        cached = null;
    }

    static final class Result {
        final byte[] content;
        final String title;
        final String detail;
        final boolean tentative;
        final String filename;
        final String marks;

        Result(byte[] content, String title, String detail, boolean tentative, String filename) {
            this(content, title, detail, tentative, filename, "");
        }

        Result(
                byte[] content,
                String title,
                String detail,
                boolean tentative,
                String filename,
                String marks) {
            this.content = content;
            this.marks = marks;
            this.title = title;
            this.detail = detail;
            this.tentative = tentative;
            this.filename = filename;
        }
    }

    private static HttpURLConnection open(String url, int readTimeout) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestProperty("User-Agent", "SyncYoLyrics/1.5.0 (Android)");
        connection.setConnectTimeout(20_000);
        connection.setReadTimeout(readTimeout);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        return connection;
    }

    static final class RateLimit {
        private final String service;
        private long limitedAt;
        private long delayMs;

        RateLimit(String service) {
            this.service = service;
        }

        void check() throws IOException {
            long remaining = delayMs - (SystemClock.elapsedRealtime() - limitedAt);
            if (remaining > 0) {
                throw new Unavailable(service + " is rate-limited (HTTP 429). Try again in "
                        + (1 + (remaining - 1) / 1000) + " s.");
            }
        }

        void checkResponse(HttpURLConnection connection, int status) throws IOException {
            if (status != 429) return;
            delayMs = retryDelayMs(connection);
            limitedAt = SystemClock.elapsedRealtime();
            check();
        }

        static long retryDelayMs(HttpURLConnection connection) {
            String value = header(connection, "Retry-After", "").trim();
            try {
                long seconds = Long.parseLong(value);
                if (seconds >= 0) return TimeUnit.SECONDS.toMillis(Math.max(1, seconds));
            } catch (NumberFormatException ignored) {
                // Retry-After can also be an HTTP date, relative to the server's Date.
                long until = connection.getHeaderFieldDate("Retry-After", 0);
                long now = connection.getHeaderFieldDate("Date", System.currentTimeMillis());
                if (until > now) return until - now;
            }
            return 60_000;
        }
    }

    private static final class Unavailable extends IOException {
        Unavailable(String message) { super(message); }
    }

    interface Progress {
        void update(String stage, int percent);

        default boolean canceled() {
            return false;
        }

        default void watch(HttpURLConnection connection) {}
    }

    static Result fetch(
            ContentResolver resolver,
            Uri audio,
            byte[] lrc,
            String query,
            boolean quick,
            long durationMs,
            Progress progress,
            String language)
            throws IOException {
        query = query == null || lrc != null ? "" : query.trim();
        if (audio == null && lrc != null) throw new IOException("Choose the MP3 for this LRC.");
        if (query.isEmpty() && lrc == null) throw new IOException("Enter a song title and artist.");
        try {
            if (audio == null)
                return versions(query, durationMs, progress).get(0).result(stem(query), null);
            Document recording = new Document(resolver, audio);
            String name = recording.name.replaceFirst("(?i)\\.mp3\\.mpeg$", ".mp3");
            String base = audioStem(name);
            String reason;
            try {
                syncLimit.check();
                return sync(resolver, recording, lrc, query, quick, base, progress, language);
            } catch (Unavailable error) {
                reason = error.getMessage();
            } catch (SocketException | SocketTimeoutException | UnknownHostException error) {
                reason = "Could not reach audio sync.";
            }
            // Never repeat an MP3 POST automatically. Only the search terms go to LRCLIB.
            if (progress.canceled()) throw new IOException("Canceled");
            if (lrc != null) {
                return new Result(
                        lrc,
                        "Original LRC timing",
                        reason + " Adjust with Earlier or Later.",
                        true,
                        base + ".original.lrc");
            }
            progress.update("Looking for timed lyrics on LRCLIB…", -1);
            try {
                return versions(query, durationMs, progress).get(0).result(base, reason);
            } catch (IOException error) {
                throw new IOException(reason + " " + error.getMessage(), error);
            }
        } catch (SocketTimeoutException e) {
            throw new IOException(
                    "The lyrics search timed out. Check your connection and try again.", e);
        } catch (UnknownHostException | ConnectException e) {
            throw new IOException(
                    "Could not connect to LRCLIB. Check your internet connection.", e);
        } catch (SecurityException e) {
            throw new IOException("File access expired. Choose the files again.", e);
        }
    }

    static byte[] localLyrics(ContentResolver resolver, Uri lrc) throws IOException {
        InputStream stream = resolver.openInputStream(lrc);
        if (stream == null) throw new IOException("Could not open your LRC.");
        byte[] data = read(stream, MAX_LYRICS_BYTES);
        if (data == null || !CatalogMatch.hasTiming(new String(data, UTF_8)))
            throw new IOException("Choose a timed LRC under 4 MB.");
        return data;
    }

    static String audioStem(String name) {
        String clean = name.replaceFirst("(?i)\\.mp3\\.mpeg$", ".mp3");
        int end = clean.lastIndexOf('.');
        return (end > 0 ? clean.substring(0, end) : clean).replaceAll("[/\\\\\\p{Cntrl}]", "_");
    }

    static String stem(String name) {
        String clean = name.replaceAll("[^\\p{L}\\p{M}\\p{N} _-]", "").trim();
        return clean.isEmpty() ? "lyrics" : clean;
    }

    static List<CatalogMatch> versions(String query, long durationMs, Progress progress)
            throws IOException {
        List<CatalogMatch> prior = cached;
        if (prior != null && prior.get(0).matches(query, durationMs)) return prior;
        for (String params : CatalogMatch.searchParams(query)) {
            if (progress.canceled()) throw new IOException("Canceled");
            searchLimit.check();
            HttpURLConnection connection = open(SEARCH + params, 30_000);
            try {
                progress.watch(connection);
                connection.setRequestProperty("Accept", "application/json");
                int status = connection.getResponseCode();
                searchLimit.checkResponse(connection, status);
                if (status != 200 || !hasContentType(connection, "application/json")) {
                    throw new IOException("LRCLIB could not return matches (HTTP " + status + ").");
                }
                byte[] body = read(connection.getInputStream(), MAX_LYRICS_BYTES);
                if (body == null)
                    throw new IOException("Too many results. Include the artist name.");
                List<CatalogMatch> matches = CatalogMatch.rank(body, query, durationMs);
                if (!matches.isEmpty()) {
                    cached = matches;
                    return matches;
                }
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("No timed lyrics found. Check the song title and artist.");
    }

    private static Result sync(
            ContentResolver resolver,
            Document recording,
            byte[] lrc,
            String query,
            boolean quick,
            String base,
            Progress progress,
            String language)
            throws IOException {
        HttpURLConnection connection = open(ALIGN, 900_000);
        try {
            progress.watch(connection);
            upload(connection, resolver, recording, lrc, query, quick, progress, language);
            progress.update("Matching lyric timing…", -1);
            return alignment(connection, readLyrics(connection), base + ".aligned.lrc");
        } finally {
            connection.disconnect();
        }
    }

    private static void upload(
            HttpURLConnection connection,
            ContentResolver resolver,
            Document recording,
            byte[] lrc,
            String query,
            boolean quick,
            Progress progress,
            String language)
            throws IOException {
        String boundary = UUID.randomUUID().toString();
        String field = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"";
        // Use fixed wire filenames so provider names never enter multipart headers.
        byte[] prefix =
                (field
                                + "query\"\r\n\r\n"
                                + query
                                + "\r\n"
                                + field
                                + "language\"\r\n\r\n"
                                + language
                                + "\r\n"
                                + field
                                + "allow_tentative\"\r\n\r\ntrue\r\n"
                                + field
                                + "quick\"\r\n\r\n"
                                + quick
                                + "\r\n"
                                + field
                                + "audio\"; filename=\"recording.mp3\"\r\n"
                                + "Content-Type: audio/mpeg\r\n\r\n")
                        .getBytes(UTF_8);
        byte[] separator =
                lrc == null
                        ? new byte[0]
                        : ("\r\n"
                                        + field
                                        + "lrc\"; filename=\"lyrics.lrc\"\r\n"
                                        + "Content-Type: text/plain; charset=utf-8\r\n\r\n")
                                .getBytes(UTF_8);
        byte[] end = ("\r\n--" + boundary + "--\r\n").getBytes(UTF_8);
        long lyricsSize = lrc == null ? 0 : lrc.length;
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        if (recording.size >= 0 && lyricsSize >= 0) {
            connection.setFixedLengthStreamingMode(recording.size + lyricsSize
                    + prefix.length + separator.length + end.length);
        } else {
            connection.setChunkedStreamingMode(BUFFER_SIZE);
        }
        try (OutputStream out = connection.getOutputStream()) {
            out.write(prefix);
            recording.writeTo(resolver, out, progress);
            if (lrc != null) {
                out.write(separator);
                out.write(lrc);
            }
            out.write(end);
        } catch (IOException failure) {
            if (progress.canceled()) throw failure;
            // A gateway can reject a streaming request before the last byte is written.
            int status;
            try {
                status = connection.getResponseCode();
            } catch (IOException noResponse) {
                throw failure;
            }
            syncLimit.checkResponse(connection, status);
            throw failure;
        }
    }

    static final class Document {
        final Uri uri;
        String name = "lyrics";
        long size = -1;

        Document(ContentResolver resolver, Uri uri) throws IOException {
            this.uri = uri;
            String[] columns = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
            try (Cursor cursor = resolver.query(uri, columns, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int label = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int length = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (label >= 0 && !cursor.isNull(label)) name = cursor.getString(label);
                    if (length >= 0 && !cursor.isNull(length)) size = cursor.getLong(length);
                }
            } catch (IllegalArgumentException | UnsupportedOperationException ignored) {
                // Some providers offer a readable stream without document metadata.
            }
            if (size == 0)
                throw new IOException("The selected file is empty. Choose another file.");
        }

        void writeTo(ContentResolver resolver, OutputStream out, Progress progress) throws IOException {
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null)
                    throw new IOException("Could not open the selected file. Choose it again.");
                byte[] buffer = new byte[BUFFER_SIZE];
                int count;
                long sent = 0;
                long nextUpdate = 0;
                while ((count = in.read(buffer)) != -1) {
                    if (progress != null && progress.canceled()) throw new IOException("Canceled");
                    out.write(buffer, 0, count);
                    sent += count;
                    if (progress != null && size > 0 && android.os.SystemClock.elapsedRealtime() >= nextUpdate) {
                        progress.update("Uploading audio", (int) Math.min(100, sent * 100 / size));
                        nextUpdate = android.os.SystemClock.elapsedRealtime() + 750;
                    }
                }
                if (sent == 0 || (size >= 0 && sent != size)) {
                    throw new IOException("The file was empty or changed. Choose it again.");
                }
            } catch (FileNotFoundException | IllegalArgumentException e) {
                throw new IOException("Could not read the selected file. Choose it again.", e);
            }
        }
    }

    static byte[] readLyrics(HttpURLConnection connection) throws IOException {
        int status = connection.getResponseCode();
        syncLimit.checkResponse(connection, status);
        if (status != HttpURLConnection.HTTP_OK) throw serverError(connection, status);
        if (!hasContentType(connection, "text/plain")) {
            throw new Unavailable(
                    "The server returned an unexpected response. Try again in a minute.");
        }
        byte[] content = read(connection.getInputStream(), MAX_LYRICS_BYTES);
        if (content == null) throw new IOException("The lyrics file exceeds the app's 4 MB limit.");
        if (content.length == 0) {
            throw new IOException("The server returned an empty lyrics file. Try again.");
        }
        return content;
    }

    private static boolean hasContentType(HttpURLConnection connection, String type) {
        return type.equalsIgnoreCase(
                header(connection, "Content-Type", "").split(";", 2)[0].trim());
    }

    // Return null for oversized bodies without reading the rest of the stream.
    private static byte[] read(InputStream stream, int limit) throws IOException {
        try (InputStream in = stream) {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) {
                if (count > limit - result.size()) return null;
                result.write(buffer, 0, count);
            }
            return result.toByteArray();
        }
    }

    private static IOException serverError(HttpURLConnection connection, int status) {
        if (hasContentType(connection, "application/json")) {
            InputStream body = connection.getErrorStream();
            if (body != null) {
                try {
                    byte[] data = read(body, MAX_ERROR_BYTES);
                    if (data != null) {
                        Object detail = new JSONObject(new String(data, UTF_8)).opt("detail");
                        if (detail instanceof String && !((String) detail).trim().isEmpty()) {
                            if (status == 503 || status == 504) return new Unavailable((String) detail);
                            return new IOException((String) detail);
                        }
                    }
                } catch (JSONException | IOException ignored) {
                    // Keep the HTTP status if the server error body is malformed or unreadable.
                }
            }
        }
        if (status == 502 || status == 503 || status == 504) {
            return new Unavailable("The lyrics server is temporarily unavailable (HTTP "
                    + status + "). Try again in a minute.");
        }
        return new IOException("The lyrics server returned HTTP " + status + ". Try again.");
    }

    private static String header(HttpURLConnection connection, String name, String fallback) {
        String value = connection.getHeaderField(name);
        return value == null || value.isEmpty() ? fallback : value;
    }

    static Result alignment(HttpURLConnection connection, byte[] content, String filename)
            throws IOException {
        long shift;
        try {
            shift = Long.parseLong(header(connection, "X-Timing-Shift-Ms", ""));
        } catch (NumberFormatException e) {
            throw new IOException("The lyrics server returned an invalid timing adjustment.", e);
        }
        String seconds = BigDecimal.valueOf(shift, 3).abs().stripTrailingZeros().toPlainString();
        String title =
                shift == 0
                        ? "No shift detected"
                        : seconds + (shift > 0 ? " s later" : " s earlier");
        if (!"0".equals(header(connection, "X-Timing-Sections", "0"))) {
            title = "Timing adjusted by section";
        }
        if ("drift".equals(header(connection, "X-Timing-Kind", "")))
            title = "Gradual timing drift corrected";
        String confidence = header(connection, "X-Alignment-Confidence", "unknown");
        boolean tentative = !"high".equals(confidence);
        String detail = Character.toUpperCase(confidence.charAt(0)) + confidence.substring(1)
                + " confidence · " + header(connection, "X-Matched-Lines", "?") + " of "
                + header(connection, "X-Candidate-Lines", "?") + " matches agree";
        String mode = connection.getHeaderField("X-Sync-Mode");
        String total = connection.getHeaderField("X-Line-Count");
        if (total != null)
            detail +=
                    "\n"
                            + header(connection, "X-Direct-Starts", "?")
                            + " direct starts across "
                            + total
                            + " lyric lines";
        if ("original".equals(mode)) {
            title = "Original timing kept";
            detail = "Timed lyrics found. Too few phrases matched to adjust the timing. "
                    + "Use Earlier or Later if needed.";
            filename = filename.replaceFirst("\\.aligned\\.lrc$", ".original.lrc");
            tentative = true;
        } else if ("quick".equals(mode)) {
            detail += "\nQuick sync found consistent timing across the recording.";
        }
        String difference = header(connection, "X-Duration-Difference-Seconds", "unknown");
        if (difference.matches("[0-9]+(\\.[0-9]+)?") && Double.parseDouble(difference) > 2) {
            detail += "\nClosest LRCLIB track differs by " + difference + " s.";
            tentative = true;
        }
        if (tentative) filename = filename.replaceFirst("\\.aligned\\.lrc$", ".tentative.lrc");
        return new Result(
                content,
                title,
                detail,
                tentative,
                filename,
                header(connection, "X-Line-Matches", ""));
    }
}
