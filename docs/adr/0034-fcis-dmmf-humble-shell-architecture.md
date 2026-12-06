---
status: accepted
---

# 0034 — DMMF, FCIS, Humble Shell Law & Brownfield Ratchet Standards

## Decision

`wiremock-extensions` adopts **`mattiasgreen/base@9d60119`** standards — **Domain Modeling Made Functional (DMMF)**, **Functional Core, Imperative Shell (FCIS)**, **Hexagonal Ports & Adapters**, **The Humble Shell Law (~100% Pure Core)**, and **4-Bucket UI State** — as a non-negotiable brownfield ratchet across all 12 subprojects:

1. **~100% Pure Functional Core (`..core..` and designated pure domain packages):**
   - Immutable algebraic data types (`sealed interface` + `record`, non-null by default via NullAway, minimal `Optional`) and pure, total functions.
   - Zero I/O, zero ambient clocks/randomness, zero logging, zero WireMock/Netty/HTTP/DOM coupling.
   - Stateful workflows, retries, timeouts, and matching are modeled as pure functions or effect machines: `step(State, Event) -> (NextState, List<Effect>)`.
2. **The Humble Shell Law (`shell/`, WireMock extensions, CLI, `ui/modules/`):**
   - All WireMock SPI adapters (`AdminApiExtension`, `ServeEventListener`, `ResponseTransformerV2`, `RequestFilterV2`), TCP/Netty gateways, `WireMockCli`, `WireMockConsoleProxy`, and UI DOM/HTTP modules are **Humble Objects** with zero domain conditionals, zero state transitions, and zero scattered mutable domain fields.
   - Permitted operations are strictly: (a) parse edge input into validated `core/` values/`Event`s, (b) invoke pure `core/` logic, (c) swap a single thread-safe reference to an immutable `core/` `State` snapshot and execute returned `Effect`s, and (d) serialize/render output.
3. **JDK 21 & Runtime Scope (Explicit Adaptation from `base`):**
   - All library modules target **JDK 21** with minimal, explicit runtime dependencies (WireMock SPI, Netty/Casual, OpenTelemetry, Swagger Parser, Kafka/Proton/Zstd) — do **not** apply JEP 458 zero-dependency runtime rules to extension library modules.
   - `wiremock-cli` retains **JDK 21 JEP 330** zero-compile single-file source launch (`wm`).
   - `wiremock-extension-ui` remains **100% Zero-NPM Pure Vanilla ES6** (`<script type="module">`, zero bundlers, zero external CDNs).
4. **Brownfield Ratchet Enforcement:**
   - Pre-existing legacy violations are frozen in committed baselines (`FreezingArchRule`, PMD `violationSuppressXPath`, ES6 cycle ratchet) so **all new and modified code is 100% compliant from Day 1** while legacy hotspots burn down incrementally.

## Considered Options

- **Keep domain logic inside WireMock `AdminApiExtension` / `ServeEventListener` / imperative JS handlers:** Couples domain logic to WireMock/Playwright lifecycles and slows inner-loop verification.
- **Big-bang rewrite of all 12 subprojects:** High merge risk with zero immediate user value.
- **Brownfield Ratchet (chosen):** Establishes mechanical enforcement immediately (Closure `lintWebJs`, W3C Nu `lintHtml`, ArchUnit `FreezingArchRule`, PMD complexity, Error Prone/NullAway on `..core..`, core PITest, `axe-core` WCAG) with zero regressions.

## Consequences

- `AGENTS.md`, `CODING_STANDARDS.md`, `GLOSSARY.md`, and `docs/adr/` always take precedence over generic agent skills (`/improve-codebase-architecture`, `/code-review`).
- Architecture review skills may deepen modules *within* `core/` or *within* adapters, but must **never** collapse the `core/` ↔ `shell/`/adapter boundary.
- Mechanical gates enforce both directions: ArchUnit + NullAway keep I/O and `null` out of `core/`, while PMD complexity caps and UI module contracts keep logic and state out of humble shells.
