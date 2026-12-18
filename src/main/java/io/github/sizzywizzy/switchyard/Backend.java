package io.github.sizzywizzy.switchyard;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A stand-in origin server, built to be broken on purpose.
 *
 * <pre>
 * GET /anything            200 "hello from &lt;name&gt;"
 * GET /anything?delay=500  the same, 500 ms later
 * GET /anything?status=503 that status instead of 200
 * GET /health              200 "ok" — or 503 after /control?health=down
 * GET /control?health=down make /health fail   (health=up undoes it)
 * </pre>
 *
 * Run as: {@code Backend <port> <name> [baseDelayMs]} — baseDelayMs is added to
 * every request, to make one backend permanently slower than the others.
 */
public final class Backend implements AutoCloseable {

    private final ServerSocket server;
    private final String name;
    private final int baseDelayMs;
    private final boolean verbose;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger hits = new AtomicInteger();
    private volatile boolean healthy = true;
    private volatile String lastBody = "";

    private Backend(int port, String name, int baseDelayMs, boolean verbose) throws IOException {
        this.server = new ServerSocket(port, 4096);
        this.name = name;
        this.baseDelayMs = baseDelayMs;
        this.verbose = verbose;
    }

    /** Starts a backend on {@code port} (0 = any free port) and returns once it is accepting. */
    static Backend start(int port, String name, int baseDelayMs, boolean verbose) throws IOException {
        Backend backend = new Backend(port, name, baseDelayMs, verbose);
        Thread.ofPlatform().name(name + "-acceptor").daemon(false).start(backend::acceptLoop);
        return backend;
    }

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(args[0]);
        String name = args[1];
        int baseDelay = args.length > 2 ? Integer.parseInt(args[2]) : 0;
        boolean verbose = !"1".equals(System.getenv("BACKEND_QUIET"));
        start(port, name, baseDelay, verbose);
        System.out.println(name + " listening on " + port + (baseDelay > 0 ? " (+" + baseDelay + " ms per request)" : ""));
    }

    int port() {
        return server.getLocalPort();
    }

    /** Requests answered so far, not counting /health and /control. */
    int hits() {
        return hits.get();
    }

    /** The body of the most recent request, for tests that check bodies survive the proxy. */
    String lastBody() {
        return lastBody;
    }

    void setHealthy(boolean healthy) {
        this.healthy = healthy;
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                Socket client = server.accept();
                workers.execute(() -> {
                    try (client) {
                        handle(client);
                    } catch (IOException | InterruptedException e) {
                        if (verbose) {
                            System.err.println(name + ": request failed: " + e);
                        }
                    }
                });
            } catch (IOException e) {
                // closed, or a failed accept: the loop condition decides
            }
        }
    }

    private void handle(Socket client) throws IOException, InterruptedException {
        InputStream in = new BufferedInputStream(client.getInputStream());

        byte[] head = Http.readHead(in);
        if (head == null) {
            return;                                     // connected, then hung up
        }
        List<String> lines = Http.lines(head);
        if (lines.isEmpty()) {
            return;
        }
        String requestLine = lines.get(0);              // e.g. "POST /x?delay=5 HTTP/1.1"
        String[] parts = requestLine.split(" ");
        String target = parts.length > 1 ? parts[1] : "/";

        // Read the body so it shows in the log. This is what makes a body-dropping
        // proxy visible: the backend waits for bytes that never come, and hangs.
        byte[] body = in.readNBytes(Http.contentLength(lines));

        if (target.startsWith("/control")) {
            if (target.contains("health=down")) {
                healthy = false;
            } else if (target.contains("health=up")) {
                healthy = true;
            }
            reply(client, 200, "health is " + (healthy ? "up" : "down") + " on " + name + "\n");
            return;
        }
        if (target.startsWith("/health")) {
            reply(client, healthy ? 200 : 503, healthy ? "ok\n" : "unhealthy\n");
            return;
        }

        hits.incrementAndGet();
        lastBody = new String(body, StandardCharsets.ISO_8859_1);
        if (verbose) {
            String forwarded = Http.header(lines, "X-Forwarded-For");
            System.out.println(name + ": " + requestLine
                    + (forwarded != null ? "  for: " + forwarded : "")
                    + (body.length > 0 ? "  body: " + new String(body, StandardCharsets.ISO_8859_1) : ""));
        }

        int delay = baseDelayMs + queryInt(target, "delay", 0);
        if (delay > 0) {
            Thread.sleep(delay);                        // pretend to be a slow server
        }
        reply(client, queryInt(target, "status", 200), "hello from " + name + "\n");
    }

    private static void reply(Socket client, int status, String text) throws IOException {
        String response = "HTTP/1.1 " + status + " " + (status == 200 ? "OK" : "Status") + "\r\n"
                + "Content-Type: text/plain\r\n"
                + "Content-Length: " + text.length() + "\r\n"
                + "Connection: close\r\n"
                + "\r\n"
                + text;
        OutputStream out = client.getOutputStream();
        out.write(response.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    /** The number after {@code key=} in the target, or {@code fallback} if there is none. */
    static int queryInt(String target, String key, int fallback) {
        int at = target.indexOf(key + "=");
        if (at < 0) {
            return fallback;
        }
        int start = at + key.length() + 1;
        int end = start;
        while (end < target.length() && Character.isDigit(target.charAt(end))) {
            end++;                                      // walk forward over the digits
        }
        return end == start ? fallback : Integer.parseInt(target.substring(start, end));
    }

    @Override
    public void close() throws IOException {
        server.close();
        workers.shutdownNow();
    }
}
