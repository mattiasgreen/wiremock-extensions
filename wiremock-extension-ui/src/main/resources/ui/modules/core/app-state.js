/**
 * @fileoverview Pure functional core for WireMock Console UI state:
 * RemoteData ADT, ModalState tagged union, pure URL/target/strategy resolvers,
 * and derived state selectors.
 * Zero browser globals, zero DOM access, zero network/storage I/O.
 */

/**
 * @typedef {{
 *   status: string,
 *   data: *,
 *   error: ?string
 * }}
 */
export let RemoteData;

/**
 * @typedef {{
 *   proto: string,
 *   host: string,
 *   prefix: string,
 *   fullUrl: string
 * }}
 */
export let TargetConfig;

/**
 * @typedef {{
 *   core: boolean,
 *   lifecycle: boolean,
 *   netem: boolean,
 *   metrics: boolean,
 *   casual: boolean,
 *   async: boolean,
 *   journal: boolean
 * }}
 */
export let CapabilitiesMap;

/**
 * @typedef {{
 *   capabilities: !CapabilitiesMap,
 *   versionInfo: ?Object
 * }}
 */
export let CapabilitiesPayload;

/**
 * @typedef {{
 *   kind: string,
 *   activeTab: (string|undefined),
 *   title: (string|undefined),
 *   editable: (boolean|undefined),
 *   mode: (string|undefined)
 * }}
 */
export let ModalState;

/**
 * Optimistic capability defaults prior to probing or on probe failure.
 *
 * @const {!CapabilitiesMap}
 */
export const DEFAULT_CAPABILITIES = Object.freeze({
  core: true,
  lifecycle: true,
  netem: true,
  metrics: true,
  casual: true,
  async: true,
  journal: true
});

// ---------------------------------------------------------------------------
// RemoteData ADT
// ---------------------------------------------------------------------------

/**
 * @returns {!RemoteData}
 */
export function notAsked() {
  return Object.freeze({ status: 'not-asked', data: null, error: null });
}

/**
 * @returns {!RemoteData}
 */
export function loading() {
  return Object.freeze({ status: 'loading', data: null, error: null });
}

/**
 * @param {*} error
 * @returns {!RemoteData}
 */
export function failure(error) {
  const message = error instanceof Error
    ? error.message
    : String(error || 'Unknown error');
  return Object.freeze({ status: 'failure', data: null, error: message });
}

/**
 * @param {*} data
 * @returns {!RemoteData}
 */
export function success(data) {
  return Object.freeze({ status: 'success', data, error: null });
}

/**
 * @param {?RemoteData|undefined} rd
 * @returns {boolean}
 */
export function isNotAsked(rd) {
  return Boolean(rd && rd.status === 'not-asked');
}

/**
 * @param {?RemoteData|undefined} rd
 * @returns {boolean}
 */
export function isLoading(rd) {
  return Boolean(rd && rd.status === 'loading');
}

/**
 * @param {?RemoteData|undefined} rd
 * @returns {boolean}
 */
export function isFailure(rd) {
  return Boolean(rd && rd.status === 'failure');
}

/**
 * @param {?RemoteData|undefined} rd
 * @returns {boolean}
 */
export function isSuccess(rd) {
  return Boolean(rd && rd.status === 'success');
}

// ---------------------------------------------------------------------------
// ModalState Tagged Union
// ---------------------------------------------------------------------------

/**
 * @returns {!ModalState}
 */
export function modalClosed() {
  return Object.freeze({ kind: 'closed' });
}

/**
 * @param {string=} title
 * @param {boolean=} editable
 * @param {string=} mode
 * @returns {!ModalState}
 */
export function modalDocumentWorkspace(title = 'Document Workspace', editable = false, mode = 'DOCUMENT_VIEWER') {
  return Object.freeze({
    kind: 'document-workspace',
    title: String(title || 'Document Workspace'),
    editable: Boolean(editable),
    mode: mode === 'SECTION_EDITOR' ? 'SECTION_EDITOR' : 'DOCUMENT_VIEWER'
  });
}

/**
 * @param {string=} activeTab
 * @returns {!ModalState}
 */
export function modalImport(activeTab = 'openapi') {
  return Object.freeze({
    kind: 'import',
    activeTab: activeTab === 'bundle' ? 'bundle' : 'openapi'
  });
}

/**
 * @param {string=} activeTab
 * @returns {!ModalState}
 */
