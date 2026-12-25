package io.syncyolyrics;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class LrcTiming {
    private static final Pattern TIME = Pattern.compile(
            "(\\[|<)(\\d{1,8}):([0-5]\\d)(?:[.:](\\d{1,3}))?(\\]|>)");

    static byte[] adjust(byte[] source, int deltaMs) {
        if (deltaMs == 0) return source;
        Matcher match = TIME.matcher(new String(source, StandardCharsets.UTF_8));
        StringBuffer output = new StringBuffer();
        while (match.find()) {
            boolean line = match.group(1).equals("[");
            if (line != match.group(5).equals("]")) continue;
            String fraction = match.group(4);
            int millis = fraction == null ? 0 : Integer.parseInt((fraction + "00").substring(0, 3));
            long time = Long.parseLong(match.group(2)) * 60000
                    + Integer.parseInt(match.group(3)) * 1000 + millis;
            time = Math.max(0, time + deltaMs);
            String clock = String.format(Locale.ROOT, "%02d:%02d", time / 60000, time / 1000 % 60);
            String tail = time % 10 == 0 ? String.format(Locale.ROOT, ".%02d", time % 1000 / 10)
                    : String.format(Locale.ROOT, ".%03d", time % 1000);
            match.appendReplacement(output, match.group(1) + clock + tail + match.group(5));
        }
        return match.appendTail(output).toString().getBytes(StandardCharsets.UTF_8);
    }
}
