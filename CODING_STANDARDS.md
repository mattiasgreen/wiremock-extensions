# Coding Standards

Judgement-call standards enforced during implementation and `/code-review` across `wiremock-extensions`. Mechanical rules (compiler `-Werror`, SpotBugs + FindSecBugs, Closure Compiler `lintWebJs`, ArchUnit, PMD/CPD, HTML/CSS/DOM/Docs contracts, Spotless) are enforced deterministically by Gradle in Ring 1 — do not re-audit what tooling already checks.

---

## 1. Overrides to Generic `/code-review` Smell Baselines

This repository uses **Domain Modeling Made Functional (DMMF)** + **FCIS** + **JDK 21 ADTs** (`sealed interface` + `record` + exhaustive `switch`). These repo standards explicitly override generic OO smell heuristics:

- **Pure functions over immutable `record`s are NOT *Feature Envy*.** Do not suggest moving domain functions into mutable stateful objects.
- **Exhaustive `switch` expressions over `sealed interface` sum types are NOT *Repeated Switches*.** Prefer explicit pattern matching over inheritance hierarchies.
- **1 production adapter + 1 in-memory test fake = 2 real adapters.** Do not flag narrow port interfaces as *Speculative Generality*.

---

## 2. The Humble Shell Law (~100% Pure Core)

~100% of business logic, branching decisions, validation rules, and state transitions belong in pure `core/` (and `ui/modules/core/` for the Web SPA):

- **Humble Shells & Adapters:** WireMock extensions (`AdminApiExtension`, `ServeEventListener`, `ResponseTransformerV2`, `RequestFilterV2`), TCP/Netty gateways, `WireMockCli`, `WireMockConsoleProxy`, and `web/shell/` modules must contain **zero** domain conditionals, **zero** business calculations, **zero** state-transition logic, and **zero** scattered mutable domain fields.
- **Four permitted shell operations only:**
  1. **Parse** untrusted edge input (HTTP/TCP/CLI/DOM/URL) into validated `core/` values or `Event`s.
  2. **Invoke** a pure `core/` function or effect machine `step(State, Event) -> (NextState, List<Effect>)`.
  3. **Swap & Interpret** — atomically swap a single thread-safe reference (`AtomicReference<State>` or synchronized holder) to the immutable `core/` `State` snapshot and execute returned `Effect`s against ports/WireMock APIs.
  4. **Render / Serialize** the typed `core/` result to HTTP/JSON/stdout/DOM.
- **Rule of thumb:** If you are writing an `if` or `switch` on domain state outside `core/`, move it into `core/`.

---

## 3. Domain Modeling, State-Space Reduction & Minimalism

- **Collapse products ($\times$) into sums ($+$):** Prefer `sealed interface` + `record` sum types over flat records with booleans or `Optional` fields whenever field presence depends on state.
- **Store only essential state (*Out of the Tar Pit*):** Never store derived fields (`filteredList`, `selectedCount`, `allSelected`, `isDirty`); compute them in pure selectors.
- **Hierarchical & orthogonal statecharts (*Harel*):** Scope ephemeral child state inside its parent state variant so leaving the parent destroys child state by construction; isolate independent concerns into orthogonal sub-machines and merge interacting ones (e.g., `autoRefresh` + `visibilitychange`) into a single machine.
- **The Anti-`if` Bug-Fix Law:** When fixing a bug where *"X happened while in state Y"*, do **not** reflexively add another `if (!isY)` guard. Ask *"Why was state Y + event X even representable?"* and reshape the sum type / state machine so the illegal state cannot be reached.
- **Domain Primitives (*Parse, Don't Validate*):** Parse untrusted external strings (paths, URLs, query expressions, toxic names, tenant IDs) into validated domain types at the edge; `core/` trusts constructed primitives unconditionally.
- **Type-Level Confidentiality:** Wrap secrets in `Secret<T>` and PII in `Pii<T>` in `core/`; never log raw secrets or unmasked PII.
- **No shallow pass-through wrappers:** Avoid middle-man classes or methods that only forward calls without adding a real domain abstraction or boundary translation.
- **Orthogonality & CQS:** Operations across extensions must have no hidden cross-effects, and queries must never mutate state.
- **Spec-to-Verification Parity:** Every new user-facing control, Admin API endpoint, CLI subcommand, or state transition in a PR must ship with at least one automated behavioral test exercising it.

---

## 4. Runtime Scope & Modality Isolation

- **JDK 21 & JEP 330:** Keep JDK 21 source/bytecode compatibility across all modules and JEP 330 zero-compile source launch for `wiremock-cli`. Do not apply JEP 458 zero-dependency runtime rules to WireMock extension library modules.
- **Modality Isolation:** Keep domain error messages in `core/` strictly in canonical `GLOSSARY.md` terms. Never embed HTTP status codes, CLI flags, or DOM selectors inside `core/` logic; translate errors at the HTTP/CLI/UI edge.
- **Frontend Single Domain Authority & Zero Blocking Dialogs:** Never duplicate backend domain rules in JS; use `RemoteData` (`not_asked | loading | failure | success`) and URL-addressable state (`RouterPort`). Never introduce new `window.alert()` or `window.confirm()` calls — use non-blocking toasts and `<dialog>`.

---

## 5. Resilience & Operator Visibility

- Pull retry, backoff, timeout, and circuit-breaker transitions into `core/` as pure `(State, Event) -> (NextState, List<Effect>)` machines verified via deterministic simulation tests.
- Every I/O call (HTTP, TCP socket, subprocess, lock) must have an explicit bounded timeout.
- Never silently swallow exceptions (zero empty `catch` blocks); surface margins, saturation, and explainable state rather than opaque binary failures.
