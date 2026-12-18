# Engineering notes

Running log. Chronological, append-only, written *as things happen* — never
reconstructed afterwards. Bugs, surprises, dead ends, things that took longer
than they should have. This is where the interview stories come from.

Format: a dated heading, then whatever happened. Terse is fine. Honest is mandatory.

---

## 2026-09-20 — Day 0: repo skeleton

- Created the repository and the writing artefacts (README, design doc,
  benchmarks, failure modes, roadmap, this file). No code yet, deliberately —
  each piece gets explained before it's written.
- Toolchain check on the dev machine:
  - JDK **11** (Temurin) is what's on PATH — too old, virtual threads (week 3)
    need 21+. But a full **JDK 24.0.2** is already installed at
    `C:/Program Files/Java/jdk-24`; it's just not on PATH and `JAVA_HOME` is
    unset. No install needed — point `JAVA_HOME` and PATH at jdk-24 before
    week 1. The build will target `--release 21` (the LTS the plan names) so
    the same code compiles on CI with a plain JDK 21.
  - Maven: **not installed**. Plan: install once, generate the wrapper
    (`mvn wrapper:wrapper`), commit it, and use `./mvnw` from then on so the
    laptop and CI run the identical Maven version (ADR-0002).
  - Git 2.49, Docker 29.5, Docker Compose v5.1 — fine.
- Added `.gitattributes` forcing LF line endings. Reason: editing on Windows,
  running on Linux (Docker / CI / Oracle). A script committed with CRLF fails
  there with "bad interpreter", which is a miserable thing to debug on day one.
- Open item carried from the plan: provision the Oracle Cloud A1 instance in
  **week 1**, not week 6. Known for out-of-capacity errors in Indian regions and
  for reclaiming idle instances — find out early whether a fallback is needed.

## 2026-10-25 — The framework: Maven project, entry point, CI

- Hand-wrote `pom.xml` rather than generating it from an archetype, so every
  block has a reason written next to it. Coordinates `io.github.sizzywizzy:switchyard`,
  root package `io.github.sizzywizzy.switchyard`.
- `maven.compiler.release=21` on a laptop that runs JDK 24. CI deliberately uses
  JDK 21 — that run is the proof the "compiled for 21" claim holds. `release`
  also makes javac reject any API newer than 21, which `source`/`target` don't.
- Pinned versions after checking Maven Central: compiler 3.16.0, surefire 3.6.0,
  jar 3.5.1, JUnit 5.14.4, Maven 3.9.16 for the wrapper. Skipped the newer
  lines on purpose: Maven 4 is still RC, the compiler/jar plugins' 4.x are
  betas, and JUnit 6 support in Surefire 3.6 is something I haven't verified.
  Boring and verified beats new and assumed.
- First test is `ToolchainTest` — asserts Java ≥ 21. Looks trivial, but it
  (a) enforces the one environment rule the project has and (b) proves JUnit
  and Surefire are actually wired: a misconfigured Surefire runs zero tests
  and still reports BUILD SUCCESS.
- CI has `permissions: contents: read` — the default token can push, open
  issues, etc.; a build job needs none of that.
- Still to do before the build can run: the Maven wrapper (`mvnw`) is not yet
  in the repo and JDK 11 is still what's on PATH. Expect a Windows-specific
  snag when the wrapper lands: Git on Windows doesn't record the executable
  bit, so `./mvnw` will fail in CI with "Permission denied" unless
  `git update-index --chmod=+x mvnw` is run once.

## 2026-10-25 — First build

- Wrapper in: downloaded the official `maven-wrapper-distribution-3.3.4-only-script.zip`
  (8 KB) from repo1.maven.org, verified its sha1 against Apache's published one,
  kept just `mvnw` + `mvnw.cmd`. The zip has no properties file — wrote
  `.mvn/wrapper/maven-wrapper.properties` by hand, pinned to Maven 3.9.16.
- First `./mvnw verify`: 21 s total including Maven downloading itself to
  `~/.m2/wrapper/dists/apache-maven-3.9.16/`. Surefire auto-detected the JUnit
  Platform provider, ran `ToolchainTest` (1/1), jar built. Nothing to fix.
