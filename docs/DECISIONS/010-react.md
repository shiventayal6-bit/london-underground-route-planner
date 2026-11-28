# ADR 010: React frontend

**Context.** The interface has live query state, URL state, a map, accessible comboboxes, and several responsive result states.

**Decision.** Use React with strict TypeScript, Vite, TanStack Query, and Zod.

**Alternatives.** Keep a hand-written HTML/JavaScript page or use a server-rendered template.

**Consequences.** UI and API state are testable as components, while runtime schemas reject malformed responses. The browser has a build pipeline and more dependencies than the original static page.
