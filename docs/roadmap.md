# Roadmap

Six-week core, then a ship line, then ranked extensions taken one at a time.
Stop at the ship line whenever placement season takes the hours back — a
finished six-week project beats an abandoned twelve-week one every time.

Standing rule: **DSA hours are fixed and come first.** This fits into what's left.

Tick a milestone only when it has been *observed*, not when the code compiles.

## Where we are — 2026-12-19

The six-week core is code-complete and 44 tests are green. Weeks 2–5 were
observed running as plain JVM processes on the laptop; the numbers are in
`NOTES.md` (2026-12-19) and `BENCHMARKS.md`.

Still unticked, because none of it has been *seen*:

- `docker compose up` — files written and validated, engine would not start that day
- Grafana rendering the dashboard (needs the Compose stack)
- Pinning traced on a JDK 21 runtime
- The two-machine benchmark, the failover GIF, hosting

Next: get Docker running, `docker compose up --build`, look at every Grafana
panel, tick or fix. Then borrow a second machine for the real benchmark.

## Week 1 — The dumbest proxy that works

Blocking, one thread per connection, one hardcoded backend, bytes copied across.
Ugly on purpose — it's the baseline everything later gets measured against.

- [x] Maven via the committed wrapper (3.9.16); `pom.xml` written and explained; `./mvnw verify` green locally (2026-10-25)
- [x] GitHub Actions: build + tests on every push, green (first run green 2026-10-25)
- [x] `ServerSocket` accepts a connection; the request is printed as raw text (`ef9d5df`)
- [x] One thread per connection — the idle-client freeze seen, then gone (`58dd536`)
- [x] Step 3 observed end to end (2026-11-05): `curl.exe localhost:8080` → `hello from backend-1`, `?delay=2000` took 2123 ms, POST body silently dropped (flaw #3 confirmed)
- [x] Backend killed → `502 Bad Gateway`, Switchyard still up; backend restarted, next curl works with no proxy restart (observed 2026-11-05)
- [x] Bytes forwarded to one hardcoded backend and the response copied back (`fe74568`, observed 2026-11-05)
- [x] Tiny backend that returns its own name and honours `?delay=` (`Backend.java`; `?delay=1500` observed 2026-11-05 — three instances come with round robin)
- [x] Request *bodies* survive the proxy: `curl.exe -d "abc"` → backend logged `body: abc` (step 4, observed 2026-11-05; `HttpTest` guards it)
- [x] `NOTES.md` week-1 entry written from the runs; `FAILURE_MODES.md` first two rows filled (2026-11-05)
- [x] `JAVA_HOME` → jdk-24 set at user scope (2026-11-05). `java` on PATH is still 11; run the jar with the JDK 24 binary, full path

**Milestone:** `curl localhost:8080` returns "hello from backend-1" and CI is green.
(Hosting moved to week 6 — ADR-0009.)

## Week 2 — Many backends, config, tests

- [x] Round robin across three backends (nine `curl`s → 3-3-3, seen 2026-12-19)
- [x] Backend list moved into `config/switchyard.yaml` (`Config.java`, validated; ADR-0011)
- [x] Structured JSON logging — every request logs the chosen backend and duration (`Log.java`)
- [x] **The test suite.** Server bound to port 0, real client, assert on the response (`SwitchyardTest`, 18 end-to-end tests; 44 in all)
- [x] Path-prefix routing to pools (`Routing.match`) — not in the original list; added so "Layer 7" is true
- [ ] `docker-compose.yml`: balancer + three backends come up with one command on the laptop — **written, `docker compose config` passes, never run**

**Milestone:** nine requests land 3-3-3, the logs prove it, and `docker compose up`
serves the same thing. *First half seen. Second half open.*

## Week 3 — Concurrency via virtual threads

- [x] Measure where the week-1 blocking version dies — **it didn't** at 5,000 held connections (expected ~200; see NOTES for why the guess was wrong). 5,023 JVM threads vs 39
- [x] Swap the executor to `Executors.newVirtualThreadPerTaskExecutor()` (`threads: virtual`; `platform` kept for comparison)
- [ ] Hunt for pinning — no `synchronized` in `src/main`; **not traced** with `-Djdk.tracePinnedThreads` on JDK 21, dependencies unchecked
- [x] Tests still green — that's what they're for

**Milestone:** 5,000+ concurrent connections held open, with the week-1 figure
recorded alongside for the later comparison. *Seen: 5,000 on both models; ~7,800
is the laptop's port ceiling, not Switchyard's.*

## Week 4 — Health checking

- [x] Active: background probe of every backend's `/health` every 2 s (`HealthChecker`)
- [x] Passive: eject after 3 consecutive failures or 5xx, whatever `/health` says (`Upstream.recordFailure`)
- [x] Slow-start: a recovered backend gets 10% and ramps over 30 s (seen: 11 → 48 → 70 of 600 per window)
- [x] Backend list safe to read while it's being replaced (ADR-0006, `AtomicReference<State>`)
- [x] Minimal retry so a dying backend costs nothing (ADR-0007) — not in the original list; the milestone needs it

**Milestone:** `docker stop backend-2` mid-load-test → zero failed requests,
traffic rebalanced in under 2 s. *Seen with `kill` instead of `docker stop`:
0 of 4,800 failed, ejected in 160 ms. The Docker version is open.*

## Week 5 — Balancing algorithms

- [x] One `Balancer` interface; config picks the implementation (ADR-0004)
- [x] Round robin · weighted round robin · least connections · power-of-two-choices
- [x] Hot reload of the algorithm — no restart, no dropped connections (seen under 200 req/s, including a rejected bad file)
- [x] Understand *why* P2C works before writing it (the comment on `PowerOfTwoChoices`; the measured table in NOTES)
- [ ] EWMA — only if the week has room. *It didn't.*

**Milestone:** change the algorithm in YAML, hot reload, no restart. P2C
demonstrably beats round robin under deliberately uneven backend load. *Seen:
mean 56 ms → 9 ms, slow backend's share 1,500 → 117 of 4,500.*

## Week 6 — Observability, honest benchmarks, write-up

- [x] Micrometer → `/metrics` (seen with `curl`, guarded by a test)
- [ ] → Prometheus → Grafana — config written, **never run**
- [x] RPS, p50/p95/p99 per backend, in-flight, error rate by status class, pool health, ejection events — all exported; panels written
- [x] `grafana/dashboard.json` committed — **never rendered**; treat every panel as unverified
- [ ] Benchmarks per the rules in `BENCHMARKS.md` — only same-machine observations exist, labelled as such
- [x] README: architecture, quickstart, limitations
- [ ] README: failover GIF
- [x] `docs/design.md` ADRs current; `FAILURE_MODES.md` rows filled from real runs
- [x] Hosting decision (ADR-0009): none. No URL in the README

**Milestone:** someone who has never seen the repo understands what it does and
why it's hard in five minutes, without you in the room.

---

## ▓▓▓ SHIP LINE ▓▓▓

Stop here and it's a real project. Everything below is optional, in this order.

---

## Extensions, ranked by interview value per hour

| # | Extension | Time | Milestone |
|---|---|---|---|
| E1 | Single-flight request coalescing | ~1 wk | 10,000 concurrent requests for one cold key → exactly one line in the backend's access log. Screenshot it |
| E2 | Circuit breaker, retry budget, hedging, load shedding | ~1.5 wk | Chaos script kills and slows backends for 10 min; balancer never goes down; error rate < 1% |
| E3 | Netty rewrite + three-way thread-model shootout | ~2–3 wk | `BENCHMARKS.md` section: platform vs virtual vs event loop at 1k / 5k / 10k, flame graph, reasoning. Only with 2–3 clear weeks |
| E4 | Distributed rate limiting (Redis + Lua) | ~1 wk | Correct `429`s with accurate `Retry-After`, visible in Grafana. Fail-open vs fail-closed decided and written down |
| E5 | Full edge cache | ~1.5 wk | LRU + TTL honouring `Cache-Control` / `ETag`, stale-while-revalidate, key normalisation. Lowest payoff — last |

## Just-in-time learning

Learn each of these in the days immediately before the week needs it, with the
problem in front of you — not in advance.

| Before | Learn | Budget |
|---|---|---|
| Week 1 | Sockets, raw HTTP/1.1 on the wire. Do the `telnet example.com 80` exercise first | 1–2 days |
| Week 2 | YAML parsing, structured logging, JUnit 5 against a real port-0 server, GitHub Actions | 1–2 days |
| Week 3 | What a thread costs, what blocking means at OS level, virtual threads, **pinning** | 2–3 days |
| Week 4 | Connect vs read timeout, `ScheduledExecutorService`, safe concurrent reads of the backend list | 1–2 days |
| Week 5 | The algorithms, the P2C intuition, `AtomicInteger` / `LongAdder`, consistent hashing only if needed | 2 days |
| Week 6 | Percentiles vs averages, histograms, PromQL `rate()` / `histogram_quantile()`, open vs closed load, **coordinated omission** | 3–4 days |

Deliberately *not* learning: Kubernetes, Kafka, Spring Cloud, Raft, TLS
internals, DNS internals.
