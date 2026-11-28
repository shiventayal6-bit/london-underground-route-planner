# ADR 007: Immutable status snapshots

**Context.** Polling code and request threads must not race over mutable status fields.

**Decision.** Pass immutable `NetworkStatus` values into routing and atomically publish a whole runtime snapshot.

**Alternatives.** Mutate `Line` or `Station` status fields in place, or lock every query while polling.

**Consequences.** Each query observes one consistent network/status pair and the cache key can include a status version. A poll briefly leaves the previous complete snapshot active while a new one is built.
