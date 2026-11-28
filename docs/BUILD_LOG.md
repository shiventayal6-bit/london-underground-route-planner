# Build log

## Phase 0 — Audit (2026-11-28)

- Read the existing Kotlin sources, Gradle build, Docker/Railway configuration, and tests.
- Baseline: with JDK 21 and a temporary Gradle cache, `./gradlew clean test --no-daemon` passed all 9 existing tests. The default early-access JDK 25 could not run the repository's Gradle 8.10 build.
- Live TfL load succeeded: 272 stations, 11 Tube lines, and 756 directed segments. The existing server returned direct routes for the four journeys recorded in `AUDIT.md`.
- Preserved the pre-existing uncommitted tie-break change in `src/main/kotlin/journeyplan/RoutePlanner.kt`; it prefers fewer changes when travel-time costs tie. The change will be carried into the legacy compatibility implementation.
- Assumptions: use the live TfL API to record a baseline, but use captured fixtures for deterministic tests. Treat the old distance-derived minutes as display-only estimates until timetable coverage is proven. Do not claim performance, coverage, Lighthouse, or end-to-end results until the corresponding measurement has actually run.
- Environment limit: network and writes outside the repository are restricted by default. The baseline run required an approved elevated Gradle invocation and used `/private/tmp/kjp-gradle`; project artifacts remain in the repository.

## Phases 1–10

Pending. Add an entry after each phase or material implementation milestone, including failed checks and assumptions.
