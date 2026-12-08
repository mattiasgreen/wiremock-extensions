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
 * Pure essential application state snapshot.
 *
 * @typedef {{
 *   apiBaseUrl: string,
 *   connectionStrategy: string,
 *   demoMode: boolean,
 *   capabilitiesResource: !RemoteData,
 *   stubsResource: !RemoteData,
 *   journalResource: !RemoteData,
 *   scenariosResource: !RemoteData,
 *   modal: !ModalState,
 *   selectedStubId: ?string,
 *   statusFilter: string,
 *   journalVerdictFilter: string,
 *   journalProtocolFilter: string,
 *   journalSince: ?string,
 *   journalUntil: ?string,
 *   expandedRequestId: ?string,
 *   journalLimit: number,
 *   contextStubId: ?string,
 *   testerHistory: !Array<!Object>,
 *   testerHistoryCollapsed: boolean,
 *   testerProtocol: string,
 *   testerHistoryProtocolFilter: string,
 *   testerViewMode: string,
 *   lastRawResponseBody: string,
 *   lastResponseHeaders: !Array<string>,
 *   activeTab: string,
 *   isSyncingRoute: boolean,
 *   queuesDestinations: !Array<!Object>,
 *   queuesSelectedDestinationId: ?string,
 *   queuesProtocolFilter: string,
 *   queuesChannelSearchQuery: string,
 *   queuesMessages: !Array<!Object>,
 *   queuesSearchQuery: string,
 *   queuesSelectedMessageId: ?string,
 *   queuesAutoPoll: boolean,
 *   queuesBrokerConnections: !Array<!Object>
 * }}
 */
export let AppState;

/**
 * Tagged union of MVU state transition messages accepted by reduceAppState.
 *
 * @typedef {{
 *   type: string,
 *   apiBaseUrl: (string|undefined),
 *   connectionStrategy: (string|undefined),
 *   enabled: (boolean|undefined),
 *   capabilities: (!CapabilitiesMap|undefined),
 *   versionInfo: (?Object|undefined),
 *   error: (*|undefined),
 *   mappings: (!Array<!Object>|undefined),
 *   requests: (!Array<!Object>|undefined),
 *   meta: (?Object|undefined),
 *   serverFiltered: (boolean|undefined),
 *   scenarios: (!Array<!Object>|undefined),
 *   modal: (!ModalState|undefined),
 *   ifKind: (string|undefined),
 *   stubId: (?string|undefined),
 *   filter: (string|undefined),
 *   reqId: (?string|undefined),
 *   verdict: (string|undefined),
 *   protocol: (string|undefined),
 *   since: (?string|undefined),
 *   until: (?string|undefined),
 *   limit: (number|undefined),
 *   mode: (string|undefined),
 *   collapsed: (boolean|undefined),
 *   items: (!Array<!Object>|undefined),
 *   item: (!Object|undefined),
 *   maxItems: (number|undefined),
 *   body: (string|undefined),
 *   headers: (!Array<string>|undefined),
 *   clearSelection: (boolean|undefined),
 *   tabId: (string|undefined),
 *   syncing: (boolean|undefined),
 *   destinations: (!Array<!Object>|undefined),
 *   destinationId: (?string|undefined),
 *   messages: (!Array<!Object>|undefined),
 *   messageId: (?string|undefined),
 *   query: (string|undefined),
 *   connections: (!Array<!Object>|undefined)
 * }}
 */
