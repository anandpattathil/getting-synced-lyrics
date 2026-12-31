package io.syncyolyrics;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

final class LrcStorage {
    private static final String FOLDER = "SyncYoLyrics";
    private static final String RETRY_FILE = "unsaved-lrc";

    static String mimeType() {
        // Ask the provider's platform mapping so duplicate names keep their .lrc suffix.
        String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension("lrc");
        return type == null ? "application/octet-stream" : type;
    }

    // Keep the latest unsaved result across process death without retaining the recording.
    static boolean keepForRetry(Context context, LyricsClient.Result result) {
        return write(context, RETRY_FILE, result);
    }

    private static boolean write(Context context, String key, LyricsClient.Result result) {
        try (DataOutputStream out =
                new DataOutputStream(context.openFileOutput(key, Context.MODE_PRIVATE))) {
            out.writeUTF(result.filename);
            out.writeUTF(result.title);
            out.writeUTF(result.detail);
            out.writeBoolean(result.tentative);
            out.writeInt(result.content.length);
            out.write(result.content);
            out.writeUTF(result.marks);
            return true;
        } catch (IOException | SecurityException failure) {
            context.deleteFile(key);
            return false;
        }
    }

    static LyricsClient.Result readRetry(Context context) throws IOException {
        return read(context, RETRY_FILE);
    }

    static LyricsClient.Result read(Context context, String key) throws IOException {
        try (DataInputStream in = new DataInputStream(context.openFileInput(key))) {
            String filename = in.readUTF();
            String title = in.readUTF();
            String detail = in.readUTF();
            boolean tentative = in.readBoolean();
            int length = in.readInt();
            if (length <= 0 || length > 4 * 1024 * 1024) throw new IOException();
            byte[] content = new byte[length];
            in.readFully(content);
            String marks = in.available() > 0 ? in.readUTF() : "";
            return new LyricsClient.Result(content, title, detail, tentative, filename, marks);
        } catch (IOException | SecurityException failure) {
            throw new IOException(
                    "Could not restore the LRC. Run the search or sync again.", failure);
        }
    }

    static void discardRetry(Context context) {
        context.deleteFile(RETRY_FILE);
    }

    static synchronized java.util.List<String> history(Context context) {
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (String name : context.fileList()) if (name.startsWith("recent-")) ids.add(name);
        java.util.Collections.sort(ids, java.util.Collections.reverseOrder());
        return ids;
    }

    static synchronized boolean remember(Context context, LyricsClient.Result result) {
        String key = "recent-" + System.currentTimeMillis() + "-" + System.nanoTime();
        if (!write(context, key, result)) return false;
        java.util.List<String> ids = history(context);
        for (int i = 12; i < ids.size(); i++) context.deleteFile(ids.get(i));
        return true;
    }

    static synchronized String summary(Context context, String id) throws IOException {
        try (DataInputStream in = new DataInputStream(context.openFileInput(id))) {
            return in.readUTF() + "\n" + in.readUTF();
        }
    }

    static synchronized void clearHistory(Context context) {
        for (String id : history(context)) context.deleteFile(id);
        LyricsClient.clearCache();
        SyncService.clearCache();
    }

    static String save(ContentResolver resolver, LyricsClient.Result result) throws IOException {
        if (Build.VERSION.SDK_INT < 29) return saveLegacy(result);

        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, result.filename);
        values.put(MediaStore.Downloads.MIME_TYPE, mimeType());
        values.put(
                MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER);
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Could not create the LRC.");
        try {
            try (OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) throw new IOException("Could not open the LRC.");
                out.write(result.content);
            }
            values.clear();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1) {
                throw new IOException("Could not publish the LRC.");
            }
        } catch (IOException | RuntimeException failure) {
            resolver.delete(uri, null, null);
            throw failure;
        }
        // MediaStore assigns a unique name if the song has already been saved.
        String[] columns = {MediaStore.Downloads.DISPLAY_NAME};
        try (Cursor cursor = resolver.query(uri, columns, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) return cursor.getString(0);
        } catch (RuntimeException ignored) {
            // The write already succeeded, even if a provider cannot report the name.
        }
        return result.filename;
    }

    @SuppressWarnings("deprecation")
    private static String saveLegacy(LyricsClient.Result result) throws IOException {
        File directory = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), FOLDER);
        if (!directory.isDirectory() && !directory.mkdirs())
            throw new IOException("Downloads unavailable.");
        File file = new File(directory, result.filename);
        String stem = result.filename.substring(0, result.filename.length() - 4);
        for (int copy = 1; !file.createNewFile(); copy++) {
            file = new File(directory, stem + " (" + copy + ").lrc");
        }
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(result.content);
        } catch (IOException failure) {
            file.delete();
            throw failure;
        }
        return file.getName();
    }
}
