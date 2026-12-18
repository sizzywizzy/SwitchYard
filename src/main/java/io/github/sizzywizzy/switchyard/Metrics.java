package io.github.sizzywizzy.switchyard;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

/**
 * Everything Switchyard counts, kept in a Micrometer registry and rendered in
 * the Prometheus text format on {@code /metrics}.
 *
 * Three kinds of meter are used:
 * <ul>
 * <li>Counter — only ever goes up (requests, ejections). Prometheus turns it
 *     into a rate with {@code rate()}.</li>
 * <li>Gauge — a value read at scrape time that can go either way (in-flight,
 *     healthy 0/1).</li>
 * <li>Timer with histogram buckets — durations counted into fixed buckets, so
 *     Prometheus can compute percentiles with {@code histogram_quantile()} and
 *     aggregate them across backends, which pre-computed percentiles cannot do.</li>
 * </ul>
 */
final class Metrics {

    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final List<Meter> backendGauges = new ArrayList<>();
    private final ReentrantLock gaugeLock = new ReentrantLock();

    Metrics() {
        new JvmMemoryMetrics().bindTo(registry);        // heap in use — to see GC pressure under load
        new JvmGcMetrics().bindTo(registry);            // GC pause counts and durations
        new JvmThreadMetrics().bindTo(registry);        // platform thread count: the week-1 vs week-3 story
    }

    /**
     * One finished request.
     *
     * @param backend the backend that answered, or "-" when Switchyard answered by itself
     */
    void request(String pool, String backend, int status, long nanos) {
        String statusClass = (status / 100) + "xx";
        Counter.builder("switchyard.requests")
                .description("Requests finished, by pool, backend and status class")
                .tags("pool", pool, "backend", backend, "status", statusClass)
                .register(registry)                     // returns the existing counter if there is one
                .increment();
        Timer.builder("switchyard.request.duration")
                .description("Time from request head received to response fully relayed")
                .tags("pool", pool, "backend", backend)
                .publishPercentileHistogram()           // export buckets, not pre-computed percentiles
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(30))
                .register(registry)
                .record(nanos, TimeUnit.NANOSECONDS);
    }

    void retries(String pool, int count) {
        Counter.builder("switchyard.retries")
                .description("Extra attempts made on another backend")
                .tags("pool", pool)
                .register(registry)
                .increment(count);
    }

    /** @param reason "passive" (real traffic failed) or "probe" (the health check failed) */
    void ejection(String backend, String reason) {
        Counter.builder("switchyard.ejections")
                .description("Times a backend was taken out of rotation")
                .tags("backend", backend, "reason", reason)
                .register(registry)
                .increment();
    }

    void reload(boolean accepted) {
        Counter.builder("switchyard.config.reloads")
                .tags("result", accepted ? "accepted" : "rejected")
                .register(registry)
                .increment();
    }

    /**
     * Makes the per-backend gauges match {@code routing}: drops the gauges of
     * backends that are gone, adds gauges for the ones that are new. Called at
     * startup and after every reload.
     */
    void syncBackends(Routing routing) {
        gaugeLock.lock();
        try {
            for (Meter gauge : backendGauges) {
                registry.remove(gauge);
            }
            backendGauges.clear();
            for (Routing.Pool pool : routing.pools()) {
                for (Upstream u : pool.upstreams()) {
                    backendGauges.add(Gauge.builder("switchyard.backend.in.flight", u, Upstream::inFlight)
                            .description("Requests currently being served by this backend")
                            .tags("pool", pool.name(), "backend", u.name)
                            .register(registry));
                    backendGauges.add(Gauge.builder("switchyard.backend.healthy", u,
                                    x -> x.available(Upstream.nowMs()) ? 1 : 0)
                            .description("1 if the backend may receive traffic, 0 if probe-failed or ejected")
                            .tags("pool", pool.name(), "backend", u.name)
                            .register(registry));
                }
            }
        } finally {
            gaugeLock.unlock();
        }
    }

    /** The whole registry in Prometheus text exposition format. */
    String scrape() {
        return registry.scrape();
    }
}
