package io.syncyolyrics;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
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
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.nio.charset.StandardCharsets.UTF_8;

final class LyricsClient {
    private static final String SERVER = "https://syncyolyrics.onrender.com";
    private static final int BUFFER_SIZE = 32 * 1024;
    private static final int MAX_LYRICS_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ERROR_BYTES = 16 * 1024;
    private static final AtomicBoolean warmUpStarted = new AtomicBoolean();

    static final class Result {
        final byte[] content;
        final String title;
        final String detail;
        final boolean tentative;
        final String filename;

        Result(byte[] content, String title, String detail, boolean tentative, String filename) {
            this.content = content;
            this.title = title;
            this.detail = detail;
            this.tentative = tentative;
            this.filename = filename;
        }
    }

    private static HttpURLConnection open(String path, int readTimeout) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(SERVER + path).openConnection();
        connection.setConnectTimeout(120_000);
        connection.setReadTimeout(readTimeout);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        return connection;
    }

    static void warmUp() {
        if (!warmUpStarted.compareAndSet(false, true)) return;
        try {
            HttpURLConnection connection = open("/warmup", 90_000);
            try {
                connection.getResponseCode();
            } finally {
                connection.disconnect();
            }
        } catch (IOException | SecurityException ignored) {
            // The user's actual request can still succeed when connectivity returns.
        }
    }

    interface Progress {
        void update(String stage, int percent);
    }

    static Result fetch(ContentResolver resolver, Uri audio, Uri lrc, String query, boolean quick,
                        Progress progress)
            throws IOException {
        query = query == null || lrc != null ? "" : query.trim();
        if (audio == null && lrc != null) throw new IOException("Choose the MP3 for this LRC.");
        if (query.isEmpty() && lrc == null) throw new IOException("Enter a song title and artist.");
        boolean sync = audio != null;
        String path = sync ? "/align" : "/download?query=" + URLEncoder.encode(query, "UTF-8");
        HttpURLConnection connection = open(path, sync ? 900_000 : 90_000);
        try {
            String name = sync ? upload(connection, resolver, audio, lrc, query, quick, progress) : query;
            if (sync) progress.update("Matching lyric timing…", -1);
            byte[] content = readLyrics(connection);
            String stem = name.replaceAll("[^\\p{L}\\p{M}\\p{N} _-]", "").trim();
            if (stem.isEmpty()) stem = "lyrics";
            if (sync) return alignment(connection, content, stem + ".aligned.lrc");
            String filename = stem + ".lrc";
            return new Result(content, "Timed lyrics found", filename, false, filename);
        } catch (SocketTimeoutException e) {
            throw new IOException("The request timed out. Check your connection and try again.", e);
        } catch (UnknownHostException | ConnectException e) {
            throw new IOException("Could not connect to the lyrics server. Check your internet connection.", e);
        } catch (SecurityException e) {
            throw new IOException("File access expired. Choose the files again.", e);
        } finally {
            connection.disconnect();
        }
    }

    private static String upload(HttpURLConnection connection, ContentResolver resolver,
                                 Uri audio, Uri lrc, String query, boolean quick, Progress progress)
            throws IOException {
        String boundary = UUID.randomUUID().toString();
        String field = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"";
        // Use fixed wire filenames so provider names never enter multipart headers.
        byte[] prefix = (field + "query\"\r\n\r\n" + query + "\r\n"
                + field + "allow_tentative\"\r\n\r\ntrue\r\n"
                + field + "quick\"\r\n\r\n" + quick + "\r\n"
                + field + "audio\"; filename=\"recording.mp3\"\r\nContent-Type: audio/mpeg\r\n\r\n")
                .getBytes(UTF_8);
        byte[] separator = lrc == null ? new byte[0] : ("\r\n" + field
                + "lrc\"; filename=\"lyrics.lrc\"\r\nContent-Type: text/plain; charset=utf-8\r\n\r\n")
                .getBytes(UTF_8);
        byte[] end = ("\r\n--" + boundary + "--\r\n").getBytes(UTF_8);
        Document recording = new Document(resolver, audio);
        Document lyrics = lrc == null ? null : new Document(resolver, lrc);
        long lyricsSize = lyrics == null ? 0 : lyrics.size;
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
            if (lyrics != null) {
                out.write(separator);
                lyrics.writeTo(resolver, out, null);
            }
            out.write(end);
        }
        String name = recording.name.replaceFirst("(?i)\\.mp3\\.mpeg$", ".mp3");
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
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
            if (size == 0) throw new IOException("The selected file is empty. Choose another file.");
        }

        void writeTo(ContentResolver resolver, OutputStream out, Progress progress) throws IOException {
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null) throw new IOException("Could not open the selected file. Choose it again.");
                byte[] buffer = new byte[BUFFER_SIZE];
                int count;
                long sent = 0;
                long nextUpdate = 0;
                while ((count = in.read(buffer)) != -1) {
                    out.write(buffer, 0, count);
                    sent += count;
                    if (progress != null && size > 0 && android.os.SystemClock.elapsedRealtime() >= nextUpdate) {
                        progress.update("Uploading MP3", (int) Math.min(100, sent * 100 / size));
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
        if (status != HttpURLConnection.HTTP_OK) throw serverError(connection, status);
        if (!hasContentType(connection, "text/plain")) {
            throw new IOException("The server returned an unexpected response. Try again in a minute.");
        }
        byte[] content = read(connection.getInputStream(), MAX_LYRICS_BYTES);
        if (content == null) throw new IOException("The lyrics file exceeds the app's 4 MB limit.");
        if (content.length == 0) {
            throw new IOException("The server returned an empty lyrics file. Try again.");
        }
        return content;
    }

    private static boolean hasContentType(HttpURLConnection connection, String type) {
        return type.equalsIgnoreCase(header(connection, "Content-Type", "").split(";", 2)[0].trim());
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
                            return new IOException((String) detail);
                        }
                    }
                } catch (JSONException | IOException ignored) {
                    // Keep the HTTP status if the server error body is malformed or unreadable.
                }
            }
        }
        if (status == 502 || status == 503 || status == 504) {
            return new IOException("The lyrics server is temporarily unavailable (HTTP "
                    + status + "). Try again in a minute.");
        }
        return new IOException("The lyrics server returned HTTP " + status + ". Try again.");
    }

    private static String header(HttpURLConnection connection, String name, String fallback) {
        String value = connection.getHeaderField(name);
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static Result alignment(HttpURLConnection connection, byte[] content, String filename)
            throws IOException {
        long shift;
        try {
            shift = Long.parseLong(header(connection, "X-Timing-Shift-Ms", ""));
        } catch (NumberFormatException e) {
            throw new IOException("The lyrics server returned an invalid timing adjustment.", e);
        }
        String seconds = BigDecimal.valueOf(shift, 3).abs().stripTrailingZeros().toPlainString();
        String title = shift == 0 ? "No shift detected" : seconds + (shift > 0 ? " s later" : " s earlier");
        if (!"0".equals(header(connection, "X-Timing-Sections", "0"))) {
            title = "Timing adjusted by section";
        }
        String confidence = header(connection, "X-Alignment-Confidence", "unknown");
        boolean tentative = !"high".equals(confidence);
        String detail = Character.toUpperCase(confidence.charAt(0)) + confidence.substring(1)
                + " confidence · " + header(connection, "X-Matched-Lines", "?") + " of "
                + header(connection, "X-Candidate-Lines", "?") + " matches agree";
        if ("quick".equals(connection.getHeaderField("X-Sync-Mode"))) {
            detail += "\nQuick sync found consistent timing across the recording.";
        }
        String difference = header(connection, "X-Duration-Difference-Seconds", "unknown");
        if (difference.matches("[0-9]+(\\.[0-9]+)?") && Double.parseDouble(difference) > 2) {
            detail += "\nClosest LRCLIB track differs by " + difference + " s.";
            tentative = true;
        }
        if (tentative) filename = filename.replace(".aligned.lrc", ".tentative.lrc");
        return new Result(content, title, detail, tentative, filename);
    }
}
