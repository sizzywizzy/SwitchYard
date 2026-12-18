package io.github.sizzywizzy.switchyard;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * A small open-loop load generator.
 *
 * <pre>
 * LoadGen http://localhost:8080/ rate=500 duration=30     500 requests/second for 30 s
 * LoadGen http://localhost:8080/?delay=5000 burst=5000 ramp=5   5000 connections, opened over 5 s, all held
 * </pre>
 *
 * OPEN loop means the send times are decided before the run starts: request i
 * goes out at start + i/rate, whether or not earlier requests have come back.
 * Latency is measured from that INTENDED time, not from when the request was
 * actually written. A closed-loop tool (send, wait, send) slows down exactly
 * when the server slows down, and so never records the waiting that real
 * users would have done — coordinated omission. Measuring from the intended
 * time is the correction.
 */
public final class LoadGen {

    public static void main(String[] args) throws Exception {
        URI uri = URI.create(args[0]);
        int rate = 0, duration = 10, burst = 0, ramp = 0;
        for (int i = 1; i < args.length; i++) {
            String[] kv = args[i].split("=", 2);
            switch (kv[0]) {
                case "rate" -> rate = Integer.parseInt(kv[1]);
                case "duration" -> duration = Integer.parseInt(kv[1]);
                case "burst" -> burst = Integer.parseInt(kv[1]);
                case "ramp" -> ramp = Integer.parseInt(kv[1]);
                default -> throw new IllegalArgumentException("unknown option " + kv[0]);
            }
        }
        String host = uri.getHost();
        int port = uri.getPort() < 0 ? 80 : uri.getPort();
        String target = (uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath())
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        byte[] request = ("GET " + target + " HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1);

        int total = burst > 0 ? burst : rate * duration;
        long intervalNanos = burst > 0 ? ramp * 1_000_000_000L / burst : 1_000_000_000L / rate;

        long[] latencies = new long[total];             // nanoseconds; -1 = failed
        Map<String, LongAdder> outcomes = new ConcurrentHashMap<>();
        Map<String, LongAdder> backends = new ConcurrentHashMap<>();
        AtomicInteger open = new AtomicInteger();
        AtomicInteger peakOpen = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(total);

        System.out.println(burst > 0
                ? burst + " connections opened over " + ramp + " s to " + uri
                : rate + " req/s for " + duration + " s to " + uri + " (" + total + " requests, open loop)");

        long start = System.nanoTime();
        for (int i = 0; i < total; i++) {
            final int index = i;
            final long intended = start + i * intervalNanos;
            sleepUntil(intended);
            Thread.startVirtualThread(() -> {
                try {
                    String[] result = send(host, port, request, open, peakOpen);
                    latencies[index] = System.nanoTime() - intended;
                    outcomes.computeIfAbsent(result[0], k -> new LongAdder()).increment();
                    backends.computeIfAbsent(result[1], k -> new LongAdder()).increment();
                } catch (IOException e) {
                    latencies[index] = -1;
                    outcomes.computeIfAbsent("error: " + e.getMessage(), k -> new LongAdder()).increment();
                } finally {
                    done.countDown();
                }
            });
        }
        done.await();
        double seconds = (System.nanoTime() - start) / 1e9;

        long[] ok = Arrays.stream(latencies).filter(n -> n >= 0).sorted().toArray();
        System.out.printf("finished in %.1f s, peak open connections %d%n", seconds, peakOpen.get());
        System.out.println("outcomes: " + new TreeMap<>(outcomes));
        System.out.println("backends: " + new TreeMap<>(backends));
        if (ok.length > 0) {
            System.out.printf("latency ms (from intended send time): p50 %.1f  p95 %.1f  p99 %.1f  max %.1f  mean %.1f%n",
                    ms(percentile(ok, 50)), ms(percentile(ok, 95)), ms(percentile(ok, 99)),
                    ms(ok[ok.length - 1]), Arrays.stream(ok).average().orElse(0) / 1e6);
        }
    }

    /** One request on its own connection. Returns {status, last line of the body}. */
    private static String[] send(String host, int port, byte[] request, AtomicInteger open, AtomicInteger peak)
            throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 10_000);
            socket.setSoTimeout(60_000);
            int now = open.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            try {
                OutputStream out = socket.getOutputStream();
                out.write(request);
                out.flush();
                String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
                if (response.isEmpty()) {
                    throw new IOException("empty response");
                }
                String status = response.length() >= 12 ? response.substring(9, 12) : "???";
                String body = response.substring(response.indexOf("\r\n\r\n") + 4).trim();
                return new String[] {status, body.replace("hello from ", "")};
            } finally {
                open.decrementAndGet();
            }
        }
    }

    /** Sleeps most of the way, then spins the last 2 ms — OS sleep is too coarse to hit a send time exactly. */
    private static void sleepUntil(long deadline) {
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return;
            }
            if (remaining > 2_000_000) {
                LockSupport.parkNanos(remaining - 1_000_000);
            } else {
                Thread.onSpinWait();
            }
        }
    }

    /** Nearest-rank percentile of a sorted array. */
    static long percentile(long[] sorted, double p) {
        int rank = (int) Math.ceil(p / 100.0 * sorted.length);
        return sorted[Math.max(0, rank - 1)];
    }

    private static double ms(long nanos) {
        return nanos / 1e6;
    }
}
