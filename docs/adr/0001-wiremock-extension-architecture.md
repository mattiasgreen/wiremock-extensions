---
status: accepted
---

# 0001 — DMMF, FCIS, Humble Shell Law & WireMock Extension Boundaries

## Decision

`wiremock-extensions` adopts **Domain Modeling Made Functional (DMMF)** combined with **Functional Core, Imperative Shell (FCIS)**, **Hexagonal Ports & Adapters**, and **The Humble Shell Law (~100% Pure Core)** as its non-negotiable macro-architecture, adapted for a multi-module **JDK 21** WireMock Standalone extension suite:

1. **~100% Pure Functional Core (`..core..` and designated pure domain packages):**
   - Immutable algebraic data types (`sealed interface` + `record`, zero `null`, minimal `Optional`) and pure, total functions.
   - Zero I/O, zero ambient clocks or randomness, zero logging, zero WireMock/Netty/HTTP/DOM framework coupling.
   - Stateful workflows, retries, timeouts, matching, AST evaluation, and UI transitions are modeled as pure functions or effect machines: `step(State, Event) -> (NextState, List<Effect>)`.
   - Existing pure core packages (ratchet baseline): `stateful.ast`, `stateful.engine`, `netem.model`, `netem.matcher`, `ui.JournalFilterService`, `ui.JournalQueryMatcher`, plus any new `..core..` or `ui/modules/core/` packages.
2. **The Humble Shell Law (`shell/`, WireMock extensions, CLI, `web/shell/`):**
   - All WireMock SPI adapters (`AdminApiExtension`, `ServeEventListener`, `ResponseTransformerV2`, `RequestFilterV2`), TCP/Netty gateways, `WireMockCli`, `WireMockConsoleProxy`, and `web/shell/` DOM/HTTP modules are **Humble Objects**.
   - **Zero** domain conditionals, **zero** business calculations, **zero** state-transition logic, and **zero** scattered mutable domain fields outside `core/`.
   - Permitted operations are strictly: (a) parse edge input into validated `core/` values/`Event`s, (b) invoke pure `core/` logic, (c) swap a single thread-safe reference to an immutable `core/` `State` snapshot and execute returned `Effect`s against ports/WireMock APIs, and (d) serialize/render the result.
3. **JDK 21 & Runtime Scope (Explicit Adaptation from `base`):**
   - All library modules target **JDK 21** with minimal, explicit runtime dependencies (WireMock SPI, Netty/Casual, OpenTelemetry, Swagger Parser) — **do not** apply JEP 458 zero-dependency runtime rules to extension library modules.
   - `wiremock-cli` retains **JDK 21 JEP 330** zero-compile single-file source launch (`wm`).
   - `wiremock-extension-ui` remains **100% Zero-NPM Pure Vanilla ES6** (`<script type="module">`, zero bundlers, zero external CDNs).
4. **Brownfield Ratchet Adoption:**
   - Pre-existing legacy violations are frozen via `FreezingArchRule` and PMD baselines so **all new and modified code is 100% compliant from Day 1** while legacy hotspots burn down incrementally.

## Considered Options

- **Keep logic inside WireMock `AdminApiExtension` / `ServeEventListener` / imperative JS handlers:** Fast for one-off tweaks, but couples domain rules to WireMock/Playwright lifecycles, slows inner-loop testing, and makes state-space reasoning impossible.
- **Big-bang rewrite of all 10 modules into strict `core/` + `shell/` + `platform/` packages:** High churn and merge risk with zero immediate user value.
- **DMMF + FCIS + Humble Shell Law adopted as a brownfield ratchet (chosen):** Guarantees ~100% pure core for all new/modified code immediately while preserving JDK 21 compatibility and zero-regression stability.

## Consequences

- `AGENTS.md`, `CODING_STANDARDS.md`, `GLOSSARY.md`, and `docs/adr/` take precedence over generic agent skills (`/improve-codebase-architecture`, `/code-review`).
- Architecture review skills may deepen modules *within* `core/` or *within* adapters, but must **never** collapse the `core/` ↔ `shell/`/adapter boundary.
- Mechanical gates enforce both directions of the boundary: ArchUnit keeps I/O out of `core/`, while PMD complexity caps and UI module contracts keep logic and state out of humble shells.