export let AppMsg;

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
  const isEditable = Boolean(editable);
  return Object.freeze({
    kind: 'document-workspace',
    title: String(title || 'Document Workspace'),
    editable: isEditable,
    mode: (isEditable && mode === 'SECTION_EDITOR') ? 'SECTION_EDITOR' : 'DOCUMENT_VIEWER'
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

// ---------------------------------------------------------------------------
// Pure MVU State Factory & Reducer
// ---------------------------------------------------------------------------

/** @const {!Array<string>} */
const VALID_STATUS_FILTERS = ['all', 'active', 'disabled'];

/** @const {!Array<string>} */
const VALID_JOURNAL_VERDICTS = ['all', 'proxied', 'stub', 'unmatched'];

/** @const {!Array<string>} */
const VALID_PROTOCOLS = ['all', 'http', 'kafka', 'amqp', 'casual'];

/** @const {!Array<string>} */
const VALID_TESTER_PROTOCOLS = ['http', 'kafka', 'amqp', 'casual'];

/** @const {!Array<string>} */
const VALID_TESTER_VIEW_MODES = ['highlighted', 'raw', 'hex'];

/**
 * Creates a fresh, canonical initial AppState snapshot.
 *
 * @param {string=} apiBaseUrl
 * @param {string=} connectionStrategy
 * @returns {!AppState}
 */
export function createInitialAppState(apiBaseUrl = '', connectionStrategy = 'proxy') {
  return {
    apiBaseUrl: String(apiBaseUrl || '').trim().replace(/\/+$/, ''),
    connectionStrategy: connectionStrategy === 'direct' ? 'direct' : 'proxy',
    demoMode: false,

    capabilitiesResource: notAsked(),
    stubsResource: notAsked(),
    journalResource: notAsked(),
    scenariosResource: notAsked(),

    modal: modalClosed(),

    selectedStubId: null,
    statusFilter: 'all',

    journalVerdictFilter: 'all',
    journalProtocolFilter: 'all',
    journalSince: null,
    journalUntil: null,
    expandedRequestId: null,
    journalLimit: 100,

    contextStubId: null,
    testerHistory: [],
    testerHistoryCollapsed: false,
    testerProtocol: 'http',
    testerHistoryProtocolFilter: 'all',
    testerViewMode: 'highlighted',
    lastRawResponseBody: '',
    lastResponseHeaders: [],

    activeTab: 'tab-stub-detail',
    isSyncingRoute: false,

    queuesDestinations: [],
    queuesSelectedDestinationId: null,
    queuesProtocolFilter: 'all',
    queuesChannelSearchQuery: '',
    queuesMessages: [],
    queuesSearchQuery: '',
    queuesSelectedMessageId: null,
    queuesAutoPoll: false,
    queuesBrokerConnections: []
  };
}

/**
 * Shallow-clones currentState with the given partial patch without mutating currentState.
 *
 * @param {!AppState} currentState
 * @param {!Object} patch
 * @returns {!AppState}
 */
function withPatch(currentState, patch) {
  return /** @type {!AppState} */ (Object.assign({}, currentState, patch));
}

/**
 * Pure MVU state reducer: (AppState, AppMsg) -> AppState.
 * Enforces domain invariants and returns a new state object without mutating the input.
 *
 * @param {!AppState} currentState
 * @param {?AppMsg|undefined} msg
 * @returns {!AppState}
 */
export function reduceAppState(currentState, msg) {
  if (!msg || typeof msg.type !== 'string') {
    return currentState;
  }

  switch (msg.type) {
    // --- Connection & Mode ---
    case 'SET_TARGET_CONFIG': {
      const cleanUrl = String(msg.apiBaseUrl || '').trim().replace(/\/+$/, '');
      const strategy = msg.connectionStrategy === 'direct' ? 'direct' : 'proxy';
      return withPatch(currentState, {
        apiBaseUrl: cleanUrl,
        connectionStrategy: strategy
      });
    }
    case 'SET_DEMO_MODE':
      return withPatch(currentState, { demoMode: Boolean(msg.enabled) });

    // --- RemoteData Resources ---
    case 'CAPABILITIES_RESET':
      return withPatch(currentState, { capabilitiesResource: notAsked() });
    case 'CAPABILITIES_LOADING':
      return withPatch(currentState, { capabilitiesResource: loading() });
    case 'CAPABILITIES_LOADED':
      return withPatch(currentState, {
        capabilitiesResource: success({
          capabilities: msg.capabilities || DEFAULT_CAPABILITIES,
          versionInfo: msg.versionInfo || null
        })
      });
    case 'CAPABILITIES_FAILED':
      return withPatch(currentState, { capabilitiesResource: failure(msg.error) });

    case 'STUBS_LOADING':
      return withPatch(currentState, { stubsResource: loading() });
    case 'STUBS_LOADED':
      return withPatch(currentState, {
        stubsResource: success(Array.isArray(msg.mappings) ? msg.mappings : [])
      });
    case 'STUBS_FAILED':
      return withPatch(currentState, { stubsResource: failure(msg.error) });

    case 'JOURNAL_LOADING':
      return withPatch(currentState, { journalResource: loading() });
    case 'JOURNAL_LOADED':
      return withPatch(currentState, {
        journalResource: success({
          requests: Array.isArray(msg.requests) ? msg.requests : [],
          meta: msg.meta || null,
          serverFiltered: Boolean(msg.serverFiltered)
        })
      });
    case 'JOURNAL_FAILED':
      return withPatch(currentState, { journalResource: failure(msg.error) });

    case 'SCENARIOS_LOADING':
      return withPatch(currentState, { scenariosResource: loading() });
    case 'SCENARIOS_LOADED':
      return withPatch(currentState, {
        scenariosResource: success(Array.isArray(msg.scenarios) ? msg.scenarios : [])
      });
    case 'SCENARIOS_FAILED':
      return withPatch(currentState, { scenariosResource: failure(msg.error) });

    // --- Modal Statechart ---
    case 'SET_MODAL':
      return withPatch(currentState, {
        modal: msg.modal ? msg.modal : modalClosed()
      });
    case 'CLOSE_MODAL':
      if (msg.ifKind !== undefined && !isModalOpen(currentState.modal, msg.ifKind)) {
        return currentState;
      }
      return withPatch(currentState, { modal: modalClosed() });

    // --- Stubs ---
    case 'SELECT_STUB':
      return withPatch(currentState, {
        selectedStubId: msg.stubId ? String(msg.stubId) : null
      });
    case 'SET_STUB_STATUS_FILTER': {
      const f = typeof msg.filter === 'string' && VALID_STATUS_FILTERS.includes(msg.filter)
        ? msg.filter
        : 'all';
      return withPatch(currentState, { statusFilter: f });
    }

    // --- Journal ---
    case 'SET_EXPANDED_REQUEST':
      return withPatch(currentState, {
        expandedRequestId: msg.reqId ? String(msg.reqId) : null
      });
    case 'TOGGLE_EXPANDED_REQUEST': {
      const nextId = (msg.reqId && currentState.expandedRequestId !== msg.reqId)
        ? String(msg.reqId)
        : null;
      return withPatch(currentState, { expandedRequestId: nextId });
    }
    case 'SET_JOURNAL_VERDICT_FILTER': {
      const v = typeof msg.verdict === 'string' && VALID_JOURNAL_VERDICTS.includes(msg.verdict)
        ? msg.verdict
        : 'all';
      return withPatch(currentState, { journalVerdictFilter: v });
    }
    case 'SET_JOURNAL_PROTOCOL_FILTER': {
      const p = typeof msg.protocol === 'string' && VALID_PROTOCOLS.includes(msg.protocol)
        ? msg.protocol
        : 'all';
      return withPatch(currentState, { journalProtocolFilter: p });
    }
    case 'SET_JOURNAL_TIME_RANGE': {
      /** @type {!Object} */
      const patch = {};
      if (msg.since !== undefined) {
        patch['journalSince'] = msg.since ? String(msg.since) : null;
      }
      if (msg.until !== undefined) {
        patch['journalUntil'] = msg.until ? String(msg.until) : null;
      }
      return withPatch(currentState, patch);
    }
    case 'SET_JOURNAL_LIMIT': {
      const raw = typeof msg.limit === 'number' ? msg.limit : 100;
      const normalized = (Number.isFinite(raw) && raw > 0) ? Math.floor(raw) : 100;
      return withPatch(currentState, { journalLimit: normalized });
    }

    // --- Multi-Protocol Tester ---
    case 'SET_TESTER_VIEW_MODE': {
      const m = typeof msg.mode === 'string' && VALID_TESTER_VIEW_MODES.includes(msg.mode)
        ? msg.mode
        : 'highlighted';
      return withPatch(currentState, { testerViewMode: m });
    }
    case 'SET_TESTER_PROTOCOL': {
      const p = typeof msg.protocol === 'string' && VALID_TESTER_PROTOCOLS.includes(msg.protocol)
        ? msg.protocol
        : 'http';
      return withPatch(currentState, { testerProtocol: p });
    }
    case 'SET_TESTER_HISTORY_COLLAPSED':
      return withPatch(currentState, { testerHistoryCollapsed: Boolean(msg.collapsed) });
    case 'SET_TESTER_HISTORY':
      return withPatch(currentState, {
        testerHistory: Array.isArray(msg.items) ? msg.items.slice() : []
      });
    case 'PREPEND_TESTER_HISTORY': {
      if (!msg.item) return currentState;
      const limit = (typeof msg.maxItems === 'number' && msg.maxItems > 0) ? msg.maxItems : 50;
      const next = [msg.item].concat(currentState.testerHistory || []).slice(0, limit);
      return withPatch(currentState, { testerHistory: next });
    }
    case 'CLEAR_TESTER_HISTORY':
      return withPatch(currentState, { testerHistory: [] });
    case 'SET_TESTER_HISTORY_PROTOCOL_FILTER': {
      const p = typeof msg.protocol === 'string' && VALID_PROTOCOLS.includes(msg.protocol)
        ? msg.protocol
        : 'all';
      return withPatch(currentState, { testerHistoryProtocolFilter: p });
    }
    case 'SET_TESTER_RESPONSE': {
      /** @type {!Object} */
      const patch = {};
      if (msg.body !== undefined) {
        patch['lastRawResponseBody'] = msg.body == null ? '' : String(msg.body);
      }
      if (msg.headers !== undefined) {
        patch['lastResponseHeaders'] = Array.isArray(msg.headers) ? msg.headers.slice() : [];
      }
      return withPatch(currentState, patch);
    }
    case 'SET_TESTER_CONTEXT_STUB': {
      /** @type {!Object} */
      const patch = {
        contextStubId: msg.stubId ? String(msg.stubId) : null
      };
      if (msg.clearSelection) {
        patch['selectedStubId'] = null;
      }
      return withPatch(currentState, patch);
    }

    // --- Navigation & Route Sync ---
    case 'SET_ACTIVE_TAB':
      return withPatch(currentState, {
        activeTab: msg.tabId ? String(msg.tabId) : 'tab-stub-detail'
      });
    case 'SET_SYNCING_ROUTE':
      return withPatch(currentState, { isSyncingRoute: Boolean(msg.syncing) });

    // --- Queues & Topics ---
    case 'SET_QUEUES_DESTINATIONS': {
      const dests = Array.isArray(msg.destinations) ? msg.destinations : [];
      let selectedId = currentState.queuesSelectedDestinationId;
      if (dests.length > 0 && !selectedId && dests[0] && dests[0]['id']) {
        selectedId = String(dests[0]['id']);
      }
      return withPatch(currentState, {
        queuesDestinations: dests,
        queuesSelectedDestinationId: selectedId
      });
    }
    case 'SELECT_QUEUES_DESTINATION':
      return withPatch(currentState, {
        queuesSelectedDestinationId: msg.destinationId ? String(msg.destinationId) : null,
        queuesSelectedMessageId: null
      });
    case 'SET_QUEUES_MESSAGES':
      return withPatch(currentState, {
        queuesMessages: Array.isArray(msg.messages) ? msg.messages : []
      });
    case 'TOGGLE_QUEUES_SELECTED_MESSAGE': {
      const nextMsgId = (msg.messageId && currentState.queuesSelectedMessageId !== msg.messageId)
        ? String(msg.messageId)
        : null;
      return withPatch(currentState, { queuesSelectedMessageId: nextMsgId });
    }
    case 'SET_QUEUES_CHANNEL_SEARCH':
      return withPatch(currentState, { queuesChannelSearchQuery: String(msg.query || '') });
    case 'SET_QUEUES_PROTOCOL_FILTER':
      return withPatch(currentState, {
        queuesProtocolFilter: msg.protocol ? String(msg.protocol) : 'all'
      });
    case 'SET_QUEUES_SEARCH_QUERY':
      return withPatch(currentState, { queuesSearchQuery: String(msg.query || '') });
    case 'TOGGLE_QUEUES_AUTO_POLL':
      return withPatch(currentState, { queuesAutoPoll: !currentState.queuesAutoPoll });
    case 'SET_QUEUES_BROKER_CONNECTIONS':
      return withPatch(currentState, {
        queuesBrokerConnections: Array.isArray(msg.connections) ? msg.connections : []
      });

    default:
      return currentState;
  }
}
