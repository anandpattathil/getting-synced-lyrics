package io.syncyolyrics;

import static org.junit.Assert.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.SeekBar;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicReference;

public class StudioTest {
    private static Button button(View view, String caption) {
        if (view instanceof Button && ((Button) view).getText().toString().equals(caption))
            return (Button) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                Button found = button(group.getChildAt(i), caption);
                if (found != null) return found;
            }
        }
        return null;
    }

    @Test
    public void localPlaybackAndEditWithoutServer() throws Exception {
        Instrumentation test = InstrumentationRegistry.getInstrumentation();
        Context context = test.getTargetContext();
        MainActivity screen =
                (MainActivity)
                        test.startActivitySync(
                                new Intent(context, MainActivity.class)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        File file = new File(context.getCacheDir(), "studio-silence.wav");
        // A 3-second PCM recording, generated without a microphone or network.
        ByteBuffer wav = ByteBuffer.allocate(48044).order(ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(UTF_8))
                .putInt(48036)
                .put("WAVEfmt ".getBytes(UTF_8))
                .putInt(16)
                .putShort((short) 1)
                .putShort((short) 1)
                .putInt(8000)
                .putInt(16000)
                .putShort((short) 2)
                .putShort((short) 16)
                .put("data".getBytes(UTF_8))
                .putInt(48000);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(wav.array());
        }
        Timeline timeline =
                new Timeline("[00:01]first word\n[00:02]second word".getBytes(UTF_8), "1000d", 0);
        AtomicReference<String> result = new AtomicReference<>();
        AtomicReference<Studio> window = new AtomicReference<>();
        try {
            test.runOnMainSync(
                    () -> {
                        Studio studio =
                                new Studio(
                                        screen,
                                        Uri.fromFile(file),
                                        timeline,
                                        (bytes, marks) ->
                                                result.set(new String(bytes, UTF_8) + " " + marks));
                        window.set(studio);
                        studio.show();
                    });
            test.waitForIdleSync();
            View root = window.get().getWindow().getDecorView();
            Button play = button(root, "Play");
            assertNotNull(play);
            long timeout = SystemClock.elapsedRealtime() + 8000;
            while (!play.isEnabled() && SystemClock.elapsedRealtime() < timeout) {
                SystemClock.sleep(100);
                test.waitForIdleSync();
            }
            assertTrue(play.isEnabled());
            test.runOnMainSync(play::performClick);
            SystemClock.sleep(500);
            test.runOnMainSync(
                    () -> {
                        assertEquals("Pause", play.getText().toString());
                        SeekBar seek = root.findViewWithTag("studio-seek");
                        assertTrue(seek.getProgress() > 0);
                        button(root, "− Earlier").performClick();
                        button(root, "Apply").performClick();
                    });
            assertTrue(result.get().contains("[00:00.950]first word"));
            assertTrue(result.get().endsWith("950d"));
        } finally {
            test.runOnMainSync(
                    () -> {
                        if (window.get() != null) window.get().dismiss();
                        screen.finishAndRemoveTask();
                    });
            file.delete();
        }
    }
}
