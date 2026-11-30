# Build log

## Phase 0 — Audit (2026-11-28)

- Read the existing Kotlin sources, Gradle build, Docker/Railway configuration, and tests.
- Baseline: with JDK 21 and a temporary Gradle cache, `./gradlew clean test --no-daemon` passed all 9 existing tests. The default early-access JDK 25 could not run the repository's Gradle 8.10 build.
- Live TfL load succeeded: 272 stations, 11 Tube lines, and 756 directed segments. The existing server returned direct routes for the four journeys recorded in `AUDIT.md`.
- Preserved the pre-existing uncommitted tie-break change in `src/main/kotlin/journeyplan/RoutePlanner.kt`; it prefers fewer changes when travel-time costs tie. The change will be carried into the legacy compatibility implementation.
- Assumptions: use the live TfL API to record a baseline, but use captured fixtures for deterministic tests. Treat the old distance-derived minutes as display-only estimates until timetable coverage is proven. Do not claim performance, coverage, Lighthouse, or end-to-end results until the corresponding measurement has actually run.
- Environment limit: network and writes outside the repository are restricted by default. The baseline run required an approved elevated Gradle invocation and used `/private/tmp/kjp-gradle`; project artifacts remain in the repository.

### Phase 1 — multi-module build foundation (2026-11-28)

- Replaced the Groovy build with Gradle Kotlin DSL and a version catalog; moved the original app and regression tests into `server` and added `core`, `tfl`, and `bench` projects.
- Updated the wrapper to Gradle 9.9.3 and selected current stable Kotlin 2.4.21, Ktor 3.6.0, ktlint Gradle plugin 14.2.0, detekt 1.23.8, Kover 0.9.11, and kotlinx-benchmark 0.5.0. These were checked against the Gradle, Kotlin, Ktor, Gradle Plugin Portal, and Kotlin benchmark release pages on this date. Frontend package versions will be pinned from npm registry metadata when `web` is created.
- `./gradlew test --no-daemon` passed after adding the JUnit Platform launcher required by Gradle 9.9.3. The moved coursework suite reports 9 tests, 0 failures. One initial attempt failed because Gradle 9 does not provide the JUnit launcher implicitly; the explicit runtime dependency fixed it.
- The first module commit is a build foundation only: the original route/data/server implementation still lives together under `server` while core, ingestion, and frontend boundaries are implemented in later milestones.
- The pre-existing tie-break change was carried with the moved coursework planner; it still selects fewer changes on equal estimated duration.

### Phases 2–4 — core model, routing, and correctness checks (2026-11-28)

- Added an ID-based immutable graph snapshot with copied collections, dense station and line indices, and CSR adjacency arrays. Network construction validates IDs, coordinates, references, positive edge times, and colours.
- Added pure routing for the `(station, arrival line)` state graph. Binary-heap Dijkstra uses primitive arrays; Yen returns station-distinct alternatives; the multi-criteria label search returns the exact time/change frontier on the tested graphs. Status is an immutable query input. The default interchange penalty is 180 seconds, an explicit modelling assumption rather than a TfL-measured dwell time.
- Yen path identity is the station sequence. On shared track, line-only relabelings collapse into one alternative. When a spur's cheapest state path repeats a physical station under another line, the search branches by blocking cycle edges until it finds the cheapest station-simple path; this can require additional Dijkstra runs.
- Kept the coursework API in `journeyplan.legacy` as an adapter. `SubwayMap.routesFrom`, route duration/change methods, and display grouping remain available; duration aggregation is now iterative.
- `:core:test` passed 22 reported test cases: 9 routing examples, 9 original coursework regressions, and 4 property specifications. Each property specification sampled 1,000 seeded random graphs (4,000 graph trials total), comparing Dijkstra, Yen, and Pareto results to a test-only exhaustive oracle and checking looplessness/status constraints. An initial property failure found the physical-station loop issue; the spur search was corrected and the full core suite passed afterward.
- No real-network golden fixture or Kover coverage measurement exists yet; those remain outstanding.

