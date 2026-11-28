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

### Phase 6 — Ktor API and snapshot lifecycle (in progress, 2026-11-28)

- Replaced the old embedded HTML handler and request-time TfL loader with a Ktor API over the new domain and ingestion modules. The server loads a disk snapshot first, then the bundled snapshot, marks snapshot-backed data stale, and begins TfL refresh/status polling in background coroutines.
- Network and status are held in one `AtomicReference<RuntimeNetworkState>`. Routes capture that value once before validating or routing; refreshed state is published as a whole. A simulated 503 test confirms the bundled 272-station network stays ready and is marked stale with an error when TfL cannot refresh.
- Added `/api/v1/stations`, `/lines`, `/stations/search`, `/journeys`, `/status/stream`, `/meta`, plus liveness, readiness, and Prometheus metrics. Journey routing runs on `Dispatchers.Default`; Caffeine keys include network timestamp and status version. Problems use `application/problem+json`, including 400, 404, 422, 429, and 503 cases.
- Added a fixed-window in-process rate limiter, dev-only CORS, gzip/deflate compression, security headers, request IDs, and JSON-formatted HTTP request logs. Deployment settings come from `application.conf` with environment overrides.
- `:server:test` passed 9 reported cases across the Ktor `testApplication` endpoint tests and the offline lifecycle test. These cover status stream serialization through `?once=true`, cache invalidation on status version, and error mappings. Normal SSE remains a continuous stream.
- Remaining in this phase: OpenAPI contract, broader configuration validation, and static production frontend serving. Brotli compression for dynamically generated API responses is not in place; the Ktor compressor currently enables gzip and deflate.

