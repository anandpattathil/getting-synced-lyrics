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
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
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
        volatile boolean canceled;
        boolean batch;
        volatile HttpURLConnection active;
        byte[] choice;
        Uri audio;
        final long started = SystemClock.elapsedRealtime();
        String stage;
        int percent = -1;
        LyricsClient.Result result;
        String message;
        boolean saved;

        Job(boolean audio) {
            stage = audio ? "Checking recording…" : "Searching for lyrics…";
        }
    }

    private static Job current;
    private static Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private NotificationManager notifications;
    private PowerManager.WakeLock wakeLock;
    private boolean working;
    private Job running;
    private String prefix = "";
    private static volatile Cached cached;

    static void clearCache() {
        cached = null;
    }

    private static final class Cached {
        final byte[] key;
        final LyricsClient.Result result;
        final long when = SystemClock.elapsedRealtime();

        Cached(byte[] key, LyricsClient.Result result) {
            this.key = key;
            this.result = result;
        }
    }

    static void cancelCurrent() {
        Job job = current;
        if (job == null || job.stage == null) return;
        job.canceled = true;
        job.stage = "Canceling…";
        if (listener != null) listener.render(job);
        HttpURLConnection connection = job.active;
        if (connection != null) new Thread(connection::disconnect).start();
    }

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
        start(context, audio, lrc, query, quick, durationMs, null, "", null);
    }

    static void start(
            Context context,
            Uri audio,
            Uri lrc,
            String query,
            boolean quick,
            long durationMs,
            byte[] choice,
            String language,
            ArrayList<Uri> batch) {
        if (current != null && current.stage != null) return;
        Intent request =
                new Intent(context, SyncService.class)
                        .putExtra(
                                "autoSave",
                                context.getSharedPreferences("sync", MODE_PRIVATE)
                                        .getBoolean("autoSave", false))
                        .putExtra("audio", audio)
                        .putExtra("lyrics", lrc)
                        .putExtra("query", query)
                        .putExtra("quick", quick)
                        .putExtra("durationMs", durationMs)
                        .putExtra("language", language)
                        .putParcelableArrayListExtra("batch", batch);
        if (audio != null) {
            // Keep the picker grants with the service even if the task is dismissed.
            ClipData data = ClipData.newRawUri("MP3", audio);
            if (lrc != null) data.addItem(new ClipData.Item(lrc));
            if (batch != null) for (Uri uri : batch) data.addItem(new ClipData.Item(uri));
            request.setClipData(data);
            request.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(request);
        else context.startService(request);
        current = new Job(audio != null);
        current.choice = choice;
        current.audio = batch == null ? audio : null;
        current.batch = batch != null;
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
        if ("cancel".equals(request.getAction())) {
            if (working) cancelCurrent();
            else stopSelf();
            return START_NOT_STICKY;
        }
        if (working) return START_NOT_STICKY;
        Uri audio = request.getParcelableExtra("audio");
        Uri lrc = request.getParcelableExtra("lyrics");
        String query = request.getStringExtra("query");
        boolean quick = request.getBooleanExtra("quick", true);
        boolean autoSave = request.getBooleanExtra("autoSave", false);
        long durationMs = request.getLongExtra("durationMs", 0);
        if (current == null) current = new Job(audio != null);
        running = current;
        String language = request.getStringExtra("language");
        ArrayList<Uri> batch = request.getParcelableArrayListExtra("batch");
        working = true;
        try {
            startForeground(PROGRESS, progressNotification());
        } catch (IllegalStateException | SecurityException failure) {
            finish(null, "Could not start background sync. Try again with the app open.", false);
            return START_NOT_STICKY;
        }
        notifications.cancel(COMPLETE);
        wakeLock.acquire(20 * 60_000L);
        worker.execute(
                () -> {
                    if (batch != null) processBatch(batch, quick, autoSave, language);
                    else process(audio, lrc, query, quick, autoSave, durationMs, language);
                });
        return START_NOT_STICKY;
    }

    private final LyricsClient.Progress transfer =
            new LyricsClient.Progress() {
                public boolean canceled() {
                    return running.canceled || Thread.currentThread().isInterrupted();
                }

                public void watch(HttpURLConnection connection) {
                    running.active = connection;
                }

                public void update(String stage, int percent) {
                    progress(stage, percent);
                }
            };

    private byte[] key(Uri audio, byte[] lyrics, String query, String language, boolean quick)
            throws IOException {
        try (InputStream stream = getContentResolver().openInputStream(audio)) {
            if (stream == null) throw new IOException("Could not open the recording.");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] block = new byte[32768];
            int count;
            while ((count = stream.read(block)) != -1) {
                if (transfer.canceled()) throw new IOException("Canceled");
                digest.update(block, 0, count);
            }
            byte[] song = digest.digest();
            byte[] source =
                    digest.digest(
                            lyrics == null
                                    ? query.getBytes(java.nio.charset.StandardCharsets.UTF_8)
                                    : lyrics);
            digest.update(song);
            digest.update(source);
            digest.update((byte) (lyrics == null ? 0 : 1));
            digest.update((byte) (quick ? 1 : 0));
            return digest.digest(
                    (language + "\n" + audio).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private LyricsClient.Result fetch(
            Uri audio, byte[] lyrics, String query, boolean quick, long duration, String language)
            throws IOException {
        if (transfer.canceled()) throw new IOException("Canceled");
        byte[] key = null;
        if (audio != null) {
            progress("Checking recent sync…", -1);
            key = key(audio, lyrics, query, language, quick);
            Cached last = cached;
            if (last != null
                    && SystemClock.elapsedRealtime() - last.when < 600000
                    && Arrays.equals(last.key, key)) {
                LyricsClient.Result r = last.result;
                return new LyricsClient.Result(
                        r.content,
                        r.title,
                        r.detail + "\nReused recent sync · No upload",
                        r.tentative,
                        r.filename,
                        r.marks);
            }
        }
        LyricsClient.Result result =
                LyricsClient.fetch(
                        getContentResolver(),
                        audio,
                        lyrics,
                        query,
                        quick,
                        duration,
                        transfer,
                        language);
        running.active = null;
        if (transfer.canceled()) throw new IOException("Canceled");
        if (key != null && !result.filename.endsWith(".original.lrc"))
            cached = new Cached(key, result);
        return result;
    }

    private void processBatch(
            ArrayList<Uri> items, boolean quick, boolean autoSave, String language) {
        int done = 0, saved = 0, tentative = 0;
        StringBuilder errors = new StringBuilder();
        for (int i = 0; i < items.size() && !transfer.canceled(); i++) {
            prefix = (i + 1) + " / " + items.size() + " · ";
            Uri uri = items.get(i);
            String name = "File " + (i + 1);
            try {
                LyricsClient.Document file = new LyricsClient.Document(getContentResolver(), uri);
                name = file.name;
                MainActivity.RecordingInfo info = MainActivity.recordingInfo(this, file);
                LyricsClient.Result r =
                        fetch(uri, null, info.query, quick, info.durationMs, language);
                if (!LrcStorage.remember(this, r))
                    throw new IOException("Could not store in History");
                done++;
                if (r.tentative) tentative++;
                if (autoSave) {
                    LrcStorage.save(getContentResolver(), r);
                    saved++;
                }
            } catch (IOException | RuntimeException ex) {
                if (!transfer.canceled())
                    errors.append("\n").append(name).append(" · ").append(ex.getMessage());
            }
        }
        String report =
                (transfer.canceled() ? "Stopped. " : "")
                        + done
                        + " of "
                        + items.size()
                        + " in History · "
                        + tentative
                        + " to review"
                        + (autoSave ? " · " + saved + " auto-saved" : "")
                        + errors;
        main.post(() -> finish(null, report, false));
    }

    private void process(
            Uri audio,
            Uri lrc,
            String query,
            boolean quick,
            boolean autoSave,
            long durationMs,
            String language) {
        LyricsClient.Result result;
        try {
            byte[] source =
                    lrc == null
                            ? running.choice
                            : LyricsClient.localLyrics(getContentResolver(), lrc);
            running.choice = null;
            result = fetch(audio, source, query, quick, durationMs, language);
            LrcStorage.remember(this, result);
        } catch (IOException | RuntimeException error) {
            String detail =
                    transfer.canceled()
                            ? "Transfer canceled."
                            : error instanceof IOException && error.getMessage() != null
                                    ? error.getMessage()
                                    : "Could not sync lyrics. Check your files and connection.";
            main.post(() -> finish(null, detail, false));
            return;
        }
        String notice = result.tentative ? result.title + ". " : "";
        if (!autoSave) {
            boolean stored = LrcStorage.keepForRetry(this, result);
            main.post(
                    () ->
                            finish(
                                    result,
                                    notice + "Choose where to save " + result.filename,
                                    false,
                                    stored));
            return;
        }
        progress("Saving LRC…", -1);
        try {
            String name = LrcStorage.save(getContentResolver(), result);
            main.post(
                    () -> finish(result, notice + "Saved in Downloads/SyncYoLyrics/" + name, true));
        } catch (IOException | RuntimeException error) {
            boolean stored = LrcStorage.keepForRetry(this, result);
            main.post(
                    () ->
                            finish(
                                    result,
                                    "Could not save automatically. Choose a folder to save the"
                                        + " LRC.",
                                    false,
                                    stored));
        }
    }

    private void progress(String stage, int percent) {
        String fullStage = prefix + stage;
        main.post(
                () -> {
                    if (!working || current != running || running.canceled) return;
                    current.stage = fullStage;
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
        Intent cancel = new Intent(this, SyncService.class).setAction("cancel");
        builder.addAction(
                R.drawable.ic_sync,
                "Cancel",
                PendingIntent.getService(
                        this,
                        1,
                        cancel,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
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
        if (!prefix.isEmpty()) title = "Batch finished";
        else if (result == null)
            title = current.canceled ? "Transfer canceled" : "Lyrics request failed";
        else if (!saved) title = stored ? "Tap to save your LRC" : "LRC could not be saved";
        else title = result.tentative ? "Tentative LRC saved · Review timing" : "LRC saved";
        String last =
                result != null && !saved && !stored
                        ? "The LRC could not be saved. Run the search or sync again."
                        : title + "\n" + message;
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
        if (running != null && running.stage != null) running.canceled = true;
        worker.shutdownNow();
        if (wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
