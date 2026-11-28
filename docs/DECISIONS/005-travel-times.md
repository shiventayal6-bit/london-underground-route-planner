# ADR 005: Travel-time source

**Context.** Distance divided by a fixed speed is a weak estimate, but this app does not model departure times.

**Decision.** Use median adjacent-stop intervals from recorded TfL timetable responses when available and label remaining distance-based estimates in each edge. Mirror an interval for the reverse edge.

**Alternatives.** Use only Haversine estimates, or build a departure-time timetable model.

**Consequences.** 96.3% of directed edges in the recorded snapshot have timetable interval values. Those are static pair costs and do not include direction-specific variation, headways, or departure time; 3.7% remain estimates.
