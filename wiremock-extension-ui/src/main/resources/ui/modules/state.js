/**
 * @fileoverview Central UI reactive state store (essential state only).
 * All state transitions flow through dispatch(msg) -> pure reduceAppState(state, msg)
 * in modules/core/app-state.js.
 * Derived views (targetConfig, capabilities, versionInfo, scenarios, journalMeta, contextStub)
 * are computed by pure selectors in modules/core/app-state.js.
 */
import { requestJournal } from './request-journal.js';
import { stubCatalog, setCatalogOriginResolver } from './stub-catalog.js';
import {
  AppMsg,
  AppState,
  createInitialAppState,
  reduceAppState,
  parseTargetUrl,
  resolveTargetFromParams,
  resolveStrategyFromParams,
  computeWireMockUri,
  getTargetConfig,
  getJournalMeta,
  isJournalServerFiltered
} from './core/app-state.js';

export { parseTargetUrl };

/**
 * @typedef {{
 *   selectStub: ?function(!Object, boolean=): void,
 *   renderStubList: ?function(): void,
 *   renderJournal: ?function(boolean=): void,
 *   loadData: ?function(): !Promise<void>,
 *   loadJournal: ?function(): !Promise<void>,
 *   setTesterRequestPayload: ?function(string): void,
 *   renderLocalHeaderChips: ?function(): void
 * }}
 */
export let UiActionsRegistry;

/** @const {!UiActionsRegistry} */
export const uiActions = {
  selectStub: null,
  renderStubList: null,
  renderJournal: null,
  loadData: null,
  loadJournal: null,
  setTesterRequestPayload: null,
  renderLocalHeaderChips: null
};

/**
 * Registers cross-module UI action callbacks to break circular imports.
 *
 * @param {!Object} partial
 * @returns {void}
 */
export function registerUiActions(partial) {
  if (partial && typeof partial === 'object') {
    Object.assign(uiActions, partial);
  }
}

/**
 * @returns {string}
 */
export function getInitialTargetUrl() {
  if (typeof window === 'undefined') return '';
  return resolveTargetFromParams(window.location.search || '', window.location.hash || '');
}

/**
 * @returns {string}
 */
export function getInitialConnectionStrategy() {
  if (typeof window === 'undefined') return 'proxy';
  return resolveStrategyFromParams(window.location.search || '', window.location.hash || '');
}

/**
 * Updates target WireMock URL and connection strategy in state and browser location.
 *
 * @param {string} newTarget
 * @param {string=} strategy
 * @returns {void}
 */
export function setTargetUrlInLocation(newTarget, strategy = 'proxy') {
  if (typeof window === 'undefined') return;
  const clean = (newTarget || '').trim().replace(/\/+$/, '');
  const normalizedStrategy = strategy === 'direct' ? 'direct' : 'proxy';
  dispatch({
    type: 'SET_TARGET_CONFIG',
    apiBaseUrl: clean,
    connectionStrategy: normalizedStrategy
  });

  const url = new URL(window.location.href);
  if (clean) {
    url.searchParams.set('wiremock', clean);
    if (state.connectionStrategy === 'direct') {
      url.searchParams.set('strategy', 'direct');
    } else {
      url.searchParams.delete('strategy');
    }
  } else {
    url.searchParams.delete('wiremock');
    url.searchParams.delete('target');
    url.searchParams.delete('strategy');
  }
  if (url.hash && url.hash.includes('?')) {
    const parts = url.hash.split('?');
    const hashParams = new URLSearchParams(parts[1]);
    hashParams.delete('wiremock');
    hashParams.delete('target');
    hashParams.delete('strategy');
    const newHashQ = hashParams.toString();
    url.hash = parts[0] + (newHashQ ? '?' + newHashQ : '');
  }

  if (window.history && window.history.replaceState) {
    window.history.replaceState(null, '', url.pathname + url.search + url.hash);
  } else {
    window.location.search = url.search;
  }
}

/**
 * Computes the effective WireMock base URI for the active target configuration.
 *
 * @returns {string}
 */
export function getWireMockUri() {
  const origin = (typeof window !== 'undefined' && window.location) ? window.location.origin : '';
  const pathname = (typeof window !== 'undefined' && window.location) ? window.location.pathname : '';
  return computeWireMockUri(getTargetConfig(state), origin, pathname, state.apiBaseUrl);
}

const initialTarget = getInitialTargetUrl();
const initialStrategy = getInitialConnectionStrategy();

/** @type {!AppState} */
const backingState = createInitialAppState(initialTarget, initialStrategy);

