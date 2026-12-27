# AGENTS.md: Developer & Coding Agent Guidelines

Global guidelines, architecture topology, and workflows for autonomous coding agents and contributors working on `wiremock-extensions`. Module-specific instructions live in each subproject's `AGENTS.md`, and detailed procedural runbooks live in `.agents/skills/`.

---

## 0. Reference Pointers & Precedence

- **Domain vocabulary:** Read [`GLOSSARY.md`](GLOSSARY.md) before naming types, modules, Admin API fields, CLI flags, or UI labels; use canonical terms and avoid listed synonyms.
- **Architectural decisions:** Read [`docs/adr/`](docs/adr/0034-fcis-dmmf-humble-shell-architecture.md) before proposing structural refactors. **`AGENTS.md`, `CODING_STANDARDS.md`, `GLOSSARY.md`, and `docs/adr/` always take precedence over generic agent skill heuristics** (e.g., `/improve-codebase-architecture` or `/code-review`).
- **Judgement-call standards:** Read [`CODING_STANDARDS.md`](CODING_STANDARDS.md) during implementation, `/code-review`, and **before** fixing state bugs (especially the Anti-`if` Bug-Fix Law, DMMF/Statechart overrides, Humble Shell Law, 4-Bucket UI State, and Ring 0a → 0b Compile-Time Proof First).

---

## 1. Core Architecture & Subproject Topology

`wiremock-extensions` is a modular suite of production extensions for WireMock Standalone (**JDK 21**; JEP 330 for `wiremock-cli`; minimal runtime deps for extension libraries — do **not** apply JEP 458 zero-dep runtime rules to extension library modules).

**Macro-Architecture ([ADR-0034](docs/adr/0034-fcis-dmmf-humble-shell-architecture.md)):** DMMF + FCIS + Hexagonal + **The Humble Shell Law (~100% Pure Core)**:
- **Pure Core (`..core..`, `ui/modules/core/`):** ~100% of business logic, branching decisions, validation rules, and state transitions (`step(State, Event) -> (NextState, List<Effect>)`). Immutable ADTs (`sealed interface` + `record`, non-null via NullAway, zero I/O, zero ambient clocks/randomness, zero logging).
- **Humble Shells & Adapters (`AdminApiExtension`, `ServeEventListener`, `ResponseTransformerV2`, `WireMockCli`, `WireMockConsoleProxy`, UI DOM/HTTP shells):** Zero domain conditionals, zero state transitions, zero scattered mutable domain fields. Strictly: parse edge input → invoke pure `core/` → swap immutable `State` ref & execute `Effect`s → serialize/render output.

| Subproject | Responsibility | Primary Extension Points | Scoped Guide |
| :--- | :--- | :--- | :--- |
| **`wiremock-extension-json-logging`** | Single-line JSON traffic logging with corporate header MDC propagation (`x-correlation-id`, `x-tenant-id`) and runtime Logback level control (`/__admin/logging/levels`, `LOG_LEVEL`). | `RequestFilterV2` (`MdcRequestFilter`), `ServeEventListener` (`JsonLoggingListener`), `AdminApiExtension` (`LoggingAdminEndpoint`) | Root rules |
| **`wiremock-extension-otel`** | In-process OpenTelemetry metrics & W3C trace spans + Prometheus scrape route (`/__admin/metrics/prometheus`). | `ServeEventListener` (`OtelMetricsListener`), `AdminApiExtension` (`PrometheusAdminEndpoint`) | Root rules |
| **`wiremock-extension-openapi`** | OpenAPI 3.0/3.1 YAML/JSON ingestion, request/response example synthesis, and live proxy route generation. | `AdminApiExtension` (`OpenApiAdminEndpoint`) | [`openapi/AGENTS.md`](wiremock-extension-openapi/AGENTS.md) |
| **`wiremock-extension-common`** | Shared traffic classification, boolean query evaluation, indexed journal lookup, and telemetry SPI contracts. | Shared extension SPI & traffic/journal utilities | Root rules |
| **`wiremock-extension-tcp-netem`** | In-process Java 21 virtual-thread L4 TCP network emulation, Toxiproxy v2 REST API, and L7 chaos interceptor. | `AdminApiExtension` (`TcpNetEmAdminEndpoint`), `ServeEventListener` (`NetEmStubListener`) | [`tcp-netem/AGENTS.md`](wiremock-extension-tcp-netem/AGENTS.md) |
| **`wiremock-extension-casual`** | In-process Netty XATMI / Casual protocol TCP gateway, L7 proxy recording, and 2PC/XA transaction participant/forwarding. | `CasualWireMockGateway`, `se.laz.casual.*` standalone client/server | [`casual/AGENTS.md`](wiremock-extension-casual/AGENTS.md) |
| **`wiremock-extension-async`** | In-process Kafka Netty wire sink, AMQP/queue bridge, synthetic journal mediation, and HTTP async triggers (Beta). | `AdminApiExtension` (`AsyncAdminEndpoint`), `ServeEventListener` (`AsyncMessagePublishingListener`) | [`async/AGENTS.md`](wiremock-extension-async/AGENTS.md) |
| **`wiremock-extension-journal`** | In-process adaptive Zstandard dictionary request journal with real-time JVM headroom anti-OOM guard. | `Stores` (`CompressedStores`), `RequestJournalStore`, `AdminApiExtension` (`JournalAdminEndpoint`) | [`journal/AGENTS.md`](wiremock-extension-journal/AGENTS.md) |
| **`wiremock-extension-ui`** | Embedded Vanilla ES6 Web SPA at `/__admin/ui/`, stateless priority-tier lifecycle service, and headless `WireMockConsoleProxy`. | `AdminApiExtension` (`UiAdminApiEndpoint`, `StubLifecycleAdminEndpoint`), `WireMockConsoleProxy` | [`ui/AGENTS.md`](wiremock-extension-ui/AGENTS.md) |
| **`wiremock-extension-bundle`** | Meta-jar aggregating extensions with SPI auto-discovery (`META-INF/services/...ExtensionFactory`) + `StandaloneDevServer`. | Meta-packaging & standalone JavaExec runner | Root rules |
| **`wiremock-cli`** | Lightweight, zero-compile CLI client powered by JDK 21 JEP 330 for terminal observability, stub search, traffic tailing, and NetEm toxic inspection. | JEP 330 standalone runner (`wm`), `WireMockCli` (`wm proxy` invokes `WireMockConsoleProxy` from `wiremock-extension-ui`) | Root rules |
| **`wiremock-examples`** | Case Management reference implementation modeling stateful FSM scenarios and parallel isolation tests. | Reference implementation & integration test suite | Root rules |