### Phase 5 — TfL ingestion and reproducible data (2026-11-28)

- Added a Ktor client with explicit connection/request/socket timeouts, optional app key, typed errors, and bounded exponential retry with jitter for network, 429, and 5xx failures.
- Added a loader for ordered branch stop sequences. It uses NaPTAN `stationId` values (not display names or the broader parent hub), builds only adjacent branch edges, records each edge time source, derives run seconds from timetable cumulative intervals, and uses a 33 km/h distance estimate only where interval coverage is absent. It reports isolated stations, connected components, per-line edge counts, and fallback counts.
- Recorded 59 raw TfL responses on 2026-11-28, including all 11 line sequence payloads, branch timetable responses, and line status, in `tfl/src/test/resources/fixtures/live/`. The recorder is resumable and respects `Retry-After`; the free API returned HTTP 429 during the first attempt, so it waited and resumed rather than omitting responses.
- The recorded snapshot contains 272 stations, 11 lines, and 756 directed edges in one connected component. Timetable intervals cover 728 edges (96.3%); 28 directed edges (3.7%) use the explicitly marked distance estimate. Per-line directed edge counts are: Bakerloo 48, Central 98, Circle 72, District 118, Hammersmith & City 56, Jubilee 52, Metropolitan 70, Northern 106, Piccadilly 104, Victoria 30, Waterloo & City 2.
- Added schema-versioned JSON snapshot persistence with atomic replacement and a Gradle task to rebuild the bundled snapshot from fixtures. The snapshot timestamp is fixed to the fixture capture time, not the later generation time.
- `:tfl:test` passed 6 reported tests, including offline fixture ingestion, persistence round-trip, duplicate-name station identity, retry behavior, and the five recorded-network golden journeys. At this stage, live run times are static values from the captured timetable and reverse-edge times mirror the outbound interval; no headway, departure-time, or live train-position model is included.
- Station-level closure data is not present in the captured line-status endpoint. The core supports closed stations, but the poller for that separate source remains outstanding.

### Phase 6 — Ktor API and snapshot lifecycle (initial implementation, 2026-11-28)

- Replaced the old embedded HTML handler and request-time TfL loader with a Ktor API over the new domain and ingestion modules. The server loads a disk snapshot first, then the bundled snapshot, marks snapshot-backed data stale, and begins TfL refresh/status polling in background coroutines.
- Network and status are held in one `AtomicReference<RuntimeNetworkState>`. Routes capture that value once before validating or routing; refreshed state is published as a whole. A simulated 503 test confirms the bundled 272-station network stays ready and is marked stale with an error when TfL cannot refresh.
- Added `/api/v1/stations`, `/lines`, `/stations/search`, `/journeys`, `/status/stream`, `/meta`, plus liveness, readiness, and Prometheus metrics. Journey routing runs on `Dispatchers.Default`; Caffeine keys include network timestamp and status version. Problems use `application/problem+json`, including 400, 404, 422, 429, and 503 cases.
- Added a fixed-window in-process rate limiter, dev-only CORS, gzip/deflate compression, security headers, request IDs, and JSON-formatted HTTP request logs. Deployment settings come from `application.conf` with environment overrides.
- `:server:test` passed 9 reported cases across the Ktor `testApplication` endpoint tests and the offline lifecycle test. These cover status stream serialization through `?once=true`, cache invalidation on status version, and error mappings. Normal SSE remains a continuous stream.
- Remaining in this phase: OpenAPI contract, broader configuration validation, and static production frontend serving. Brotli compression for dynamically generated API responses is not in place; the Ktor compressor currently enables gzip and deflate.

### Phase 6 completion — API contract and production assets (2026-11-28)

