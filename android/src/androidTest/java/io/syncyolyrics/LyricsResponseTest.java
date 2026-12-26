package io.syncyolyrics;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

public class LyricsResponseTest {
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
