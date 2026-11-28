# ADR 002: Ktor

**Context.** The app needs a small asynchronous HTTP API, SSE, tests without binding a real port, and a Kotlin-native stack.

**Decision.** Use Ktor for the server and TfL HTTP client.

**Alternatives.** Spring Boot, a hand-written JDK server, or a Node API.

**Consequences.** Routing stays lightweight and `testApplication` can exercise the HTTP contract. The application must explicitly configure lifecycle, serialization, logging, and security headers.
