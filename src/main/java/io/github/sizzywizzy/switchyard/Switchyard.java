package io.github.sizzywizzy.switchyard;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * The balancer itself: accept a connection, read one HTTP request, choose a
 * backend, forward, relay the answer, record what happened.
 *
 * Concurrency model: one thread per connection, written as plain blocking
 * code. With {@code threads: virtual} those threads are virtual threads, which
 * the JVM parks (instead of blocking an OS thread) whenever the code waits on
 * a socket — so thousands of waiting connections cost thousands of small heap
 * objects, not thousands of OS threads.
 */
final class Switchyard implements AutoCloseable {

    /** Config and the routing built from it, replaced together in one atomic swap on reload. */
    record State(Config config, Routing routing) {
    }

    /** Total tries per request: the first, plus up to two more on other backends. */
    private static final int MAX_ATTEMPTS = 3;

    /** Methods that only read. Safe to send twice, so safe to retry after a failure mid-request. */
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    private final AtomicReference<State> state;
    private final ServerSocket server;
    private final ExecutorService workers;
    private final Metrics metrics = new Metrics();
    private final HealthChecker health;
    private final HttpServer admin;                     // null when disabled (admin port below 0)

    Switchyard(Config config) throws IOException {
        Routing routing = Routing.build(config, null);
        this.state = new AtomicReference<>(new State(config, routing));
        metrics.syncBackends(routing);

        // Backlog 4096: how many finished TCP handshakes the OS will queue while the
        // accept loop is busy. The default of 50 turns a burst of connections into
        // refused connections before the program ever sees them.
        this.server = new ServerSocket(config.listenPort(), 4096);

        this.workers = config.virtualThreads()
                ? Executors.newVirtualThreadPerTaskExecutor()
                : Executors.newThreadPerTaskExecutor(Thread.ofPlatform().name("client-", 0).factory());

        this.health = new HealthChecker(state::get, metrics);
        this.admin = config.adminPort() < 0 ? null : startAdmin(config.adminPort());
    }

    /** Starts accepting. Returns immediately; the accept loop runs on its own thread. */
    void start() {
        health.start();
        Thread.ofPlatform().name("acceptor").start(this::acceptLoop);
        Log.event("listening", "port", port(), "admin", adminPort(),
                "threads", state.get().config().virtualThreads() ? "virtual" : "platform");
    }

    int port() {
        return server.getLocalPort();
    }

    int adminPort() {
        return admin == null ? -1 : admin.getAddress().getPort();
    }

    State state() {
        return state.get();
    }

    Metrics metrics() {
        return metrics;
    }

