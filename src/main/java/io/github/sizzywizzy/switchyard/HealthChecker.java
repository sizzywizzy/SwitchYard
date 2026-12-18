package io.github.sizzywizzy.switchyard;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Active health checking: every interval, ask each backend {@code GET /health}
 * and believe the answer.
 *
 * This finds a dead backend even when no traffic is flowing to it, and it is
 * the only thing that can bring a backend BACK — real traffic is not sent to a
 * backend that is out, so real traffic can never discover it has recovered.
 *
 * It is not enough alone. A backend can answer /health in a millisecond while
 * every real request times out. That case is caught passively, by counting
 * real failures — see {@link Upstream#recordFailure}.
 */
final class HealthChecker implements AutoCloseable {

    private final Supplier<Switchyard.State> state;
    private final Metrics metrics;

    /** One thread whose only job is to fire the next round on time. */
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("health-scheduler").daemon(true).factory());

    /** The probes themselves: blocking socket calls, one cheap virtual thread each. */
    private final ExecutorService probes = Executors.newVirtualThreadPerTaskExecutor();

    HealthChecker(Supplier<Switchyard.State> state, Metrics metrics) {
        this.state = state;
        this.metrics = metrics;
    }

    void start() {
        scheduler.execute(this::round);
    }

    private void round() {
        Switchyard.State now = state.get();             // re-read every round: a reload changes the list
        Config.Health health = now.config().health();
        try {
            for (Upstream u : now.routing().allUpstreams()) {
                // Each probe on its own thread, so one hung backend cannot delay the
                // probes of the others. The round itself returns immediately.
                probes.execute(() -> check(u, health));
            }
        } finally {
            // Schedule the next round by hand rather than with scheduleAtFixedRate, so a
            // reload that changes intervalMs takes effect on the very next round. In a
            // finally block: one failed round must never end health checking for good.
            if (!scheduler.isShutdown()) {
                scheduler.schedule(this::round, health.intervalMs(), TimeUnit.MILLISECONDS);
            }
        }
    }

    private void check(Upstream u, Config.Health health) {
        boolean ok = probe(u, health);
        int change = u.probeResult(ok, Upstream.nowMs());
        if (change < 0) {
            metrics.ejection(u.name, "probe");
            Log.event("backend_down", "backend", u.name, "reason", "probe failed");
        } else if (change > 0) {
            Log.event("backend_up", "backend", u.name, "slowStartMs", health.slowStartMs());
        }
    }

    /** One probe: connect, send a GET, read the status line. Any 2xx within the timeout is healthy. */
    static boolean probe(Upstream u, Config.Health health) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(u.host, u.port), health.timeoutMs());
            socket.setSoTimeout(health.timeoutMs());
            String request = "GET " + health.path() + " HTTP/1.1\r\n"
                    + "Host: " + u.host + "\r\n"
                    + "User-Agent: switchyard-health\r\n"
                    + "Connection: close\r\n"
                    + "\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            byte[] head = Http.readHead(new BufferedInputStream(socket.getInputStream()));
            if (head == null) {
                return false;
            }
            int status = Http.statusCode(Http.lines(head).get(0));
            return status >= 200 && status < 300;
        } catch (IOException e) {
            return false;                               // refused, timed out, reset: all mean "not healthy"
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        probes.shutdownNow();
    }
}
