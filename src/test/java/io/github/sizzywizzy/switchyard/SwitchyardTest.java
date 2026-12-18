package io.github.sizzywizzy.switchyard;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The real thing, end to end: three real backends and a real Switchyard, all
 * bound to port 0 (the OS picks a free port, so tests never collide with each
 * other or with anything already running), driven by a real socket client.
 *
 * Nothing is mocked. If these pass, the proxy works over actual TCP.
 */
class SwitchyardTest {

    private final List<Backend> backends = new ArrayList<>();
    private Switchyard switchyard;

    @BeforeEach
    void startBackends() throws IOException {
        Log.redirect(new ByteArrayOutputStream());      // keep test output readable
        for (int i = 1; i <= 3; i++) {
            backends.add(Backend.start(0, "backend-" + i, 0, false));
        }
    }

    @AfterEach
    void stopEverything() throws IOException {
        if (switchyard != null) {
            switchyard.close();
        }
        for (Backend backend : backends) {
            backend.close();
        }
    }

    // ---- week 2: round robin, bodies, routing ----

    @Test
    void nineRequestsLandThreeThreeThree() throws IOException {
        start(config("round_robin"));

        for (int i = 0; i < 9; i++) {
            assertTrue(get("/").startsWith("HTTP/1.1 200"));
        }

        assertEquals(List.of(3, 3, 3), hits());
    }

    @Test
    void responseBodyNamesTheBackendThatServedIt() throws IOException {
        start(config("round_robin"));

        String response = get("/");

        assertTrue(response.endsWith("hello from backend-1\n"), response);
        assertTrue(response.contains("Connection: close"), response);
    }

    @Test
    void postBodyReachesTheBackend() throws IOException {
        start(config("round_robin"));

        String response = send("POST /orders HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\n\r\nabc");

        assertTrue(response.startsWith("HTTP/1.1 200"), response);
        assertEquals("abc", backends.get(0).lastBody());
    }

    @Test
    void longestPrefixChoosesThePool() throws IOException {
        Config base = config("round_robin");
        List<Config.BackendConfig> all = base.pools().get(0).backends();
        Config config = withPools(base,
                List.of(new Config.PoolConfig("api", "round_robin", all.subList(0, 1)),
                        new Config.PoolConfig("web", "round_robin", all.subList(1, 3))),
                List.of(new Config.RouteConfig("/api", "api"), new Config.RouteConfig("/", "web")));
        start(config);

        assertTrue(get("/api/users").endsWith("hello from backend-1\n"));
        assertTrue(get("/api/users").endsWith("hello from backend-1\n"));
        assertFalse(get("/index.html").endsWith("hello from backend-1\n"));
    }

    @Test
    void noMatchingRouteIs404() throws IOException {
        Config base = config("round_robin");
        start(withPools(base, base.pools(), List.of(new Config.RouteConfig("/api", "default"))));

        assertTrue(get("/other").startsWith("HTTP/1.1 404"));
    }

    @Test
    void malformedAndUnsupportedRequestsGetClearErrors() throws IOException {
        start(config("round_robin"));

        assertTrue(send("NONSENSE\r\n\r\n").startsWith("HTTP/1.1 400"));
        assertTrue(send("POST / HTTP/1.1\r\nContent-Length: abc\r\n\r\n").startsWith("HTTP/1.1 400"));
        assertTrue(send("POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n").startsWith("HTTP/1.1 501"));
        assertEquals(List.of(0, 0, 0), hits());         // none of it reached a backend
    }

    @Test
    void forwardedRequestCarriesTheClientAddressAndDropsHopByHopHeaders() {
        byte[] out = Switchyard.upstreamRequest(
                List.of("GET / HTTP/1.1", "Host: x", "Connection: keep-alive", "X-Forwarded-For: 1.1.1.1"),
                new byte[0], "2.2.2.2");

        assertEquals("GET / HTTP/1.1\r\nHost: x\r\nX-Forwarded-For: 1.1.1.1, 2.2.2.2\r\nConnection: close\r\n\r\n",
                new String(out, ISO_8859_1));
    }

    // ---- week 3: concurrency ----

