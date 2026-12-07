/**
 * Central UI reactive state store (essential state only).
 * Derived views (targetConfig, capabilities, versionInfo, scenarios, journalMeta, contextStub)
 * are computed by pure selectors in modules/core/app-state.js.
 */
import { requestJournal } from './request-journal.js';
import { stubCatalog, setCatalogOriginResolver } from './stub-catalog.js';
import {
  notAsked,
  modalClosed,
  parseTargetUrl,
  resolveTargetFromParams,
  resolveStrategyFromParams,
  computeWireMockUri,
  getTargetConfig,
  getJournalMeta,
  isJournalServerFiltered
} from './core/app-state.js';

export { parseTargetUrl };

export const uiActions = {
  selectStub: null,
  renderStubList: null,
  renderJournal: null,
  loadData: null,
  loadJournal: null,
  setTesterRequestPayload: null,
  renderLocalHeaderChips: null
};

export function registerUiActions(partial) {
  if (partial && typeof partial === 'object') {
    Object.assign(uiActions, partial);
  }
}

export function getInitialTargetUrl() {
  if (typeof window === 'undefined') return '';
  return resolveTargetFromParams(window.location.search || '', window.location.hash || '');
}

export function getInitialConnectionStrategy() {
  if (typeof window === 'undefined') return 'proxy';
  return resolveStrategyFromParams(window.location.search || '', window.location.hash || '');
}

export function setTargetUrlInLocation(newTarget, strategy = 'proxy') {
  if (typeof window === 'undefined') return;
  const clean = (newTarget || '').trim().replace(/\/+$/, '');
  state.apiBaseUrl = clean;
  state.connectionStrategy = strategy === 'direct' ? 'direct' : 'proxy';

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

export function getWireMockUri() {
  const origin = (typeof window !== 'undefined' && window.location) ? window.location.origin : '';
  const pathname = (typeof window !== 'undefined' && window.location) ? window.location.pathname : '';
  return computeWireMockUri(getTargetConfig(state), origin, pathname, state.apiBaseUrl);
}

const initialTarget = getInitialTargetUrl();
const initialStrategy = getInitialConnectionStrategy();

export const state = {
  // Connection & mode (essential; targetConfig is derived via getTargetConfig(state))
  apiBaseUrl: initialTarget,
  connectionStrategy: initialStrategy,
  demoMode: false,

  // RemoteData resources (capabilities, stubs, journal, scenarios)
  capabilitiesResource: notAsked(),
  stubsResource: notAsked(),
  journalResource: notAsked(),
  scenariosResource: notAsked(),

  // Explicit ModalState tagged union
  modal: modalClosed(),

  // Stubs catalog delegates & filters
  get currentStubs() {
    return stubCatalog.getAll();
  },
  set currentStubs(val) {
    stubCatalog.setMappings(val);
  },
  get selectedStubId() {
    return stubCatalog.getSelectedStubId();
  },
  set selectedStubId(val) {
    stubCatalog.setSelectedStubId(val);
  },
  statusFilter: 'all',   // 'all' | 'active' | 'disabled'
  get selectedStubIds() {
    return stubCatalog.selectedIds;
  },
  set selectedStubIds(val) {
    stubCatalog.replaceSelectedIds(val);
  },

  // Request journal delegates & filters
  get currentRequests() {
    return requestJournal.getRequests();
  },
  set currentRequests(val) {
    requestJournal.setRequests(val, getJournalMeta(state), isJournalServerFiltered(state));
  },
  journalVerdictFilter: 'all',  // 'all' | 'proxied' | 'stub' | 'unmatched'
  journalProtocolFilter: 'all', // 'all' | 'http' | 'kafka' | 'amqp' | 'casual'
  journalSince: null,
  journalUntil: null,
  expandedRequestId: null,
  journalLimit: 100,

  // Multi-protocol tester state
  contextStubId: null,
  testerHistory: [],
  testerHistoryCollapsed: false,
  testerProtocol: 'http',
  testerHistoryProtocolFilter: 'all',
  testerViewMode: 'highlighted',
  lastRawResponseBody: '',
  lastResponseHeaders: '',

  // Navigation & route sync
  activeTab: 'tab-stub-detail',
  isSyncingRoute: false,

  // Queues & topics workspace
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

setCatalogOriginResolver(getWireMockUri);