- Demonstrated why PATH matters: `java -jar` with the JDK 24 binary prints the
  line; the same jar with the Java 11 on PATH dies with `LinkageError` loading
  `Main` — class-file major version 65 (Java 21) is unreadable to an 11 JVM.
  That is the first error anyone with the wrong JDK sees; worth recognising.
- The predicted Windows gotcha, handled: Git on Windows records every file as
  100644, so `./mvnw` would hit "Permission denied" in CI. Fixed in the index
  with `git update-index --chmod=+x mvnw` (now 100755) — the working tree is
  untouched, only what gets committed changes. `.gitattributes` from day 0 did
  its job: `mvnw` stored LF, `mvnw.cmd` CRLF.
- Didn't pin `distributionSha256Sum`: the wrapper deletes the zip after
  extracting, and computing the hash would mean a second 9 MB download just for
  that. HTTPS from Apache's own repo is adequate for a solo project. Revisit if
  anyone else ever builds this.
- CI green on the first run — JDK 21 on Ubuntu, 19 s wall time including
  Maven and dependency downloads (no cache yet; `cache: maven` warms it from
  here). https://github.com/sizzywizzy/SwitchYard/actions/runs/40191605299

## 2026-11-05 — Week 1: listener → threads → proxy → bodies

Four steps, each committed separately (`ef9d5df` listener, `58dd536` thread per
connection, `fe74568` forwarding + `Backend`; step 4 — bodies — committed after
this entry). What was actually seen, in order:

- **The raw request, by hand.** `curl -v localhost:8080` and the server printed the
  same four lines curl showed with `>`. HTTP stopped being abstract.
- **One stream object, bytes only — the bug of the week.** First proxy version read
  the head with a `BufferedReader`. `curl -d "abc"` returned `200` and the backend
  never saw `abc`. No error anywhere; the reader had slurped the body into its
  private buffer and the raw stream had nothing left. Worse than a crash because
  it looked like success. Fix: `Http.readHead` reads one byte at a time off a
  `BufferedInputStream` and stops exactly at `\r\n\r\n`; `readNBytes(Content-Length)`
  takes the body from the *same* stream object. `HttpTest` pins it: after
  `readHead`, the body must still be readable. Verified today: backend log shows
  `POST / HTTP/1.1  body: abc`.
- **End-of-stream is only a signal when someone promises to close.** Toward the
  backend we add `Connection: close`, so `transferTo` on the reply legitimately
  runs "until EOF". Toward the client we never rely on EOF — the client is waiting
  for us. Same question, "where does the message end?", answered three ways in one
  file: blank line (head), `Content-Length` (body), close (backend reply).
- **`?delay=1500` through the proxy took 1615 ms.** The delay lives in the backend;
  Switchyard just waited. That ~100 ms of overhead is JVM warm-up plus curl process
  start — not a number to quote anywhere; see BENCHMARKS.md for how to measure it.
- **Backend killed → `502 Bad Gateway`, Switchyard survived, restarted backend
  picked up with no proxy restart.** First real row in FAILURE_MODES.md. Note what
  was *not* there: no detection, no log line (stderr stayed empty — the
  `ConnectException` is caught and turned into the 502). Week 4's job.
- **Lost an hour to a stale process.** Rebuilt, ran the new jar, got the old
  behaviour. The new instance had died on `BindException: Address already in use`
  because an earlier Switchyard was still holding 8080 from another terminal, and
  every curl was being answered by it. Lesson, now a habit:
  `netstat -ano | findstr :8080` before believing any result.
- **Near miss in the editor.** `Backend.java` was being hand-written in VS Code
  (unsaved) while a complete version was written to disk. VS Code kept the dirty
  buffer; one Ctrl+S would have overwritten the working file with a half-finished
  one. Editor buffer ≠ disk.
- **Known limits, left on purpose:** `Transfer-Encoding: chunked` bodies are treated
  as empty; `Content-Length` is trusted (a huge value would make `readNBytes`
  allocate it); the forwarded `Host` header still says `localhost:8080`; a client's
  own `Connection` header would be forwarded alongside ours. Each gets a row or an
  ADR when it matters.

