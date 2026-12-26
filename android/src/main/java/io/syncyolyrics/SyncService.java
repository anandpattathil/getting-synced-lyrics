package io.syncyolyrics;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class SyncService extends Service {
    private static final int PROGRESS = 1, COMPLETE = 2;
    private static final String RUNNING_CHANNEL = "progress", RESULT_CHANNEL = "results";
    static final String SHOW_RESULT = "io.syncyolyrics.SHOW_RESULT";

    // Activity and service share the main thread. Detach the screen while it is
    // hidden; the service owns the transfer and the most recent result.
    interface Listener {
        void render(Job job);
    }

    static final class Job {
        final long started = SystemClock.elapsedRealtime();
        String stage;
        int percent = -1;
        LyricsClient.Result result;
        String message;
        boolean saved;

        Job(boolean audio) {
            stage = audio ? "Sending MP3…" : "Searching for lyrics…";
        }
    }

    private static Job current;
    private static Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private NotificationManager notifications;
    private PowerManager.WakeLock wakeLock;
    private boolean working;

    static void attach(Listener screen) {
        listener = screen;
        if (current != null) screen.render(current);
    }

    static void detach(Listener screen) {
        if (listener == screen) listener = null;
    }

    static boolean hasJob() {
        return current != null;
    }

    static void clearFinished(Context context) {
        if (current != null && current.stage != null) return;
        current = null;
        SharedPreferences prefs = context.getSharedPreferences("sync", MODE_PRIVATE);
        if (!prefs.contains("last")) return;
        if (prefs.getBoolean("retry", false)) LrcStorage.discardRetry(context);
        prefs.edit().remove("last").remove("retry").remove("prompt").apply();
        context.getSystemService(NotificationManager.class).cancel(COMPLETE);
    }

    static void start(Context context, Uri audio, Uri lrc, String query, boolean quick, long durationMs) {
        if (current != null && current.stage != null) return;
        Intent request = new Intent(context, SyncService.class)
                .putExtra("autoSave", context.getSharedPreferences("sync", MODE_PRIVATE)
                        .getBoolean("autoSave", false))
                .putExtra("audio", audio).putExtra("lyrics", lrc)
                .putExtra("query", query).putExtra("quick", quick).putExtra("durationMs", durationMs);
        if (audio != null) {
            // Keep the picker grants with the service even if the task is dismissed.
            ClipData data = ClipData.newRawUri("MP3", audio);
            if (lrc != null) data.addItem(new ClipData.Item(lrc));
            request.setClipData(data);
            request.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(request);
        else context.startService(request);
        current = new Job(audio != null);
        if (listener != null) listener.render(current);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        notifications = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26) {
            notifications.createNotificationChannel(new NotificationChannel(
                    RUNNING_CHANNEL, "Sync progress", NotificationManager.IMPORTANCE_LOW));
            notifications.createNotificationChannel(new NotificationChannel(
                    RESULT_CHANNEL, "Sync results", NotificationManager.IMPORTANCE_DEFAULT));
        }
        wakeLock = getSystemService(PowerManager.class).newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "SyncYoLyrics:transfer");
    }

    @Override
    public int onStartCommand(Intent request, int flags, int startId) {
        if (working) return START_NOT_STICKY;
        Uri audio = request.getParcelableExtra("audio");
        Uri lrc = request.getParcelableExtra("lyrics");
        String query = request.getStringExtra("query");
        boolean quick = request.getBooleanExtra("quick", true);
        boolean autoSave = request.getBooleanExtra("autoSave", false);
        long durationMs = request.getLongExtra("durationMs", 0);
        if (current == null) current = new Job(audio != null);
        working = true;
        try {
            startForeground(PROGRESS, progressNotification());
        } catch (IllegalStateException | SecurityException failure) {
            finish(null, "Could not start background sync. Try again with the app open.", false);
            return START_NOT_STICKY;
        }
        notifications.cancel(COMPLETE);
        wakeLock.acquire(20 * 60_000L);
        worker.execute(() -> process(audio, lrc, query, quick, autoSave, durationMs));
        return START_NOT_STICKY;
    }

    private void process(Uri audio, Uri lrc, String query, boolean quick, boolean autoSave, long durationMs) {
        LyricsClient.Result result;
        try {
            result = LyricsClient.fetch(getContentResolver(), audio, lrc, query, quick, durationMs, this::progress);
        } catch (IOException | RuntimeException error) {
            String detail = error instanceof IOException && error.getMessage() != null
                    ? error.getMessage() : "Could not sync lyrics. Check your files and connection.";
            main.post(() -> finish(null, detail, false));
            return;
        }
        String notice = result.tentative ? result.title + ". " : "";
        if (!autoSave) {
            boolean stored = LrcStorage.keepForRetry(this, result);
            main.post(() -> finish(result, notice + "Choose where to save " + result.filename, false, stored));
            return;
        }
        progress("Saving LRC…", -1);
        try {
            String name = LrcStorage.save(getContentResolver(), result);
            main.post(() -> finish(result, notice + "Saved in Downloads/SyncYoLyrics/" + name, true));
        } catch (IOException | RuntimeException error) {
            boolean stored = LrcStorage.keepForRetry(this, result);
            main.post(() -> finish(result, "Could not save automatically. Choose a folder to save the LRC.",
                    false, stored));
        }
    }

    private void progress(String stage, int percent) {
        main.post(() -> {
            if (!working) return;
            current.stage = stage;
            current.percent = percent;
            if (listener != null) listener.render(current);
            notifyIfAllowed(PROGRESS, progressNotification());
        });
    }

    private Notification.Builder notification(String channel) {
        Intent open = new Intent(this, MainActivity.class).setAction(SHOW_RESULT)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent tap = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, channel) : new Notification.Builder(this);
        return builder.setSmallIcon(R.drawable.ic_sync).setContentIntent(tap)
                .setColor(0xff33c59e).setVisibility(Notification.VISIBILITY_PRIVATE);
    }

    private Notification progressNotification() {
        int percent = current.percent;
        String text = percent < 0 ? current.stage : current.stage + " · " + percent + "%";
        Notification.Builder builder = notification(RUNNING_CHANNEL)
                .setContentTitle("SyncYoLyrics").setContentText(text)
                .setProgress(100, Math.max(0, percent), percent < 0)
                .setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - current.started))
                .setUsesChronometer(true).setOnlyAlertOnce(true).setOngoing(true);
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return builder.build();
    }

    private void notifyIfAllowed(int id, Notification notification) {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            try {
                notifications.notify(id, notification);
            } catch (SecurityException ignored) {
                // Notification access can change during a transfer.
            }
        }
    }

    private void finish(LyricsClient.Result result, String message, boolean saved) {
        finish(result, message, saved, false);
    }

    private void finish(LyricsClient.Result result, String message, boolean saved, boolean stored) {
        if (!working) return;
        working = false;
        current.result = result;
        current.message = message;
        current.stage = null;
        current.saved = saved;
        String title;
        if (result == null) title = "Lyrics request failed";
        else if (!saved) title = stored ? "Tap to save your LRC" : "LRC could not be saved";
        else title = result.tentative ? "Tentative LRC saved · Review timing" : "LRC saved";
        String last = result != null && !saved && !stored
                ? "The LRC could not be saved. Run the search or sync again." : title + "\n" + message;
        getSharedPreferences("sync", MODE_PRIVATE).edit()
                .putString("last", last).putBoolean("retry", stored)
                .putBoolean("prompt", result != null && !saved).apply();
        try {
            stopForeground(true);
            notifyIfAllowed(COMPLETE, notification(RESULT_CHANNEL).setContentTitle(title)
                    .setContentText(message).setStyle(new Notification.BigTextStyle().bigText(message))
                    .setAutoCancel(true).build());
        } finally {
            if (wakeLock.isHeld()) wakeLock.release();
            stopSelf();
        }
        if (listener != null) listener.render(current);
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        finish(null, "Android stopped this transfer. Try again later.", false);
    }

    @Override
    public void onDestroy() {
        working = false;
        worker.shutdownNow();
        if (wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