    /**
     * Hot reload: switch to {@code next} without restarting and without touching
     * requests already in flight.
     *
     * The new routing is built completely before anyone can see it, then
     * published with a single reference assignment. A request that started on the
     * old snapshot finishes on the old snapshot; the next request reads the new
     * one. Nothing is ever half-updated, and no request thread waits on a lock.
     */
    void reload(Config next) {
        State old = state.get();
        Routing routing = Routing.build(next, old.routing());
        state.set(new State(next, routing));
        metrics.syncBackends(routing);
        metrics.reload(true);
        Log.event("config_reloaded", "pools", next.pools().size(), "backends", routing.allUpstreams().size());
        if (next.listenPort() != old.config().listenPort() || next.adminPort() != old.config().adminPort()
                || next.virtualThreads() != old.config().virtualThreads()) {
            Log.event("config_warning", "message", "listen, admin and threads only change on restart");
        }
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                Socket client = server.accept();        // blocks until a client finishes the TCP handshake
                workers.execute(() -> handle(client));  // hand it off and go straight back to accept()
            } catch (IOException e) {
                if (!server.isClosed()) {
                    Log.event("accept_failed", "error", e.toString());
                }
            }
        }
    }

    /** What is known about the request being handled; carried around for logging and metrics. */
    private record Request(String method, String target, long startNanos) {
    }

    /** Runs on its own thread for exactly one client connection. */
    private void handle(Socket client) {
        try (client) {                                  // closed on every way out of this block
            State s = state.get();                      // ONE read: this request uses this snapshot throughout
            client.setSoTimeout(s.config().timeouts().clientReadMs());
            client.setTcpNoDelay(true);                 // send small writes now; don't wait to batch them
            InputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();

            byte[] head;
            try {
                head = Http.readHead(in);
            } catch (Http.HeadTooLargeException e) {
                answer(out, s, new Request("-", "-", System.nanoTime()), "-", "-",
                        431, "Request Header Fields Too Large", "request head too large");
                return;
            }
            if (head == null) {
                return;                                 // connected, then hung up
            }
            long start = System.nanoTime();
            List<String> lines = Http.lines(head);
            if (lines.isEmpty()) {
                return;
            }

            // "GET /path HTTP/1.1" — exactly three parts, or it is not HTTP/1.x.
            String[] requestLine = lines.get(0).split(" ");
            if (requestLine.length != 3 || !requestLine[2].startsWith("HTTP/1.")) {
                answer(out, s, new Request("-", "-", start), "-", "-", 400, "Bad Request", "malformed request line");
                return;
            }
            Request request = new Request(requestLine[0], requestLine[1], start);

            // Bodies are framed by Content-Length only. A chunked body has no length up
            // front; refusing it clearly beats forwarding half a request.
            if (Http.header(lines, "Transfer-Encoding") != null) {
                answer(out, s, request, "-", "-", 501, "Not Implemented", "chunked request bodies are not supported");
                return;
            }
            int length;
            try {
                length = Http.contentLength(lines);
            } catch (NumberFormatException e) {
                answer(out, s, request, "-", "-", 400, "Bad Request", "invalid Content-Length");
                return;
            }
            if (length > Http.MAX_BODY) {
                answer(out, s, request, "-", "-", 413, "Content Too Large", "request body too large");
                return;
            }
            // curl sends "Expect: 100-continue" before a large body and waits for this
            // line before sending it. Without the reply every large POST stalls a second.
            if ("100-continue".equalsIgnoreCase(Http.header(lines, "Expect"))) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            }
            byte[] body = in.readNBytes(length);
            if (body.length < length) {
                return;                                 // client hung up mid-body
            }

            Routing.Pool pool = s.routing().match(request.target());
            if (pool == null) {
                answer(out, s, request, "-", "-", 404, "Not Found", "no route for " + request.target());
                return;
            }

            String clientIp = client.getInetAddress().getHostAddress();
            proxy(s, request, pool, upstreamRequest(lines, body, clientIp), out);

        } catch (SocketTimeoutException e) {
            // The client went quiet mid-request. Closing is the whole response.
        } catch (IOException e) {
            // The client vanished while we were reading from or writing to it. Nothing to tell anyone.
        } catch (RuntimeException e) {
            Log.event("handler_bug", "error", e.toString());   // never let one request kill silently
        }
    }

    /** Tries backends until one answers, the attempts run out, or the failure is not safe to retry. */
    private void proxy(State s, Request request, Routing.Pool pool, byte[] upstreamRequest, OutputStream out)
            throws IOException {
        Config.Health healthConfig = s.config().health();
        Set<Upstream> tried = new HashSet<>();
        UpstreamFailure last = null;
        Upstream lastUpstream = null;

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            Upstream upstream = pool.pick(tried, Upstream.nowMs(), healthConfig.slowStartMs());
            if (upstream == null) {
                break;                                  // nobody (else) is available
            }
            tried.add(upstream);
            lastUpstream = upstream;
            upstream.begin();                           // in-flight +1: least-connections and P2C read this
            try {
                int status = forward(upstream, upstreamRequest, out, s.config().timeouts());
                if (status >= 500) {
                    failed(upstream, healthConfig, "status " + status);
                } else {
                    upstream.recordSuccess();
                }
                if (attempt > 1) {
                    metrics.retries(pool.name(), attempt - 1);
                }
                finish(s, request, pool.name(), upstream.name, status, attempt);
                return;
            } catch (UpstreamFailure failure) {
                last = failure;
                failed(upstream, healthConfig, failure.getMessage());
                // The retry rule. A failed CONNECT sent nothing, so any request may go
                // elsewhere. After bytes were sent, the backend may have acted on them:
                // only read-only methods are retried. A timeout is never retried — the
                // backend is slow, not gone, and retrying slow requests is how a slowdown
                // becomes an outage.
                boolean retryable = failure.connectPhase
                        || (SAFE_METHODS.contains(request.method()) && !failure.timeout);
                if (!retryable) {
                    break;
                }
            } finally {
                upstream.end();                         // in-flight -1, on success and on every failure
            }
        }

        String backendName = lastUpstream == null ? "-" : lastUpstream.name;
        if (last == null) {
            answer(out, s, request, pool.name(), backendName, 503, "Service Unavailable", "no healthy backend");
        } else if (last.timeout) {
            answer(out, s, request, pool.name(), backendName, 504, "Gateway Timeout", "backend timed out");
        } else {
            answer(out, s, request, pool.name(), backendName, 502, "Bad Gateway", "backend unavailable");
        }
    }

    /**
     * A failure that happened before a single byte of response went to the
     * client — the only kind of failure that can still be retried or turned into
     * a clean error page.
     */
    private static final class UpstreamFailure extends IOException {
        final boolean connectPhase;                     // failed before anything was sent to the backend
        final boolean timeout;

        UpstreamFailure(String what, boolean connectPhase, boolean timeout) {
            super(what);
            this.connectPhase = connectPhase;
            this.timeout = timeout;
        }
    }

    /**
     * One attempt against one backend.
     *
     * @return the backend's status code, once its response has been relayed
     * @throws UpstreamFailure if the backend failed before answering; nothing was sent to the client
     */
    private int forward(Upstream upstream, byte[] upstreamRequest, OutputStream out, Config.Timeouts timeouts)
            throws UpstreamFailure {
        try (Socket backend = new Socket()) {
            try {
                // Connect timeout: bounds the TCP handshake. Short, because a live host
                // on the same network answers in under a millisecond.
                backend.connect(new InetSocketAddress(upstream.host, upstream.port), timeouts.connectMs());
            } catch (IOException e) {
                throw new UpstreamFailure("connect failed: " + e.getMessage(), true,
                        e instanceof SocketTimeoutException);
            }

            InputStream from;
            byte[] head;
            try {
                // Read timeout: the longest silence allowed between bytes. Longer than
                // the connect timeout, because the backend is allowed to think.
                backend.setSoTimeout(timeouts.readMs());
                backend.setTcpNoDelay(true);
                OutputStream to = backend.getOutputStream();
                to.write(upstreamRequest);
                to.flush();
                from = new BufferedInputStream(backend.getInputStream());
                head = Http.readHead(from);
            } catch (SocketTimeoutException e) {
                throw new UpstreamFailure("read timed out", false, true);
            } catch (IOException e) {
                throw new UpstreamFailure("connection lost: " + e.getMessage(), false, false);
            }
            if (head == null) {
                throw new UpstreamFailure("closed without answering", false, false);
            }
            List<String> lines = Http.lines(head);
            int status = Http.statusCode(lines.get(0));
            if (status < 0) {
                throw new UpstreamFailure("answer was not HTTP", false, false);
            }

            // From here the response is COMMITTED: bytes go to the client, so there is
            // no retrying and no clean error page any more.
            try {
                out.write(downstreamHead(lines));
                from.transferTo(out);                   // copy until the backend closes — it promised to
                out.flush();
            } catch (IOException e) {
                Log.event("relay_aborted", "backend", upstream.name, "error", e.toString());
            }
            return status;

        } catch (UpstreamFailure e) {
            throw e;
        } catch (IOException e) {                       // only from close(); the exchange itself is over
            throw new UpstreamFailure("connection lost: " + e.getMessage(), false, false);
        }
    }

    /**
     * The request as the backend will receive it: the client's head, minus the
     * headers that describe the client-to-proxy connection, plus ours.
     */
    static byte[] upstreamRequest(List<String> lines, byte[] body, String clientIp) {
        StringBuilder head = new StringBuilder(256);
        String forwardedFor = clientIp;
        head.append(lines.get(0)).append("\r\n");
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            // Hop-by-hop headers describe one TCP connection, not the request. They
            // must not travel through a proxy to the next connection.
            if (Http.isHeader(line, "Connection") || Http.isHeader(line, "Keep-Alive")
                    || Http.isHeader(line, "Proxy-Connection") || Http.isHeader(line, "Expect")) {
                continue;
            }
            if (Http.isHeader(line, "X-Forwarded-For")) {
                forwardedFor = line.substring("X-Forwarded-For:".length()).trim() + ", " + clientIp;
                continue;
            }
            head.append(line).append("\r\n");
        }
        // The backend sees the proxy's address as the peer. This header is how it
        // learns who really asked. An existing chain is extended, not replaced.
        head.append("X-Forwarded-For: ").append(forwardedFor).append("\r\n");
        // Ask the backend to close after replying, so end-of-stream marks the end of
        // the response whatever framing it used.
        head.append("Connection: close\r\n\r\n");

        byte[] headBytes = head.toString().getBytes(StandardCharsets.ISO_8859_1);
        ByteArrayOutputStream all = new ByteArrayOutputStream(headBytes.length + body.length);
        all.writeBytes(headBytes);
        all.writeBytes(body);
        return all.toByteArray();
    }

    /** The backend's response head as the client will receive it: its connection headers replaced by ours. */
    static byte[] downstreamHead(List<String> lines) {
        StringBuilder head = new StringBuilder(256);
        head.append(lines.get(0)).append("\r\n");
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (Http.isHeader(line, "Connection") || Http.isHeader(line, "Keep-Alive")) {
                continue;
            }
            head.append(line).append("\r\n");
        }
        head.append("Connection: close\r\n\r\n");        // we close after every response; say so
        return head.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Passive health: count the failure, and announce it if it tipped the backend into ejection. */
    private void failed(Upstream upstream, Config.Health healthConfig, String why) {
        if (upstream.recordFailure(Upstream.nowMs(), healthConfig)) {
            metrics.ejection(upstream.name, "passive");
            Log.event("backend_ejected", "backend", upstream.name, "reason", why,
                    "forMs", healthConfig.ejectionMs());
        }
    }

    /** Switchyard answers by itself — an error page — and records it like any other response. */
    private void answer(OutputStream out, State s, Request request, String pool, String backend,
                        int status, String reason, String text) throws IOException {
        try {
            out.write(Http.response(status, reason, text + "\n"));
            out.flush();
        } finally {
            finish(s, request, pool, backend, status, 0);
        }
    }

    private void finish(State s, Request request, String pool, String backend, int status, int attempts) {
        long nanos = System.nanoTime() - request.startNanos();
        metrics.request(pool, backend, status, nanos);
        if (s.config().accessLog()) {
            Log.event("request", "method", request.method(), "path", request.target(), "pool", pool,
                    "backend", backend, "status", status, "attempts", attempts,
                    "durationMs", Math.round(nanos / 10_000.0) / 100.0);
        }
    }

    // ---- admin endpoint: /metrics for Prometheus, /status for humans ----

    private HttpServer startAdmin(int port) throws IOException {
        // The JDK's built-in HTTP server. The admin plane is not the thing being
        // built here, and it must keep answering even if the proxy path is broken.
        HttpServer http = HttpServer.create(new InetSocketAddress(port), 0);
        http.createContext("/metrics", exchange ->
                send(exchange, "text/plain; version=0.0.4; charset=utf-8", metrics.scrape()));
        http.createContext("/status", exchange -> send(exchange, "application/json", statusJson()));
        http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        http.start();
        return http;
    }

    private static void send(HttpExchange exchange, String contentType, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }

    /** The live view of every pool and backend. Names come from validated config, so no escaping is needed. */
    String statusJson() {
        State s = state.get();
        long now = Upstream.nowMs();
        StringBuilder json = new StringBuilder("{\"pools\":[");
        boolean firstPool = true;
        for (Routing.Pool pool : s.routing().pools()) {
            json.append(firstPool ? "" : ",").append("{\"name\":\"").append(pool.name())
                    .append("\",\"algorithm\":\"").append(pool.algorithm()).append("\",\"backends\":[");
            firstPool = false;
            boolean firstBackend = true;
            for (Upstream u : pool.upstreams()) {
                json.append(firstBackend ? "" : ",")
                        .append("{\"name\":\"").append(u.name)
                        .append("\",\"address\":\"").append(u.host).append(':').append(u.port)
                        .append("\",\"weight\":").append(u.weight)
                        .append(",\"available\":").append(u.available(now))
                        .append(",\"probeHealthy\":").append(u.probeHealthy())
                        .append(",\"ejected\":").append(u.ejected(now))
                        .append(",\"ramp\":").append(Math.round(u.ramp(now, s.config().health().slowStartMs()) * 100) / 100.0)
                        .append(",\"inFlight\":").append(u.inFlight())
                        .append('}');
                firstBackend = false;
            }
            json.append("]}");
        }
        return json.append("]}").toString();
    }

    @Override
    public void close() throws IOException {
        server.close();                                 // accept() throws, the accept loop sees isClosed() and ends
        health.close();
        if (admin != null) {
            admin.stop(0);
        }
        workers.shutdownNow();
    }
}
