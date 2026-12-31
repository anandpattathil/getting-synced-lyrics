package io.syncyolyrics;

import static org.junit.Assert.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class LyricsResponseTest {
    @Test
    public void versionsAreRankedAndPreserveFileNames() throws Exception {
        byte[] data =
                ("[{\"duration\":240,\"syncedLyrics\":\"[00:01]other\"},"
                     + "{\"duration\":215,\"artistName\":\"Example\",\"trackName\":\"Sample\","
                     + "\"syncedLyrics\":\"[00:02]best\"}]")
                        .getBytes(UTF_8);
        java.util.List<CatalogMatch> versions = CatalogMatch.rank(data, "Sample Example", 215000);
        assertEquals(2, versions.size());
        assertTrue(versions.get(0).description().contains("Sample Example"));
        assertEquals("Test [Live] (1)", LyricsClient.audioStem("Test [Live] (1).mp3.mpeg"));
        assertEquals("audio.song", LyricsClient.audioStem("audio.song.flac"));
    }

    @Test
    public void respectsBothRetryAfterFormatsAndMissingHeader() throws Exception {
        assertEquals(60000, LyricsClient.RateLimit.retryDelayMs(response(429, "text/html", null)));
        assertEquals(120000, LyricsClient.RateLimit.retryDelayMs(retryAfter("120")));
        assertEquals(
                90000,
                LyricsClient.RateLimit.retryDelayMs(retryAfter("Wed, 21 Oct 2015 07:29:30 GMT")));
    }

    private static HttpURLConnection retryAfter(String delay) throws IOException {
        return new HttpURLConnection(new URL("http://localhost")) {
            @Override public void connect() {}
            @Override public void disconnect() {}
            @Override public boolean usingProxy() { return false; }
            @Override public String getHeaderField(String name) {
                return "Date".equalsIgnoreCase(name) ? "Wed, 21 Oct 2015 07:28:00 GMT" : delay;
            }
        };
    }

    @Test
    public void ignoresUntimedEntriesAndPrefersMatchingArtistWithinTolerance() throws Exception {
        byte[] data = ("[{\"trackName\":\"Sample\",\"syncedLyrics\":null},"
                + "{\"trackName\":\"Sample\",\"duration\":215,\"syncedLyrics\":\"[00:01]other\"},"
                + "{\"trackName\":\"Sample\",\"artistName\":\"Example\",\"duration\":216,"
                + "\"syncedLyrics\":\"[00:05]correct\"}]").getBytes(UTF_8);
        CatalogMatch match = CatalogMatch.select(data, "Sample Example", 215000);
        assertFalse(match.matches("Sample Example", 200000));
        LyricsClient.Result result = match.result("Test", null);
        assertEquals("Test.lrc", result.filename);
        assertArrayEquals("[00:05]correct".getBytes(UTF_8), result.content);
        assertNull(CatalogMatch.select("[]".getBytes(UTF_8), "Song", 0));
    }

    @Test
    public void searchesLiteralNamesBeforeTryingTitleAndArtist() throws Exception {
        assertEquals("q=Stand+By+Me", CatalogMatch.searchParams("Stand By Me").get(0));
        assertEquals("q=Way+To+You+MAAPS",
                CatalogMatch.searchParams("Way To You (Official Audio) MAAPS.mp3").get(1));
        assertEquals("track_name=Way+To+You&artist_name=MAAPS",
                CatalogMatch.searchParams("Way To You by MAAPS").get(1));
    }

    @Test
    public void unverifiedTimingIsNotReportedAsAConfirmedZeroShift() throws Exception {
        HttpURLConnection connection = new HttpURLConnection(new URL("http://localhost")) {
            @Override public void connect() {}
            @Override public void disconnect() {}
            @Override public boolean usingProxy() { return false; }
            @Override public String getHeaderField(String key) {
                if ("X-Sync-Mode".equals(key)) return "original";
                if ("X-Timing-Shift-Ms".equals(key)) return "0";
                return null;
            }
        };
        byte[] lrc = "[00:03.21]sample".getBytes(UTF_8);
        LyricsClient.Result result = LyricsClient.alignment(connection, lrc, "Song.aligned.lrc");
        assertTrue(result.tentative);
        assertEquals("Original timing kept", result.title);
        assertEquals("Song.original.lrc", result.filename);
        assertArrayEquals(lrc, result.content);
    }

    @Test
    public void htmlResponseIsRejectedBeforeReadingIt() throws Exception {
        IOException failure = assertThrows(IOException.class,
                () -> LyricsClient.readLyrics(response(200, "text/html", null)));
        assertTrue(failure.getMessage().contains("unexpected response"));
    }

    @Test
    public void reportsStatusWhenErrorBodyIsOversized() throws Exception {
        IOException failure = assertThrows(IOException.class,
                () -> LyricsClient.readLyrics(response(504, "application/json", new byte[20_000])));
        assertTrue(failure.getMessage().contains("HTTP 504"));
    }

    @Test
    public void preservesReadableServerError() throws Exception {
        byte[] body = "{\"detail\":\"Try including the artist name.\"}".getBytes(UTF_8);
        IOException failure = assertThrows(IOException.class,
                () -> LyricsClient.readLyrics(response(404, "application/json", body)));
        assertEquals("Try including the artist name.", failure.getMessage());
    }

    @Test
    public void appliesSizeLimitOnlyToLyrics() throws Exception {
        byte[] body = new byte[4 * 1024 * 1024 + 1];
        IOException failure = assertThrows(IOException.class,
                () -> LyricsClient.readLyrics(response(200, "text/plain; charset=utf-8", body)));
        assertTrue(failure.getMessage().contains("4 MB limit"));
    }

    private static HttpURLConnection response(int status, String type, byte[] body) throws IOException {
        return new HttpURLConnection(new URL("http://localhost")) {
            @Override public void connect() {}
            @Override public void disconnect() {}
            @Override public boolean usingProxy() { return false; }
            @Override public int getResponseCode() { return status; }
            @Override public String getHeaderField(String key) {
                return key.equalsIgnoreCase("Content-Type") ? type : null;
            }
            @Override public InputStream getInputStream() {
                assertNotNull("Response body should not be read", body);
                return new ByteArrayInputStream(body);
            }
            @Override public InputStream getErrorStream() {
                assertNotNull("Error page should not be read", body);
                return new ByteArrayInputStream(body);
            }
        };
    }
}