## 2026-12-19 — Weeks 2–6 in one long sitting

Everything below was run today on the laptop: three `Backend` processes on
9001–9003, Switchyard on 8080, `LoadGen` as the client. All JDK 24, all on
loopback. Numbers here are observations from one machine, not benchmarks —
`BENCHMARKS.md` says what they can and cannot be used for.

### Week 2 — pool, config, logs, tests

- **Nine requests, 3-3-3.** `curl` nine times, `sort | uniq -c`: three each. The
  JSON access log shows backend-1, 2, 3, 1, … in order. Milestone seen.
- **`Main` shrank to almost nothing.** The proxy moved into `Switchyard` so tests
  can start one on port 0 and close it. Tests that bind fixed ports collide with
  whatever is already running — port 0 lets the OS choose.
- **`Expect: 100-continue` is answered.** curl sends that header before a large
  body and waits for `100 Continue`; a proxy that reads the whole body first
  would leave it waiting. Added the interim reply; the header is not forwarded.
  Added from the spec — the stall itself was not reproduced.
- **Chunked request bodies are refused with `501`.** Week 1 treated them as
  empty, which silently forwards half a request. A clear refusal is better than
  a wrong success — same lesson as the dropped-body bug.
- **Docker Compose: written, not run.** `docker compose config` validates, but
  the Docker engine would not start on the laptop today. The roadmap box stays
  unticked until `docker compose up` has actually been watched.

### Week 3 — threads

- **The roadmap's guess was wrong.** It expected the platform-thread version to
  die "somewhere around 200". It did not: with `threads: platform` it held 1,000
  and then 5,000 connections, every request `200`. What differed was the cost:
  `jvm_threads_live_threads` read **5,023** on platform threads and **39** on
  virtual threads, for the same 5,000 open connections.
  Why 200 was wrong: a platform thread *reserves* about 1 MB of stack address
  space but only *commits* the pages it touches, so 5,000 mostly-idle threads fit.
  The real costs are scheduler work and memory under activity, which a
  hold-connections-open test does not exercise.
- **Two different walls at 10,000, and neither is about threads.**
  1. Opening 1,000 connections per second: thousands of clients got
     `Connection refused`. That is the listen backlog overflowing — the OS queues
     completed handshakes until `accept()` takes them, and Windows caps that queue
     below the 4,096 the code asks for (200 is the commonly cited limit; the
     exact value was not measured). The same thing made the first
     version of the 500-connection test fail.
  2. Opening them four times slower: 7,817 held, then
     `No buffer space available (maximum connections reached?)`. Each proxied
     connection uses two ephemeral ports (client→proxy, proxy→backend) and
     Windows has 16,384 (`netsh int ipv4 show dynamicport tcp`). 7,817 × 2 ≈ the
     lot.
  Lesson: before blaming the program, find out which queue or table filled up.
- **Port exhaustion looked like a backend outage.** When the proxy's own
  `connect()` started failing for lack of ports, passive health counted those as
  backend failures and ejected all three healthy backends: 2,139 requests got
  `503`. The health logic cannot tell "the backend refused" from "I could not
  even try". Written up in `FAILURE_MODES.md`; not fixed.
- **Pinning.** There is no `synchronized` anywhere in `src/main`
  (`grep -rn synchronized src/main` finds the word only inside two comments in `Upstream.java`); shared state uses atomics,
  volatiles and `ReentrantLock`. Not verified with
  `-Djdk.tracePinnedThreads` on a JDK 21 runtime — the laptop runs JDK 24, where
  `synchronized` no longer pins (JEP 491), and the Docker image (JDK 21) did not
  run today. Dependencies (Micrometer, SnakeYAML) are unchecked.

### Week 4 — health

- **Kill under load: zero failed.** 200 req/s for 24 s, backend-2 killed at 6 s
  and restarted at 14 s. 4,800 of 4,800 returned `200`. Log: `backend_ejected`
  160 ms after the kill, `backend_down` (probe) 1.2 s later, `backend_up` 1.2 s
  after the restart. Three requests needed a second attempt. Run twice.
