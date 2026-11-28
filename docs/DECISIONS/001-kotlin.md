# ADR 001: Kotlin

**Context.** The coursework and existing algorithms are Kotlin, and the core needs a compact JVM implementation.

**Decision.** Keep Kotlin for the backend and routing core.

**Alternatives.** Rewrite the backend in Java, Rust, or TypeScript.

**Consequences.** The project preserves coursework compatibility and shares one type system across algorithms, ingestion, and API. A JVM runtime and toolchain are required.