- Added `docs/openapi.yaml` for the versioned JSON API and generated the frontend's TypeScript declarations from it. Added `GET /health/live`, `GET /health/ready`, and Prometheus `/metrics` checks to the endpoint suite.
- Added bounded journey caching keyed by query plus network/status version, a fixed-window in-process rate limiter, structured JSON request logs with request IDs, dev-only CORS, security headers, and status SSE. Ktor serves the compiled Vite app and precompressed `.br`/`.gz` static files from the same JAR; live API responses use Ktor gzip/deflate.
- Refactored API routes into health, station, journey, status, metadata, and frontend registration functions. Enforced ktlint and detekt on Gradle `check`; detekt's method-length threshold allows the nested Ktor journey endpoint handler while keeping the remaining default checks active.
- `:server:test` now reports 10 passing test cases, including error status codes, offline snapshot fallback, status-version caching, SSE serialization, static HTML, and Brotli asset serving.
- The status feed does not include a station-closure model, so the server only updates line suspensions. The API remains usable without a successful TfL refresh as long as a disk or bundled snapshot is available.

### Phase 7 — React and MapLibre frontend (2026-11-28)

- Replaced the single-page script with a strict TypeScript React/Vite app using TanStack Query, Zod response validation, Tailwind, Framer Motion, Radix Dialog, and a lazily loaded MapLibre map. Station, line, search, journey, status, and metadata requests use the generated OpenAPI type declarations.
- Added station autocomplete and keyboard controls, recent pairs, command palette, URL-backed settings, swap, line avoidance, transfer penalty, Pareto/alternatives modes, trade-off journey cards, stop expansion, route drawing and fit, drag-to-nearest-station pins, dark/light/system themes, mobile sheet, stale/error states, live status, and routing stats.
- Production map styles are CARTO dark-matter and positron with attribution. Browser tests replace the style document locally so screenshots and tests do not rely on live map tiles. Captured line-status data is used in the disruption E2E.
- At this checkpoint, screenshots were saved under `docs/screenshots/`, but Lighthouse had not yet been run. The later production audit and bundle measurements are recorded below; the MapLibre chunk remains about 1.1 MB uncompressed.

### Phase 8 — delivery automation (initial setup, 2026-11-28)

- Added `Makefile` targets, a Node/Gradle/JRE multi-stage Dockerfile with non-root runtime and health check, Docker Compose, a Render blueprint, and GitHub Actions checks for Kotlin lint/tests, frontend checks, browser E2E, and Docker build.
- Added JMH/kotlinx-benchmark cases for five recorded journeys, Dijkstra, Yen at K=3/5/10, Pareto, and a baseline Dijkstra that scans all edges at each settled state. Measurements and the optimization choice were still pending at this initial setup checkpoint; the actual results follow.

### Phase 7 verification follow-up — production browser fixes (2026-11-28)

- Lighthouse exposed a CSP host mismatch for CARTO and a MapLibre worker URL that resolved to the SPA HTML response. Added the CARTO root host to `connect-src`, bundled MapLibre's worker as a Vite asset, and confirmed the worker and style load without browser console errors.
- Self-hosted Inter and DM Mono to remove a render-blocking Google Fonts request. MapLibre is still code-split and now initializes from an idle callback so the planner panel can render first. Added a fallback message for browsers without WebGL2.
- Lighthouse 13.6.0 on the production JAR measured mobile scores of 27–28 Performance, 100 Accessibility, 96 Best Practices, and 100 SEO; desktop Performance varied from 48 to 61, with 100/96/100 for the other categories. The Performance target of 95+ was not reached. Startup JavaScript evaluation and unused code remain the measured bottleneck.
- The link-label audit found that the brand's redundant explicit accessible name excluded its visible text. The `aria-label` was removed so the link name comes from its visible contents; the final Lighthouse pass is recorded in `docs/VERIFICATION.md`.

### Phase 8 completion — measured routing, CI, and deployment (2026-11-28)

