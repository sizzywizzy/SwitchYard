package io.github.sizzywizzy.switchyard;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/** The few pieces of HTTP/1.1 parsing that the proxy, the health checker and the test backend share. */
final class Http {

    /** Largest request or response head we accept. nginx's default is 8 KB per buffer; 64 KB is generous. */
    static final int MAX_HEAD = 64 * 1024;

    /** Largest request body we will buffer. Bodies are held in memory, so this is a memory-safety limit. */
    static final int MAX_BODY = 10 * 1024 * 1024;

    private Http() {
    }

    /** The head never ended within the size limit. A client doing this is broken or hostile. */
    static final class HeadTooLargeException extends IOException {
        HeadTooLargeException(int max) {
            super("head larger than " + max + " bytes");
        }
    }

    /** Same as {@link #readHead(InputStream, int)} with the default limit. */
    static byte[] readHead(InputStream in) throws IOException {
        return readHead(in, MAX_HEAD);
    }

    /**
     * Reads a message head — first line, headers, and the blank line that ends
     * them — as raw bytes. Reads one byte at a time and stops EXACTLY at the blank
     * line, so whatever follows (the body) is still in the stream for the next reader.
     *
     * @return the head including its final {@code \r\n\r\n}, or {@code null} if the
     *         stream ended first (the peer hung up)
     * @throws HeadTooLargeException if {@code max} bytes arrive without a blank line
     */
    static byte[] readHead(InputStream in, int max) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(512);
        int last4 = 0;                                  // the last four bytes seen, packed into one int
        int b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            last4 = (last4 << 8) | b;                   // slide the window along by one byte
            if (last4 == 0x0D0A0D0A) {                  // \r \n \r \n — end of the head
                return buf.toByteArray();
            }
            if (buf.size() >= max) {
                throw new HeadTooLargeException(max);
            }
        }
        return null;
    }

    /** The head split into lines: first line, then one per header. No blank line. */
    static List<String> lines(byte[] head) {
        // ISO-8859-1 maps every byte to exactly one char, so no byte can be mangled.
        return List.of(new String(head, StandardCharsets.ISO_8859_1).split("\r\n"));
    }

    /** The value of the first header called {@code name}, trimmed, or {@code null}. Names are case-insensitive. */
    static String header(List<String> headLines, String name) {
        String prefix = name.toLowerCase(Locale.ROOT) + ":";
        for (int i = 1; i < headLines.size(); i++) {    // line 0 is the request/status line, not a header
            String line = headLines.get(i);
            if (line.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                return line.substring(prefix.length()).trim();
            }
        }
        return null;
    }

    /** True if {@code line} is the header called {@code name}. */
    static boolean isHeader(String line, String name) {
        return line.regionMatches(true, 0, name + ":", 0, name.length() + 1);
    }

    /**
     * The Content-Length value, or 0 when the header is absent.
     *
     * @throws NumberFormatException if the value is not a non-negative integer
     */
    static int contentLength(List<String> headLines) {
        for (String line : headLines) {
            if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                int n = Integer.parseInt(line.substring("content-length:".length()).trim());
                if (n < 0) {
                    throw new NumberFormatException("negative Content-Length");
                }
                return n;
            }
        }
        return 0;
    }

    /** The status code out of a status line such as {@code HTTP/1.1 200 OK}, or -1 if it is not one. */
    static int statusCode(String statusLine) {
        String[] parts = statusLine.split(" ", 3);
        if (parts.length < 2 || !parts[0].startsWith("HTTP/")) {
            return -1;
        }
        try {
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** A complete small text response, ready to write to a socket. Always closes the connection. */
    static byte[] response(int status, String reason, String text) {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n"
                + "\r\n";
        byte[] headBytes = head.getBytes(StandardCharsets.ISO_8859_1);
        byte[] all = new byte[headBytes.length + body.length];
        System.arraycopy(headBytes, 0, all, 0, headBytes.length);
        System.arraycopy(body, 0, all, headBytes.length, body.length);
        return all;
    }
}
