# Benchmarks

> **No benchmark that meets the rules below has been run yet.** The two-machine
> tables under "Results" are still empty. What exists is a set of same-machine
> observations from 2026-12-19, kept in their own section at the bottom and
> labelled as such. They break rule 4 and must not be quoted as performance
> figures in the README, on a resume, or in an interview without that caveat.

## Rules

1. **Topology before numbers.** Every result is preceded by what ran where.
2. **Two figures, always labelled.**
   - **Proxy overhead** — p50/p99 of (time through Switchyard) − (time direct to
     origin), measured against a static responder that returns a fixed 200, with
     the load generator on a *different machine*. This is the number that says
     whether the balancer is any good. Target: sub-millisecond to low single-digit
     milliseconds. nginx does this in the hundreds of microseconds.
   - **End-to-end p99 under load** — includes backend processing time.
     Legitimately larger. Fine to report, as long as it's labelled as this one.
3. **Fixed-rate load, never closed-loop.** A generator that waits for each
   response before sending the next stops sending during slowdowns and therefore
   never records them — the worst latencies vanish from the data. This is
   *coordinated omission*. Use a tool that sends at a fixed rate and corrects for
   it. Read Gil Tene on this before running anything.
4. **Load generator on a separate host.** Never on the same box as the thing
   being measured. Seven processes fighting over four cores is not a benchmark.
5. **Pause Prometheus scraping** during measurement runs, or state its cost.
6. **Find the breaking point** and name the bottleneck one layer deeper than the
   number: CPU, GC pause, connection-pool exhaustion, file-descriptor limit.
7. **Warm up first.** State warmup and run durations.
8. **No figure leaves this file** — for the README or a resume — until it has
   been reproduced on a clean setup.

## Topology

| Component | Host | Cores / RAM | Notes |
|---|---|---|---|
| Switchyard | — | — | |
| Backends (×3) | — | — | Static responder for overhead runs; real backends for e2e |
| Load generator | — | — | **Must be a different machine** |
| Prometheus / Grafana | — | — | Paused during runs? |

Tool and version: —
Connections: — · Rate: — · Warmup: — · Duration: —

## Results

_None yet._

### Proxy overhead (vs static origin)

| Metric | Direct | Via Switchyard | Overhead |
|---|---|---|---|
| p50 | — | — | — |
| p99 | — | — | — |

### End-to-end under load

| RPS | p50 | p95 | p99 | Error rate | Notes |
|---|---|---|---|---|---|
| — | — | — | — | — | |

### Breaking point

_At ~— req/s, p99 degrades because —._

## Same-machine observations (2026-12-19) — not benchmarks

**Why these are not benchmarks.** Load generator, Switchyard and all three
backends ran on one laptop, sharing its cores, over loopback. That breaks rule 4.
Loopback has no network latency and no packet loss; the generator competes with
the thing it measures; and the tail latencies below show that contention, not
the proxy. Useful for comparing one configuration against another on the same
box. Useless as absolute numbers.

**Topology.** One Windows 11 laptop. JDK 24.0.2 for everything. Switchyard on
:8080 (`threads: virtual`, access log off), three `Backend` processes on
:9001–9003, `LoadGen` as the client. Prometheus and Grafana not running.

**Tool.** `LoadGen` (in this repo): open loop, fixed rate, one new connection
per request, latency measured from the *intended* send time so a stall in the
generator or the server is charged to the requests it delayed (rule 3).
Warm-up: 10 s at 300 req/s, then 20 s idle. Each run 20 s; 15 s idle between runs.

### Added latency through the proxy, 300 req/s, 6,000 requests per run

| Run | Direct p50 | Via p50 | Direct p95 | Via p95 | Direct p99 | Via p99 |
|---|---|---|---|---|---|---|
| 1 | 2.1 ms | 4.4 ms | 3.2 ms | 6.1 ms | 71.0 ms | 76.8 ms |
| 2 | 2.1 ms | 4.1 ms | 3.4 ms | 5.9 ms | 56.6 ms | 85.6 ms |
| 3 | 1.4 ms | 2.9 ms | 2.9 ms | 5.0 ms | 35.6 ms | 38.0 ms |

Reading it: roughly 1.5–2.3 ms added at the median. The proxy opens a new TCP
connection to the backend for every request (ADR-0010), so the second handshake
is in that figure. The p99 column is 35–85 ms *with or without* the proxy — that
tail belongs to the laptop, and no conclusion about Switchyard's p99 can be drawn
from it.

### Stepping the rate, via Switchyard, 10 s each

| Rate | Completed | Refused | p50 | p95 | p99 |
|---|---|---|---|---|---|
| 500 req/s | 5,000 | 0 | 4.0 ms | 6.1 ms | 182.6 ms |
| 1,000 req/s | 10,000 | 0 | 3.1 ms | 5.9 ms | 218.9 ms |
| 2,000 req/s | 19,695 | 305 | 3.9 ms | 56.3 ms | 225.5 ms |

**Where it broke and why.** Between 1,000 and 2,000 new connections per second
clients began to get `Connection refused`. That is the listen backlog
overflowing: completed handshakes wait in an OS queue until `accept()` takes
them, and Windows caps that queue well below the 4,096 requested (200 is the commonly
cited limit). One
connection per request means the connection rate *is* the request rate. Whether
the limit on this box is Switchyard's accept loop, the generator, or the backends
(which have the same backlog) was not separated — one more reason this is not a
benchmark.

### Holding connections open (`?delay=`), ramped over 10 s

| Connections | `threads: platform` | `threads: virtual` |
|---|---|---|
| 1,000 | 1,000 ok · 1,022 JVM threads | 1,000 ok · 39 JVM threads |
| 5,000 | 5,000 ok · 5,023 JVM threads | 5,000 ok · 39 JVM threads |
| 10,000 | failed past ~5,300 | failed past ~4,000–7,800 |

The 10,000 row failed for reasons unrelated to the thread model: backlog
overflow at 1,000 connections/s, and with a slower ramp, ephemeral port
exhaustion at 7,817 (two ports per proxied connection, 16,384 available).
Platform threads did **not** fall over at a few hundred as expected; the
measurable difference at 5,000 connections was 5,023 OS threads against 39.

### Algorithms with one slow backend (+150 ms), 300 req/s × 15 s

| Algorithm | Requests to the slow backend | mean | p50 | p95 | p99 |
|---|---|---|---|---|---|
| round robin | 1,500 / 4,500 | 56.2 ms | 4.9 ms | 157.0 ms | 159.8 ms |
| least connections | 121 / 4,500 | 10.9 ms | 4.1 ms | 8.6 ms | 180.4 ms |
| power of two choices | 117 / 4,500 | 9.3 ms | 3.7 ms | 8.2 ms | 156.3 ms |

One run each. A relative comparison on one box, which is what this setup is good
for: the ranking is clear even though the absolute values are not portable.

## The honest paragraph

Template. Every blank is filled from a real two-machine run, never guessed:

> These figures come from a —-core — instance with backends on —; that
> co-residency [does / does not] inflate end-to-end p99 under load. Proxy
> overhead was measured separately, against a static origin, with the load
> generator on a different machine. The honest ceiling on this hardware is
> ~— req/s, at which point the bottleneck is —. On dedicated hardware I'd
> expect —.

Until then, the honest sentence is: *"I have same-machine measurements that show
about 2 ms of added median latency and a clear win for P2C over round robin with
uneven backends; I have not yet run the two-machine benchmark my own rules ask for."*