export const state = {
  // Connection & mode (essential; targetConfig is derived via getTargetConfig(state))
  apiBaseUrl: backingState.apiBaseUrl,
  connectionStrategy: backingState.connectionStrategy,
  demoMode: backingState.demoMode,

  // RemoteData resources (capabilities, stubs, journal, scenarios)
  capabilitiesResource: backingState.capabilitiesResource,
  stubsResource: backingState.stubsResource,
  journalResource: backingState.journalResource,
  scenariosResource: backingState.scenariosResource,

  // Explicit ModalState tagged union
  modal: backingState.modal,

  // Stubs catalog delegates & filters
  /** @returns {!Array<!Object>} */
  get currentStubs() {
    return stubCatalog.getAll();
  },
  /** @param {!Array<!Object>} val */
  set currentStubs(val) {
    stubCatalog.setMappings(val);
  },
  /** @returns {?string} */
  get selectedStubId() {
    return stubCatalog.getSelectedStubId();
  },
  /** @param {?string} val */
  set selectedStubId(val) {
    stubCatalog.setSelectedStubId(val);
  },
  statusFilter: backingState.statusFilter,
  /** @returns {!Set<string>} */
  get selectedStubIds() {
    return stubCatalog.selectedIds;
  },
  /** @param {!Iterable<string>} val */
  set selectedStubIds(val) {
    stubCatalog.replaceSelectedIds(val);
  },

  // Request journal delegates & filters
  /** @returns {!Array<!Object>} */
  get currentRequests() {
    return requestJournal.getRequests();
  },
  /** @param {!Array<!Object>} val */
  set currentRequests(val) {
    requestJournal.setRequests(val, getJournalMeta(state), isJournalServerFiltered(state));
  },
  journalVerdictFilter: backingState.journalVerdictFilter,
  journalProtocolFilter: backingState.journalProtocolFilter,
  journalSince: backingState.journalSince,
  journalUntil: backingState.journalUntil,
  expandedRequestId: backingState.expandedRequestId,
  journalLimit: backingState.journalLimit,

  // Multi-protocol tester state
  contextStubId: backingState.contextStubId,
  testerHistory: backingState.testerHistory,
  testerHistoryCollapsed: backingState.testerHistoryCollapsed,
  testerProtocol: backingState.testerProtocol,
  testerHistoryProtocolFilter: backingState.testerHistoryProtocolFilter,
  testerViewMode: backingState.testerViewMode,
  lastRawResponseBody: backingState.lastRawResponseBody,
  lastResponseHeaders: backingState.lastResponseHeaders,

  // Navigation & route sync
  activeTab: backingState.activeTab,
  isSyncingRoute: backingState.isSyncingRoute,

  // Queues & topics workspace
  queuesDestinations: backingState.queuesDestinations,
  queuesSelectedDestinationId: backingState.queuesSelectedDestinationId,
  queuesProtocolFilter: backingState.queuesProtocolFilter,
  queuesChannelSearchQuery: backingState.queuesChannelSearchQuery,
  queuesMessages: backingState.queuesMessages,
  queuesSearchQuery: backingState.queuesSearchQuery,
  queuesSelectedMessageId: backingState.queuesSelectedMessageId,
  queuesAutoPoll: backingState.queuesAutoPoll,
  queuesBrokerConnections: backingState.queuesBrokerConnections
};

/** @const {!Array<string>} */
const REDUCED_STATE_KEYS = [
  'apiBaseUrl',
  'connectionStrategy',
  'demoMode',
  'capabilitiesResource',
  'stubsResource',
  'journalResource',
  'scenariosResource',
  'modal',
  'statusFilter',
  'journalVerdictFilter',
  'journalProtocolFilter',
  'journalSince',
  'journalUntil',
  'expandedRequestId',
  'journalLimit',
  'contextStubId',
  'testerHistory',
  'testerHistoryCollapsed',
  'testerProtocol',
  'testerHistoryProtocolFilter',
  'testerViewMode',
  'lastRawResponseBody',
  'lastResponseHeaders',
  'activeTab',
  'isSyncingRoute',
  'queuesDestinations',
  'queuesSelectedDestinationId',
  'queuesProtocolFilter',
  'queuesChannelSearchQuery',
  'queuesMessages',
  'queuesSearchQuery',
  'queuesSelectedMessageId',
  'queuesAutoPoll',
  'queuesBrokerConnections'
];

/**
 * Captures a pure AppState snapshot from the live store.
 *
 * @returns {!AppState}
 */
export function getStateSnapshot() {
  /** @type {!Object} */
  const snap = { selectedStubId: stubCatalog.getSelectedStubId() };
  for (let i = 0; i < REDUCED_STATE_KEYS.length; i++) {
    const k = REDUCED_STATE_KEYS[i];
    snap[k] = state[k];
  }
  return /** @type {!AppState} */ (snap);
}

/**
 * Dispatches a typed AppMsg through the pure reduceAppState reducer
 * and commits changed fields to the live store.
 *
 * @param {!AppMsg} msg
 * @returns {!AppState}
 */
export function dispatch(msg) {
  const prev = getStateSnapshot();
  const next = reduceAppState(prev, msg);

  if (msg && msg.type === 'STUBS_LOADED' && Array.isArray(msg.mappings)) {
    stubCatalog.setMappings(msg.mappings);
  }

  if (next !== prev) {
    if (next.selectedStubId !== prev.selectedStubId) {
      stubCatalog.setSelectedStubId(next.selectedStubId);
    }
    for (let i = 0; i < REDUCED_STATE_KEYS.length; i++) {
      const k = REDUCED_STATE_KEYS[i];
      if (next[k] !== prev[k]) {
        state[k] = next[k];
      }
    }
  }
  return next;
}

setCatalogOriginResolver(getWireMockUri);