export function modalSettings(activeTab = 'target') {
  const normalized = ['target', 'headers', 'exclusions', 'sync'].includes(activeTab)
    ? activeTab
    : 'target';
  return Object.freeze({
    kind: 'settings',
    activeTab: normalized
  });
}

/**
 * @returns {!ModalState}
 */
export function modalNetemToxic() {
  return Object.freeze({ kind: 'netem-toxic' });
}

/**
 * @returns {!ModalState}
 */
export function modalQueuesBrokers() {
  return Object.freeze({ kind: 'queues-brokers' });
}

/**
 * @param {?ModalState|undefined} modalState
 * @param {string=} kind
 * @returns {boolean}
 */
export function isModalOpen(modalState, kind = undefined) {
  if (!modalState || !modalState.kind) return false;
  if (kind !== undefined) {
    return modalState.kind === kind;
  }
  return modalState.kind !== 'closed';
}

/**
 * @param {?ModalState|undefined} modalState
 * @returns {string}
 */
export function getActiveModalKind(modalState) {
  return (modalState && modalState.kind) ? modalState.kind : 'closed';
}

// ---------------------------------------------------------------------------
// Pure Target URL & Connection Strategy Helpers
// ---------------------------------------------------------------------------

/**
 * Parses a raw target host URL into its normalized components.
 *
 * @param {?string|undefined} rawUrl
 * @returns {?TargetConfig}
 */
export function parseTargetUrl(rawUrl) {
  if (!rawUrl || !rawUrl.trim()) return null;
  let clean = rawUrl.trim().replace(/\/+$/, '');
  if (!clean.startsWith('http://') && !clean.startsWith('https://')) {
    clean = 'http://' + clean;
  }
  try {
    const parsed = new URL(clean);
    const proto = parsed.protocol.replace(':', '');
    const host = parsed.host;
    const prefix = parsed.pathname && parsed.pathname !== '/'
      ? parsed.pathname.replace(/\/+$/, '')
      : '';
    return {
      proto,
      host,
      prefix,
      fullUrl: `${parsed.protocol}//${parsed.host}${prefix}`
    };
  } catch (_) {
    return null;
  }
}

/**
 * Resolves the initial target WireMock URL from URL search and hash strings.
 *
 * @param {?string|undefined} search
 * @param {?string|undefined} hash
 * @returns {string}
 */
export function resolveTargetFromParams(search, hash) {
  const searchParams = new URLSearchParams(search || '');
  const target = searchParams.get('wiremock') || searchParams.get('target');
  if (target) {
    return target.trim().replace(/\/+$/, '');
  }
  const safeHash = hash || '';
  const qIdx = safeHash.indexOf('?');
  if (qIdx !== -1) {
    const hashParams = new URLSearchParams(safeHash.substring(qIdx + 1));
    const hashTarget = hashParams.get('wiremock') || hashParams.get('target');
    if (hashTarget) {
      return hashTarget.trim().replace(/\/+$/, '');
    }
  }
  return '';
}

/**
 * Resolves the connection strategy ('proxy' | 'direct') from URL search and hash strings.
 *
 * @param {?string|undefined} search
 * @param {?string|undefined} hash
 * @returns {string}
 */
export function resolveStrategyFromParams(search, hash) {
  const searchParams = new URLSearchParams(search || '');
  const strat = searchParams.get('strategy');
  if (strat === 'direct' || strat === 'proxy') return strat;
  const safeHash = hash || '';
  const qIdx = safeHash.indexOf('?');
  if (qIdx !== -1) {
    const hashParams = new URLSearchParams(safeHash.substring(qIdx + 1));
    const hashStrat = hashParams.get('strategy');
    if (hashStrat === 'direct' || hashStrat === 'proxy') return hashStrat;
  }
  return 'proxy';
}

/**
 * Computes the effective WireMock base URI from target config, browser location parts, and apiBaseUrl.
 *
 * @param {?TargetConfig|undefined} targetConfig
 * @param {?string|undefined} origin
 * @param {?string|undefined} pathname
 * @param {?string|undefined} apiBaseUrl
 * @returns {string}
 */
export function computeWireMockUri(targetConfig, origin, pathname, apiBaseUrl) {
  if (targetConfig && targetConfig.fullUrl) {
    return targetConfig.fullUrl;
  }
  if (apiBaseUrl) {
    return apiBaseUrl.replace(/\/+$/, '');
  }
  const safeOrigin = (origin && origin !== 'null') ? origin : '';
  const safePath = pathname || '';
  const idx = safePath.indexOf('/__admin/ui');
  const prefix = idx > 0 ? safePath.substring(0, idx) : '';
  const combined = (safeOrigin + prefix).replace(/\/+$/, '');
  if (combined) {
    return combined;
  }
  return 'http://localhost:8080';
}

