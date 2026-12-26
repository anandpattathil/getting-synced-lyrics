package io.syncyolyrics;

import android.Manifest;
import android.app.Instrumentation;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.service.notification.StatusBarNotification;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLStreamHandler;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

public class BackgroundTest {
    private static final byte[] LRC = "[00:01.23]<00:01.235>sample".getBytes(UTF_8);

    @Test
    public void adjustLineAndWordTime() {
        assertEquals("[00:01.13]<00:01.135>sample", new String(LrcTiming.adjust(LRC, -100), UTF_8));
        assertEquals("[00:00.00]<00:00.00>sample", new String(LrcTiming.adjust(LRC, -2000), UTF_8));
        assertEquals("[01:01.23]<01:01.235>sample", new String(LrcTiming.adjust(LRC, 60000), UTF_8));
    }

    @Test
    public void saveAfterTaskDismissal() throws Exception {
        Instrumentation test = InstrumentationRegistry.getInstrumentation();
        Context context = test.getTargetContext();
        test.getUiAutomation().grantRuntimePermission(context.getPackageName(), Manifest.permission.POST_NOTIFICATIONS);
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        CountDownLatch release = new CountDownLatch(1);
        // Hold the test-only response until the UI task has been dismissed.
        URL.setURLStreamHandlerFactory(protocol -> !"https".equals(protocol) ? null : new URLStreamHandler() {
            @Override protected HttpURLConnection openConnection(URL url) {
                return new HttpURLConnection(url) {
                    public void connect() {}
                    public void disconnect() {}
                    public boolean usingProxy() { return false; }
                    public int getResponseCode() { return 200; }
                    public String getHeaderField(String key) {
                        return key.equalsIgnoreCase("Content-Type") ? "text/plain" : null;
                    }
                    public InputStream getInputStream() {
                        try {
                            if (!release.await(20, TimeUnit.SECONDS)) throw new IllegalStateException();
                        } catch (InterruptedException e) {
                            throw new IllegalStateException(e);
                        }
                        return new ByteArrayInputStream(LRC);
                    }
                };
            }
        });
        String query = "BackgroundTest" + SystemClock.elapsedRealtime();
        SharedPreferences prefs = context.getSharedPreferences("sync", Context.MODE_PRIVATE);
        prefs.edit().putBoolean("autoSave", true).apply();
        MainActivity screen = (MainActivity) test.startActivitySync(
                new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        test.waitForIdleSync();
        test.runOnMainSync(() -> SyncService.start(screen, null, null, query, false));
        try {
            assertTrue((waitFor(notifications, "progress").flags & Notification.FLAG_ONGOING_EVENT) != 0);
            test.runOnMainSync(screen::finishAndRemoveTask);
            test.waitForIdleSync();
            assertTrue(screen.isFinishing());
        } finally {
            release.countDown();
        }
        Notification done = waitFor(notifications, "results");
        String detail = done.extras.getString(Notification.EXTRA_TEXT);
        assertTrue(detail, detail.contains("Downloads/SyncYoLyrics/" + query + ".lrc"));
        Uri downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        try (Cursor cursor = context.getContentResolver().query(downloads,
                new String[]{MediaStore.Downloads._ID}, MediaStore.Downloads.DISPLAY_NAME + "=?",
                new String[]{query + ".lrc"}, null)) {
            assertTrue(cursor.moveToFirst());
            Uri uri = Uri.withAppendedPath(downloads, cursor.getString(0));
            try (InputStream file = context.getContentResolver().openInputStream(uri)) {
                assertArrayEquals(LRC, file.readAllBytes());
            } finally {
                context.getContentResolver().delete(uri, null, null);
            }
        }

        // Reuse the test-only URL handler with the default save setting.
        prefs.edit().remove("autoSave").apply();
        test.runOnMainSync(() -> SyncService.clearFinished(context));
        MainActivity manual = (MainActivity) test.startActivitySync(
                new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        test.waitForIdleSync();
        IntentFilter picker = new IntentFilter(Intent.ACTION_CREATE_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.addDataType("*/*");
        Instrumentation.ActivityMonitor monitor = test.addMonitor(picker,
                new Instrumentation.ActivityResult(android.app.Activity.RESULT_CANCELED, null), true);
        try {
            test.runOnMainSync(() -> SyncService.start(manual, null, null, query, false));
            long deadline = SystemClock.elapsedRealtime() + 10000;
            while (monitor.getHits() == 0 && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(100);
            }
            test.waitForIdleSync();
            assertEquals(1, monitor.getHits());
            assertArrayEquals(LRC, LrcStorage.readRetry(context).content);
            try (Cursor cursor = context.getContentResolver().query(downloads,
                    new String[]{MediaStore.Downloads._ID}, MediaStore.Downloads.DISPLAY_NAME + "=?",
                    new String[]{query + ".lrc"}, null)) {
                assertFalse(cursor.moveToFirst());
            }
        } finally {
            test.removeMonitor(monitor);
            test.runOnMainSync(() -> {
                SyncService.clearFinished(context);
                manual.finishAndRemoveTask();
            });
        }
    }

    private Notification waitFor(NotificationManager manager, String channel) {
        long deadline = SystemClock.elapsedRealtime() + 10000;
        while (SystemClock.elapsedRealtime() < deadline) {
            for (StatusBarNotification item : manager.getActiveNotifications()) {
                if (channel.equals(item.getNotification().getChannelId())) return item.getNotification();
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("No " + channel + " notification");
    }
}