---

## 2. Inviolable Constraints

1. **Zero NPM / Zero JS Bundlers (`wiremock-extension-ui`)**:
   - Pure Vanilla ES6 modules (`import` / `export`), HTML, and CSS. **NEVER** introduce `package.json`, `npm`, `yarn`, `pnpm`, Webpack, Vite, or external CDN links. See [`wiremock-extension-ui/AGENTS.md`](wiremock-extension-ui/AGENTS.md).
2. **Terse Documentation & Token Hygiene**:
   - Keep comments concise and focused on contracts, input/output types, DOM IDs, and Admin API routes.
   - **NEVER view or hand-edit `CHANGELOG.md`** (managed automatically by `release-please`).
   - Always pass `-q --console=plain` to `./gradlew` commands during inner-loop work to minimize console log token bloat.
3. **Static Security & Defect Gate Before Formatting (SpotBugs + FindSecBugs, then Spotless)**:
   - Always prioritize semantic correctness and security before aesthetics.
   - Run `./gradlew :<module>:spotbugsMain` (`ignoreFailures = false`) and tests *before* running `./gradlew spotlessApply`.
   - Never format code that still has failing tests, unhandled exceptions, or SpotBugs defect violations.
   - Always use explicit `Locale.ROOT` on case conversions (`toLowerCase(Locale.ROOT)`).
   - Always sanitize potential CRLF (`\r`, `\n`) characters before logging dynamic inputs.
   - Always load classpath resources via static class literals (`MyClass.class.getResourceAsStream(...)`), never `getClass()`.
4. **Strict Zero-Credential-Inspection & No-Circumvention Policy**:
   - **NEVER** extract, dump, or query credentials, tokens, passwords, or secrets (`git credential fill`, OS keychains, `~/.ssh`, `~/.git-credentials`, `~/.netrc`, `~/.aws`, `~/.config/gh`, or environment secret dumps).
   - If a remote resource returns `401` or `403`, reproduce locally or ask the user for the log snippet.

---

## 3. First-Pass-Green Cheat-Sheet (Avoid Linter Loops)

- **Compiler (`-Xlint:all -Werror`) & NullAway (`..core..`):** Never pass/return `null` in `..core..` packages; normalize nullable platform/WireMock calls at adapter edges. Keep JDK 21 compatibility.
- **SpotBugs / FindSecBugs:** Always pass `Locale.ROOT` (`toLowerCase(Locale.ROOT)`), sanitize `\r`/`\n` before logging dynamic strings, load classpath resources via static class literals (`MyClass.class.getResourceAsStream(...)`, never `getClass()`).
- **Humble Shell & PMD:** Keep `CognitiveComplexity <= 15` and `CyclomaticComplexity <= 12`; put domain logic and state transitions in pure `..core..`, not WireMock endpoints or listeners.
- **Closure JSDoc (`wiremock-extension-ui/src/main/resources/ui/**/*.js`):** Use Closure syntax (`!Array<T>`, `!Object<string, T>`, `?number`, `{{ prop: (T|undefined) }=}`, `function(!T): void`) — never TypeScript syntax (`T[]`, `Record<>`, `prop?: T`). Narrow `event.target instanceof Node`; prefer `textContent` or `escapeHtml(...)`; zero `alert()`/`confirm()`.