- **Passive beat active.** At 200 req/s the passive counter ejected the backend
  ten times faster than the 2 s probe. At 1 req/s it would be the other way
  round. They cover different traffic levels, which is the reason to have both.
- **Slow start is visible.** Backend-2's share per 3 s window after returning:
  11, 48, 70 of 600.
- **First slow-start rule was biased.** Version one let the balancer pick, then
  rejected a ramping backend with probability 1 − ramp and picked again. Under
  round robin the second pick always landed on the same neighbour: backend-1 got
  2,381 requests, backend-3 got 1,856. Changed to filtering the candidate list
  *before* the single pick: 2,135 / 2,129.
- **Mid-request kill.** Backend killed 1 s into a 4 s request. The `GET` came
  back `200` from another backend after 5.07 s (1 s wasted + 4 s). The `POST` got
  `502` after 1.37 s and was not retried. That asymmetry is ADR-0007.
- **A flaky test, caused by the thing under test.** "All backends down → first
  request is 502" passed, then failed: with a 100 ms probe interval the health
  checker sometimes marked everything down first, and the answer was `503`. Both
  are correct. The test now accepts either for the first request.

### Week 5 — algorithms and reload

- **Hot reload under load.** With 200 req/s running: changed `algorithm` in the
  YAML → `config_reloaded` within a second; saved a truncated file →
  `config_rejected` with the parser's message, traffic untouched; restored it →
  `config_reloaded`. 2,800 of 2,800 `200`.
- **P2C against round robin, uneven backends.** backend-3 restarted with +150 ms
  per request; 300 req/s for 15 s each:

  | Algorithm | To the slow backend | mean | p50 | p95 |
  |---|---|---|---|---|
  | round robin | 1,500 of 4,500 | 56.2 ms | 4.9 ms | 157.0 ms |
  | least connections | 121 of 4,500 | 10.9 ms | 4.1 ms | 8.6 ms |
  | P2C | 117 of 4,500 | 9.3 ms | 3.7 ms | 8.2 ms |

  p99 stayed around 155–180 ms in all three: the slow backend still serves a few
  percent, and those are the tail. Round robin is blind; the other two see the
  slow backend's in-flight count sitting higher and steer around it.
- **Least connections had a tie-breaking bias.** First version scanned from a
  rotating start index. With backend-3 busy, the tie between 1 and 2 went to
  whichever came first in the scan — and backend-1 follows backend-3, so it won
  two starts out of three: 2,848 vs 1,547. Replaced with uniform random
  tie-breaking (the k-th tied backend replaces the choice with probability 1/k):
  2,198 vs 2,181. P2C never had the problem.

### Week 6 — metrics

- `/metrics` on the admin port, checked by hand and by a test:
  `switchyard_requests_total`, `switchyard_request_duration_seconds_bucket`,
  `switchyard_backend_in_flight`, `switchyard_backend_healthy`,
  `switchyard_ejections_total`, `switchyard_retries_total`,
  `switchyard_config_reloads_total`, plus JVM threads / memory / GC.
- **Grafana dashboard: written, never rendered.** `grafana/dashboard.json` and
  the provisioning files exist; with Docker down, no panel has been looked at.
  The PromQL in it has not been run against real data.
- **Same-machine latency, three runs each at 300 req/s:** direct to a backend
  p50 1.4–2.1 ms; through Switchyard p50 2.9–4.4 ms. About 2 ms added, most of it
  the second TCP handshake (no connection reuse — ADR-0010). p99 was 35–85 ms on
  *both* paths, which says the tail is the load generator and the OS sharing four
  cores with everything else, not the proxy. Not a publishable number.
- **Stepping the rate:** 500 and 1,000 req/s clean; at 2,000 req/s 305 of 20,000
  refused (backlog again) and p95 went from 6 ms to 56 ms.

### Not done

Compose stack never ran. Grafana never rendered. No two-machine benchmark. No
failover GIF. No hosting. Pinning not traced on JDK 21. Each is unticked in the
roadmap.
