# Glossary

Canonical domain vocabulary for `wiremock-extensions`. Read before naming types, modules, Admin API fields, CLI flags, or UI labels.

> Keep this file strictly free of implementation details. Public type names using terms listed under **Avoid** will fail the ArchUnit Glossary guard (ratcheted in Slice 3).

---

## Core Concepts

### Stub Mapping
A WireMock HTTP request-matching and response definition managed via `/__admin/mappings`.
- **Avoid:** `MockRule`, `RouteStub`

### Disabled Stub
A Stub Mapping temporarily parked out of active WireMock matching by the lifecycle store without deleting its definition.
- **Avoid:** `PausedStub`, `MutedStub`

### Serve Event
A recorded HTTP request/response exchange captured in WireMock's request journal, including match verdict and timing metadata.
- **Avoid:** `TrafficRecord`, `RequestLogEntry`

### Scenario
A WireMock built-in finite-state sequence where Stub Mappings transition between named states.
- **Avoid:** `WorkflowFsm`

### Stateful Model
An in-memory entity definition evaluated by `wiremock-extension-stateful` (AST guards, mutations, and multi-tenant isolation).
- **Avoid:** `DynamicEntitySchema`

### Toxic
A configurable L4 TCP or L7 HTTP network impairment (latency, bandwidth, reset, timeout, jitter) managed by `wiremock-extension-tcp-netem`.
- **Avoid:** `FaultRule`, `ChaosFilter`

### Casual Gateway
The in-process Netty XATMI / Casual protocol TCP server, L7 proxy recorder, and 2PC/XA participant provided by `wiremock-extension-casual`.
- **Avoid:** `XatmiBridge`

### Console Proxy
The lightweight local HTTP reverse proxy (`WireMockConsoleProxy`) that serves the Web SPA and forwards `/__admin/*` calls to a remote WireMock instance without CORS friction.
- **Avoid:** `UiRelay`, `CorsBridge`

### Extension Bundle
The aggregated meta-artifact (`wiremock-extension-bundle`) that wires all extensions via WireMock SPI auto-discovery (`ExtensionFactory`).
- **Avoid:** `PluginPack`
