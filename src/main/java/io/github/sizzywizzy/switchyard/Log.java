package io.github.sizzywizzy.switchyard;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/**
 * Structured logging: one JSON object per line on stdout.
 *
 * JSON rather than free text because a log line is data. "Which backend served
 * the slow requests?" becomes a filter on a field instead of a regular
 * expression over prose. One line per event because every log collector —
 * {@code docker logs}, Loki, CloudWatch — splits on newlines.
 *
 * Usage: {@code Log.event("request", "backend", "backend-1", "status", 200)} —
 * alternating keys and values after the event name.
 */
final class Log {

    private Log() {
    }

    private static volatile PrintStream out = System.out;

    /** Tests point the log somewhere they can read it back. */
    static void redirect(OutputStream target) {
        out = new PrintStream(target, true, StandardCharsets.UTF_8);
    }

    static void event(String event, Object... keysAndValues) {
        StringBuilder line = new StringBuilder(160);
        line.append("{\"ts\":\"").append(Instant.now()).append("\",\"event\":");
        quote(line, event);
        for (int i = 0; i + 1 < keysAndValues.length; i += 2) {
            line.append(',');
            quote(line, String.valueOf(keysAndValues[i]));
            line.append(':');
            Object value = keysAndValues[i + 1];
            if (value instanceof Number || value instanceof Boolean) {
                line.append(value);                     // bare: 200, 1.5, true
            } else {
                quote(line, String.valueOf(value));
            }
        }
        line.append('}');
        // One println call per event. PrintStream holds its own lock for the whole
        // call, so lines from different threads never interleave mid-line.
        out.println(line);
    }

    /** Appends {@code s} as a JSON string, escaping what JSON requires. */
    private static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