---

## 4. Concentric Verification Rings (Smallest-Scope-First)

Always run the **tightest ring** that covers your edit. **Never run Ring 3 E2E suites or full `./gradlew check` during active code edits.** Always pass `-q --console=plain`.

| Ring | Trigger | Command |
| :--- | :--- | :--- |
| **Ring 0a — Compile-Time Proof** | Every edit (`< 2s`) | Java: `./gradlew :<module>:compileJava -q --console=plain`<br>Web JS: `./gradlew :wiremock-extension-ui:lintWebJs -q --console=plain` |
| **Ring 0b — Targeted Behavioral Test** | Every TDD step (`< 5s`) | Backend: `./gradlew :<module>:test --tests "ClassName.methodName" -q --console=plain`<br>UI contracts & unit: `./gradlew :wiremock-extension-ui:fastTest -q --console=plain`<br>UI targeted E2E: `./gradlew :wiremock-extension-ui:test --tests "Ui*PlaywrightTest.testMethodName" -q --console=plain`<br>CLI instant run: `./wiremock-cli/bin/wm info` or `java wiremock-cli/src/main/java/com/github/mattiasgreen/wiremock/cli/WireMockCli.java stubs` |
| **Ring 1 — Fast Local Gate** | Feature slice / refactor done (`5–15s`) | `./gradlew fastCheck -q --console=plain` *(incremental `lint` + Level 1–2 `fastTest` + `spotlessCheck`; zero Playwright browsers or Quarkus containers)* |
| **Ring 2 — Pre-Commit / Ticket Gate** | Ticket complete / ready to commit | 1. `./gradlew lint fastTest -q --console=plain`<br>2. `./gradlew spotlessApply check -q --console=plain` *(adds Playwright E2E + `javadoc` + `spotlessCheck`)* |
| **Ring 3 — Pre-Merge / CI Gate** | PR open / merge to `main` | `./gradlew outerLoop -q --console=plain` *(runs full `check` + `pitestCore` + `:wiremock-extension-casual:quarkusIntegrationTest`)* |

---

## 4. Subagent Delegation & On-Demand Skills

- **Token-Smart Subagent Usage**:
  - Delegate broad codebase searches or inspection of large test/HTML files (>30 KB) to the `research` subagent (`Model: "flash"`) so raw file dumps do not bloat the main planner context.
  - Use concurrent `self` subagents for independent parallel tasks (e.g., updating `docs/spec/` documentation while running module verification tests).
- **On-Demand Workspace Skills (`.agents/skills/`)**:
  Workspace-local skills live under `.agents/skills/` (consult the directory for the full set, including general workflow skills such as `tdd`, `code-review`, `diagnosing-bugs`, `grilling`, `pr`, `prototype`, `research`, `wizard`, and `writing-for-agents`). Key project-specific runbooks include:
  - **`adopt-factory-stack`**: Audit and adopt `mattiasgreen/base` guardrails incrementally as a brownfield ratchet.
  - **`frontend-vanilla-es6`**: First-pass-green guide for Zero-NPM Vanilla ES6, MVU, 4-Bucket UI State, Closure JSDoc, and DOM/XSS/a11y invariants.
  - **`feature-pr-lifecycle`**: Activate when creating, verifying, opening PRs, monitoring CI, and merging feature branches to `main`.
  - **`release-and-media`**: Activate when managing release-please PR approvals, tracking releases, and publishing zero-bloat demo video assets.
  - **`ux-audit-and-snapshots`**: Activate when designing, modifying, or reviewing UI features (5-Phase Senior Loop, `captureUiSnapshots`, multimodal inspection, and 5 Lenses UX review).
  - **`pr-and-release-prep`**: Activate before committing, creating a PR, or checking `release-please` / Maven Central readiness.
  - **`demo-video-recording`**: Activate when recording animated GIFs, pitch deck screenshots, or Playwright WebM video tours.
  - **`casual-upstream-sync`**: Activate when modifying `se.laz.casual.*` protocol classes in `wiremock-extension-casual`.
  - **`codebase-design` & `improve-codebase-architecture`**: Activate when assessing module depth, restructuring interfaces/seams/adapters, reducing shallow modules, or generating visual architecture reports.
  - **`domain-modeling` & `to-spec`**: Activate when defining ubiquitous domain language, drafting specifications, or setting up testing seams.

---

## Agent skills

### Issue tracker

GitHub Issues (`mattiasgreen/wiremock-extensions`) via the `gh` CLI. See `docs/agents/issue-tracker.md`.

### Triage labels

Default five canonical triage roles (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`). See `docs/agents/triage-labels.md`.

### Domain docs

Single-context (`GLOSSARY.md` + `docs/adr/` at the repo root). See `docs/agents/domain.md`.