    @Test
    void fiveHundredSlowRequestsAtOnceAllSucceedOnVirtualThreads() throws Exception {
        start(config("round_robin"));

        List<Future<String>> results = new ArrayList<>();
        try (ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 500; i++) {
                Callable<String> call = () -> get("/?delay=1000");
                results.add(clients.submit(call));
                if (i % 50 == 49) {
                    // Ramp, don't stampede: the OS queues only so many unaccepted
                    // connections (far fewer on Windows than the backlog asked for)
                    // and refuses the rest. All 500 still overlap — each lasts a second.
                    Thread.sleep(20);
                }
            }
        }
        for (Future<String> result : results) {
            assertTrue(result.get().startsWith("HTTP/1.1 200"));
        }
        assertEquals(500, hits().stream().mapToInt(Integer::intValue).sum());
    }

    // ---- week 4: failure handling ----

    @Test
    void deadBackendCostsNoFailedRequestsAndIsEjected() throws IOException {
        start(config("round_robin"));
        backends.get(1).close();                        // backend-2 dies

        for (int i = 0; i < 12; i++) {
            assertTrue(get("/").startsWith("HTTP/1.1 200"), "request " + i + " failed");
        }

        // Three connect failures in a row: passively ejected, no longer even tried.
        Upstream dead = upstream("backend-2");
        assertFalse(dead.available(Upstream.nowMs()));
        assertEquals(0, backends.get(1).hits());
        assertEquals(12, backends.get(0).hits() + backends.get(2).hits());
    }

    @Test
    void postIsRetriedWhenTheConnectFailsBecauseNothingWasSent() throws IOException {
        start(config("round_robin"));
        backends.get(0).close();                        // round robin would pick this one first

        String response = send("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 2\r\n\r\nhi");

        assertTrue(response.startsWith("HTTP/1.1 200"), response);
    }

    @Test
    void everyBackendDownIsACleanErrorThen503() throws IOException {
        start(config("round_robin", 5000, 1, 60_000));  // eject on the first failure
        for (Backend backend : backends) {
            backend.close();
        }

        // First request: 502 if it got to try them (all refused), or already 503 if
        // the 100 ms probe noticed first. Either way a clean error, straight away.
        String first = get("/");
        assertTrue(first.startsWith("HTTP/1.1 502") || first.startsWith("HTTP/1.1 503"), first);
        assertTrue(get("/").startsWith("HTTP/1.1 503"));    // all out: nothing left to try
    }

    @Test
    void slowBackendIs504AndIsNotRetried() throws IOException {
        start(config("round_robin", 200, 3, 60_000));   // read timeout 200 ms

        String response = get("/?delay=1500");

        assertTrue(response.startsWith("HTTP/1.1 504"), response);
        assertEquals(1, hits().stream().mapToInt(Integer::intValue).sum());   // one backend saw it, once
    }

    @Test
    void backendErrorStatusIsRelayedAndCountsTowardEjection() throws IOException {
        Config base = config("round_robin", 5000, 3, 60_000);
        start(withPools(base,
                List.of(new Config.PoolConfig("default", "round_robin", base.pools().get(0).backends().subList(0, 1))),
                base.routes()));

        for (int i = 0; i < 3; i++) {
            assertTrue(get("/?status=500").startsWith("HTTP/1.1 500"));   // passed through as-is
        }

        assertTrue(get("/").startsWith("HTTP/1.1 503"));    // third 5xx ejected the only backend
    }

    @Test
    void probeTakesAnUnhealthyBackendOutAndBringsItBackInSlowStart() throws Exception {
        start(config("round_robin"));
        Upstream target = upstream("backend-3");

        backends.get(2).setHealthy(false);
        await(() -> !target.available(Upstream.nowMs()));

        int before = backends.get(2).hits();
        for (int i = 0; i < 6; i++) {
            assertTrue(get("/").startsWith("HTTP/1.1 200"));
        }
        assertEquals(before, backends.get(2).hits());   // out of rotation: not one request

        backends.get(2).setHealthy(true);
        await(() -> target.available(Upstream.nowMs()));
        assertTrue(target.ramp(Upstream.nowMs(), 30_000) < 0.5);   // back, but ramping
    }

    // ---- week 5: hot reload ----

    @Test
    void reloadChangesBackendsAndAlgorithmWithoutRestarting() throws IOException {
        start(config("round_robin"));
        int port = switchyard.port();
        get("/");

        Config base = config("p2c");
        Config next = withPools(base,
                List.of(new Config.PoolConfig("default", "p2c", base.pools().get(0).backends().subList(0, 2))),
                base.routes());
        switchyard.reload(next);

        int third = backends.get(2).hits();
        for (int i = 0; i < 10; i++) {
            assertTrue(get("/").startsWith("HTTP/1.1 200"));
        }
        assertEquals(port, switchyard.port());          // same listener, never closed
        assertEquals(third, backends.get(2).hits());    // removed backend gets nothing more
        assertEquals("p2c", switchyard.state().routing().pools().get(0).algorithm());
    }

    @Test
    void reloadKeepsTheHealthStateOfUnchangedBackends() throws IOException {
        start(config("round_robin", 5000, 1, 60_000));
        backends.get(0).close();
        get("/");                                       // one failure: backend-1 ejected
        Upstream before = upstream("backend-1");
        assertFalse(before.available(Upstream.nowMs()));

        switchyard.reload(config("least_connections", 5000, 1, 60_000));

        Upstream after = upstream("backend-1");
        assertTrue(before == after, "same Upstream object must be carried over");
        assertFalse(after.available(Upstream.nowMs()));
    }

    @Test
    void inFlightRequestSurvivesAReloadThatRemovesItsBackend() throws Exception {
        start(config("round_robin"));

        try (ExecutorService client = Executors.newVirtualThreadPerTaskExecutor()) {
            Callable<String> slow = () -> get("/?delay=600");
            Future<String> inFlight = client.submit(slow);          // lands on backend-1
            await(() -> upstream("backend-1").inFlight() == 1);

            Config base = config("round_robin");
            switchyard.reload(withPools(base,
                    List.of(new Config.PoolConfig("default", "round_robin",
                            base.pools().get(0).backends().subList(1, 3))),
                    base.routes()));

            assertTrue(inFlight.get().endsWith("hello from backend-1\n"));
        }
    }

    // ---- week 6: observability ----

    @Test
    void metricsAndStatusAreServedOnTheAdminPort() throws Exception {
        start(config("round_robin"));
        get("/");

        HttpClient http = HttpClient.newHttpClient();
        String base = "http://localhost:" + switchyard.adminPort();
        String metrics = http.send(HttpRequest.newBuilder(URI.create(base + "/metrics")).build(),
                HttpResponse.BodyHandlers.ofString()).body();
        String status = http.send(HttpRequest.newBuilder(URI.create(base + "/status")).build(),
                HttpResponse.BodyHandlers.ofString()).body();

        assertTrue(metrics.contains("switchyard_requests_total{backend=\"backend-1\",pool=\"default\",status=\"2xx\"} 1"),
                metrics);
        assertTrue(metrics.contains("switchyard_request_duration_seconds_bucket"), metrics);
        assertTrue(metrics.contains("switchyard_backend_healthy{backend=\"backend-2\",pool=\"default\"} 1"), metrics);
        assertTrue(status.contains("\"name\":\"backend-3\""), status);
    }

    // ---- helpers ----

    private void start(Config config) throws IOException {
        switchyard = new Switchyard(config);
        switchyard.start();
    }

    private Config config(String algorithm) {
        return config(algorithm, 5000, 3, 60_000);
    }

    /** Listener and admin on port 0, probes every 100 ms, the three test backends in one pool. */
    private Config config(String algorithm, int readMs, int failureThreshold, int ejectionMs) {
        List<Config.BackendConfig> list = new ArrayList<>();
        for (int i = 0; i < backends.size(); i++) {
            list.add(new Config.BackendConfig("backend-" + (i + 1), "localhost", backends.get(i).port(), 1));
        }
        return new Config(0, 0, true, true,
                new Config.Timeouts(1000, readMs, 5000),
                new Config.Health("/health", 100, 500, failureThreshold, ejectionMs, 30_000),
                List.of(new Config.PoolConfig("default", algorithm, List.copyOf(list))),
                List.of(new Config.RouteConfig("/", "default")));
    }

    private static Config withPools(Config c, List<Config.PoolConfig> pools, List<Config.RouteConfig> routes) {
        return new Config(c.listenPort(), c.adminPort(), c.virtualThreads(), c.accessLog(),
                c.timeouts(), c.health(), pools, routes);
    }

    private Upstream upstream(String name) {
        return switchyard.state().routing().allUpstreams().stream()
                .filter(u -> u.name.equals(name)).findFirst().orElseThrow();
    }

    private List<Integer> hits() {
        return backends.stream().map(Backend::hits).toList();
    }

    private String get(String path) throws IOException {
        return send("GET " + path + " HTTP/1.1\r\nHost: localhost\r\n\r\n");
    }

    /** Writes raw bytes to Switchyard and returns everything that comes back until it closes. */
    private String send(String raw) throws IOException {
        try (Socket socket = new Socket("localhost", switchyard.port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(raw.getBytes(ISO_8859_1));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), ISO_8859_1);
        }
    }

    /** Polls until the condition holds; fails the test after five seconds. */
    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 5 s");
            }
            Thread.sleep(20);
        }
    }
}
