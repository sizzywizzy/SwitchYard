package io.github.sizzywizzy.switchyard;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One backend server as the balancer sees it: where it is, plus everything
 * learned about it at runtime — how many requests are on it right now, whether
 * the probe likes it, whether real traffic has been failing.
 *
 * Read by every request thread, written by request threads and the health
 * checker. The hot-path reads ({@link #available}, {@link #inFlight}) take no
 * lock: they read volatile fields and an atomic counter. Only the rare state
 * transitions take the lock.
 */
final class Upstream {

    final String name;
    final String host;
    final int port;
    final int weight;

    /** Requests sent to this backend that have not finished yet. Least-connections and P2C read this. */
    private final AtomicInteger inFlight = new AtomicInteger();

    /** Real requests that failed in a row. Any success resets it. */
    private final AtomicInteger consecutiveFailures = new AtomicInteger();

    /** What the last active probe said. Starts true: assume the best, the first probe corrects it within one interval. */
    private volatile boolean probeHealthy = true;

    /** Passively ejected until this time ({@link #nowMs()} scale). 0 = never ejected. */
    private volatile long ejectedUntil;

    /** Slow-start ramp begins at this time. 0 = not ramping. */
    private volatile long slowStartFrom;

    /**
     * Guards the two state transitions. A ReentrantLock rather than
     * {@code synchronized}: on JDK 21 a virtual thread that blocks while holding
     * a monitor pins its carrier thread. Nothing blocks inside these sections, so
     * either would be safe here — the lock keeps the whole codebase free of
     * {@code synchronized} so that rule never has to be re-checked.
     */
    private final ReentrantLock transitions = new ReentrantLock();

    Upstream(String name, String host, int port, int weight) {
        this.name = name;
        this.host = host;
        this.port = port;
        this.weight = weight;
    }

    // ---- clock ----

    private static final long ORIGIN = System.nanoTime();

    /**
     * Milliseconds since this class loaded, starting at 1. Monotonic — it comes
     * from nanoTime, so it never jumps when the wall clock is adjusted — and
     * always positive, so 0 can mean "never".
     */
    static long nowMs() {
        return (System.nanoTime() - ORIGIN) / 1_000_000 + 1;
    }

    // ---- hot path ----

    /** May this backend be sent traffic at {@code now}? */
    boolean available(long now) {
        return probeHealthy && now >= ejectedUntil;
    }

    int inFlight() {
        return inFlight.get();
    }

    void begin() {
        inFlight.incrementAndGet();
    }

    void end() {
        inFlight.decrementAndGet();
    }

    /**
     * The fraction of its normal share this backend should take at {@code now}:
     * 1.0 normally; after coming back, 0.1 rising linearly to 1.0 over {@code slowStartMs}.
     */
    double ramp(long now, int slowStartMs) {
        long from = slowStartFrom;
        if (from == 0 || slowStartMs <= 0) {
            return 1.0;
        }
        double elapsed = (double) (now - from) / slowStartMs;
        if (elapsed >= 1.0) {
            return 1.0;
        }
        return 0.1 + 0.9 * Math.max(0.0, elapsed);
    }

    // ---- passive health: what real requests tell us ----

    /** A real request got an answer below 500. */
    void recordSuccess() {
        consecutiveFailures.set(0);
    }

    /**
     * A real request failed: connect error, timeout, reset, or a 5xx answer.
     *
     * @return true if this failure tipped the backend into ejection
     */
    boolean recordFailure(long now, Config.Health health) {
        if (consecutiveFailures.incrementAndGet() < health.failureThreshold()) {
            return false;
        }
        transitions.lock();
        try {
            if (now < ejectedUntil) {
                return false;                           // another thread ejected it a moment ago
            }
            consecutiveFailures.set(0);
            ejectedUntil = now + health.ejectionMs();
            slowStartFrom = ejectedUntil;               // when the ejection ends, it comes back gently
            return true;
        } finally {
            transitions.unlock();
        }
    }

    // ---- active health: what the probe tells us ----

    /** @return +1 if this probe brought the backend back, -1 if it took it out, 0 if nothing changed */
    int probeResult(boolean ok, long now) {
        transitions.lock();
        try {
            if (ok && !probeHealthy) {
                slowStartFrom = now;
                probeHealthy = true;
                return 1;
            }
            if (!ok && probeHealthy) {
                probeHealthy = false;
                return -1;
            }
            return 0;
        } finally {
            transitions.unlock();
        }
    }

    boolean probeHealthy() {
        return probeHealthy;
    }

    boolean ejected(long now) {
        return now < ejectedUntil;
    }

    @Override
    public String toString() {
        return name + "(" + host + ":" + port + ")";
    }
}