- JMH measured median p50/p99 latencies of 20.64/90.12 µs for Dijkstra, 196.10/436.18 µs for Yen K=3, 702.46/2,672.64 µs for K=5, 3,543.04/6,129.25 µs for K=10, and 236.80/789.40 µs for Pareto. The benchmarks ran on an Apple M2 MacBook Pro with 8 GB RAM and JDK 21.0.13.1.
- Reusing one request-local Dijkstra workspace across Yen spur searches reduced measured allocation by 74.2% at K=3, 80.7% at K=5, and 66.9% at K=10. Latency did not improve consistently, so no latency improvement is claimed.
- Added `render.yaml`, a non-root multi-stage Dockerfile, Compose configuration, and GitHub Actions CI. Docker is not installed in this environment, so a local Docker build could not be measured; CI runs `docker build`.
- Replaced obsolete Railway settings with Render deployment instructions and updated the legacy `build.sh` entry point to call `make build`.
- Replaced full Framer Motion components with `m` plus `LazyMotion` and removed the layout animation feature that the app did not need. The initial client bundle fell from 170.53 KiB to 154.96 KiB gzip in the Vite build; Lighthouse still measured slow mobile startup, so this is recorded as a size reduction rather than a score improvement.

### Phase 9 — final verification results (2026-11-28)

- `make build` succeeded with JDK 21 and Node 24.13.0. `make test` passed 39 backend, 7 frontend, and 4 Playwright tests. `make lint` passed ktlint, detekt, ESLint, TypeScript, and Prettier.
- Kover reports 92.7% core line coverage (727/784). The browser suite refreshed six screenshots under `docs/screenshots/` from the captured snapshot and disruption fixture.
- The final production JAR returned `/health/ready` 200 with `stale: true` while `TFL_API_BASE` pointed at `127.0.0.1:9`. All five HTTP golden journeys returned the expected direct or one-change line sequence. Full commands and response excerpts are in `docs/VERIFICATION.md`.
- A clean local clone of commit `50fd5f6` completed `make build` successfully in 22 seconds. The final `make run` command served the UI at 200 and returned `/health/ready` 200 with `stale: true` while TfL was unreachable. Lighthouse's 95+ Performance goal remains unmet and is reported without adjustment.

### Phase 10 — technical documentation (2026-11-28)

- Added the audit, architecture, routing algorithm explanation and complexity, ten decision records, interview guide, performance results, OpenAPI contract, deployment guide, and final verification record. README and this build log distinguish measured facts from assumptions and list current data and performance limitations.

### GitHub portfolio cleanup and regression follow-up (2026-11-30)

- The public GitHub branch was still the earlier single-module project. Fast-forwarded it to the tested multi-module rebuild, README, screenshots, documentation, and CI without rewriting existing history. Removed a tracked Kotlin IDE diagnostics log; `.kotlin/` was already ignored for future runs.
- Replaced the outdated repository description and added focused topics for Kotlin, graph algorithms, Dijkstra, Yen, multi-objective optimization, Ktor, React, TypeScript, MapLibre, and TfL Open Data.
- The first GitHub Actions run found a real Yen regression: cycle detection produced positions within a candidate path, but the repair loop used those positions as network edge IDs. It could miss valid loopless alternatives when a cheaper state-graph walk contained a station cycle. The repair now blocks the actual edge at each cycle position, with the failing graph retained as a unit regression test.
- After the fix, `make test`, `make lint`, and `make build` passed on OpenJDK 21.0.13.1. Kover line coverage is now 93.1% (730/784); the suite has 40 backend, 7 frontend, and 4 browser tests.
- GitHub Actions run 46521716772 passed the full workflow, including the Docker build, in 5m16s. Its annotations identified Node 20 action deprecations, so the workflow was upgraded to the current Node 24 releases of checkout, setup-java, and setup-node. Follow-up run 46523011197 passed all checks and Docker in 4m36s without action deprecation warnings.
