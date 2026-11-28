# ADR 006: Yen and Pareto routing

**Context.** A single shortest path cannot show route variety or the time/change trade-off.

**Decision.** Use Yen's K-shortest loopless paths for ranked alternatives and an exact multi-criteria label-setting search for trade-offs.

**Alternatives.** Return only one route, or use a weighted score to combine time and interchanges.

**Consequences.** Users can choose a Pareto-optimal option without arbitrary weighting. Pareto growth is capped at eight interchanges, and Yen's line-labeled multigraph requires station-sequence identity and extra cycle handling.
