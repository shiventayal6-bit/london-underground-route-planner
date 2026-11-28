# ADR 004: TfL ID identity

**Context.** Cleaned station names merge distinct facilities and can change independently of graph identity.

**Decision.** Use TfL station/NaPTAN IDs for station identity, with separate value classes for station and line IDs.

**Alternatives.** Key stations by display name or use local generated integer IDs.

**Consequences.** Duplicate display names remain distinct and the UI can disambiguate by lines and location. TfL stop-point normalization still depends on its `stationId` fields being present and stable.
