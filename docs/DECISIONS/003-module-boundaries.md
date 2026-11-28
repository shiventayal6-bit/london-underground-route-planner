# ADR 003: Module boundaries

**Context.** The original application mixed routing, TfL data access, HTTP, and browser markup.

**Decision.** Split `core`, `tfl`, `server`, and `bench`; keep the React application in `web`.

**Alternatives.** Keep one Gradle module or split every DTO and adapter into separate modules.

**Consequences.** Core tests can run without I/O frameworks and boundaries are reviewable. The build has more configuration and a frontend build step that the server JAR must package.