// ---------------------------------------------------------------------------
// Pure Derived Selectors
// ---------------------------------------------------------------------------

/**
 * Derives the parsed TargetConfig from appState.apiBaseUrl.
 *
 * @param {?Object|undefined} appState
 * @returns {?TargetConfig}
 */
export function getTargetConfig(appState) {
  if (!appState || typeof appState['apiBaseUrl'] !== 'string') return null;
  return parseTargetUrl(appState['apiBaseUrl']);
}

/**
 * Returns true if the console is targeting a remote WireMock host.
 *
 * @param {?Object|undefined} appState
 * @returns {boolean}
 */
export function isTargetingRemote(appState) {
  return Boolean(getTargetConfig(appState));
}

/**
 * Derives the active capability flags map from capabilitiesResource,
 * falling back to optimistic DEFAULT_CAPABILITIES before detection or on failure.
 *
 * @param {?Object|undefined} appState
 * @returns {!CapabilitiesMap}
 */
export function getCapabilities(appState) {
  const rd = appState ? /** @type {?RemoteData} */ (appState['capabilitiesResource']) : null;
  if (isSuccess(rd) && rd && rd.data && typeof rd.data === 'object' && rd.data['capabilities']) {
    return /** @type {!CapabilitiesMap} */ (rd.data['capabilities']);
  }
  return DEFAULT_CAPABILITIES;
}

/**
 * Returns true once capability probing has settled (success or failure).
 *
 * @param {?Object|undefined} appState
 * @returns {boolean}
 */
export function isCapabilitiesDetected(appState) {
  const rd = appState ? /** @type {?RemoteData} */ (appState['capabilitiesResource']) : null;
  return isSuccess(rd) || isFailure(rd);
}

/**
 * Derives the backend version info payload from capabilitiesResource.
 *
 * @param {?Object|undefined} appState
 * @returns {?Object}
 */
export function getBackendVersionInfo(appState) {
  const rd = appState ? /** @type {?RemoteData} */ (appState['capabilitiesResource']) : null;
  if (isSuccess(rd) && rd && rd.data && typeof rd.data === 'object') {
    const info = rd.data['versionInfo'];
    return (info && typeof info === 'object') ? /** @type {!Object} */ (info) : null;
  }
  return null;
}

/**
 * Derives the loaded scenarios array from scenariosResource.
 *
 * @param {?Object|undefined} appState
 * @returns {!Array<!Object>}
 */
export function getScenarios(appState) {
  const rd = appState ? /** @type {?RemoteData} */ (appState['scenariosResource']) : null;
  if (isSuccess(rd) && rd && Array.isArray(rd.data)) {
    return /** @type {!Array<!Object>} */ (rd.data);
  }
  return [];
}

/**
 * Derives the journal server metadata from journalResource.
 *
 * @param {?Object|undefined} appState
 * @returns {?Object}
 */
export function getJournalMeta(appState) {
  const rd = appState ? /** @type {?RemoteData} */ (appState['journalResource']) : null;
  if (isSuccess(rd) && rd && rd.data && typeof rd.data === 'object') {
    const meta = rd.data['meta'];
    return (meta && typeof meta === 'object') ? /** @type {!Object} */ (meta) : null;
  }
  return null;
}

/**
 * Derives whether the current journal dataset was filtered server-side.
 *
 * @param {?Object|undefined} appState
 * @returns {boolean}
 */
export function isJournalServerFiltered(appState) {
  const rd = appState ? /** @type {?RemoteData} */ (appState['journalResource']) : null;
  if (isSuccess(rd) && rd && rd.data && typeof rd.data === 'object') {
    return Boolean(rd.data['serverFiltered']);
  }
  return false;
}

/**
 * Resolves the tester's context stub by ID against the current stubs catalog.
 *
 * @param {?Object|undefined} appState
 * @param {?Array<!Object>|undefined} stubs
 * @returns {?Object}
 */
export function getContextStub(appState, stubs) {
  const id = appState && typeof appState['contextStubId'] === 'string'
    ? appState['contextStubId']
    : null;
  if (!id || !Array.isArray(stubs)) return null;
  for (let i = 0; i < stubs.length; i++) {
    const s = stubs[i];
    if (s && (s['id'] === id || s['uuid'] === id)) {
      return s;
    }
  }
  return null;
}
