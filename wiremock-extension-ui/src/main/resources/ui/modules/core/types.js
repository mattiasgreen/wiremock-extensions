/**
 * Pure Functional Core: Shared Closure Compiler @typedef contracts for Admin API DTOs.
 * Zero DOM, zero browser globals, zero I/O.
 */

/**
 * @typedef {{
 *   id: (string|undefined),
 *   wasMatched: (boolean|undefined),
 *   request: (?Object<string, *>|undefined),
 *   response: (?Object<string, *>|undefined),
 *   responseDefinition: (?Object<string, *>|undefined),
 *   stubMapping: (?Object<string, *>|undefined),
 *   timing: (?Object<string, *>|undefined)
 * }}
 */
export let ServeEvent;

/**
 * @typedef {{
 *   name: string,
 *   listenPort: number,
 *   targetHost: string,
 *   targetPort: number,
 *   enabled: (boolean|undefined),
 *   stats: (?Object<string, number>|undefined),
 *   toxics: (!Array<!Object<string, *>>|undefined)
 * }}
 */
export let NetEmProxy;

/**
 * @typedef {{
 *   timestampEpochMs: number,
 *   scope: (string|null|undefined),
 *   correlationId: (string|null|undefined),
 *   clientAddress: (string|null|undefined),
 *   durationMs: number,
 *   bytesUpstream: number,
 *   bytesDownstream: number,
 *   appliedToxics: (string|null|undefined),
 *   terminationReason: (string|null|undefined),
 *   impaired: boolean
 * }}
 */
export let NetEmJournalEntry;

/**
 * @typedef {{
 *   totalStubsCreated: (number|undefined),
 *   error: (string|undefined)
 * }}
 */
export let OpenApiImportResponse;
