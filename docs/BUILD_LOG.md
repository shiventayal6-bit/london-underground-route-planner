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

