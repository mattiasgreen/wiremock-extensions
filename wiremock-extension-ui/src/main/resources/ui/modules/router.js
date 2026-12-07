/**
 * URL Hash Router and deep-linking manager.
 * Route contract: #<route>?<queryParams>
 * Supported routes: #stubs, #journal, #tester, #scenarios
 */
import { state, dispatch } from './state.js';
import { elements } from './dom.js';

/** @const {!Object<string, string>} */
export const TAB_ROUTES = {
  'stubs': 'tab-stub-detail',
  'journal': 'tab-journal',
  'tester': 'tab-tester',
  'casual': 'tab-tester',
  'tab-casual': 'tab-tester',
  'scenarios': 'tab-scenarios',
  'netem': 'tab-netem',
  'tab-netem': 'tab-netem',
  'queues': 'tab-queues',
  'tab-queues': 'tab-queues'
};

/** @const {!Object<string, string>} */
export const ROUTE_FOR_TAB = {
  'tab-stub-detail': 'stubs',
  'tab-journal': 'journal',
  'tab-tester': 'tester',
  'tab-scenarios': 'scenarios',
  'tab-netem': 'netem',
  'tab-queues': 'queues'
};

/**
 * @param {string} str
 * @returns {string}
 */
export function toBase64(str) {
  if (!str) return '';
  try {
    return btoa(unescape(encodeURIComponent(str)))
      .replace(/\+/g, '-')
      .replace(/\//g, '_')
      .replace(/=+$/, '');
  } catch (e) {
    return encodeURIComponent(str);
  }
}

/**
 * @param {string} b64
 * @returns {string}
 */
export function fromBase64(b64) {
  if (!b64) return '';
  try {
    let base64 = b64.replace(/-/g, '+').replace(/_/g, '/');
    while (base64.length % 4) base64 += '=';
    return decodeURIComponent(escape(atob(base64)));
  } catch (e) {
    try {
      return decodeURIComponent(b64);
    } catch (_) {
      return b64;
    }
  }
}

/**
 * @returns {{ route: string, params: !URLSearchParams }}
 */
export function parseHash() {
  const raw = (window.location.hash || '').replace(/^#\/?/, '');
  if (!raw) return { route: 'stubs', params: new URLSearchParams() };
  const idx = raw.indexOf('?');
  if (idx === -1) {
    return { route: raw || 'stubs', params: new URLSearchParams() };
  }
  return {
    route: raw.substring(0, idx) || 'stubs',
    params: new URLSearchParams(raw.substring(idx + 1))
  };
}

/**
 * @param {string=} route
 * @param {!Object<string, ?string>=} newParams
 * @param {boolean=} replace
 * @returns {void}
 */
export function setRoute(route, newParams = {}, replace = false) {
  if (state.isSyncingRoute) return;
  const current = parseHash();
  const targetRoute = route !== undefined ? route : current.route;
  const params = new URLSearchParams(current.params);
  for (const [k, v] of Object.entries(newParams)) {
    const key = String(k);
    if (v === null || v === undefined || v === '') {
      params.delete(key);
    } else {
      params.set(key, String(v));
    }
  }
  const q = params.toString();
  const newHash = `#${targetRoute}${q ? '?' + q : ''}`;
  if (window.location.hash !== newHash) {
    if (replace && window.history && window.history.replaceState) {
      window.history.replaceState(null, '', newHash);
    } else {
      window.location.hash = newHash;
    }
  }
}

/**
 * @param {string} tabId
 * @param {boolean=} updateRoute
 * @returns {void}
 */
export function activateTab(tabId, updateRoute = true) {
  dispatch({ type: 'SET_ACTIVE_TAB', tabId });
  const main = document.querySelector('.main-container');
  if (main) {
    main.setAttribute('data-active-tab', tabId);
  }

  elements.tabs.forEach(t => {
    const tId = t.getAttribute('data-tab') || (t.dataset && t.dataset.tab);
    if (tId === tabId) {
      t.classList.add('active');
    } else {
      t.classList.remove('active');
    }
  });
  document.querySelectorAll('.tab-content').forEach(c => {
    if (c.id === tabId) {
      c.classList.add('active');
    } else {
      c.classList.remove('active');
    }
  });
  if (updateRoute) {
    const route = ROUTE_FOR_TAB[tabId] || 'stubs';
    setRoute(route);
  }
}

/** @type {?function(!URLSearchParams): void} */
let onApplyStubsRoute = null;
/** @type {?function(!URLSearchParams): void} */
let onApplyJournalRoute = null;
/** @type {?function(!URLSearchParams, ?string=): void} */
let onApplyTesterRoute = null;
/** @type {?function(!URLSearchParams): void} */
let onApplyNetEmRoute = null;
/** @type {?function(!URLSearchParams): void} */
let onApplyQueuesRoute = null;

/**
 * @param {{
 *   applyStubs: ?function(!URLSearchParams): void,
 *   applyJournal: ?function(!URLSearchParams): void,
 *   applyTester: ?function(!URLSearchParams, ?string=): void,
 *   applyNetEm: ?function(!URLSearchParams): void,
 *   applyQueues: ?function(!URLSearchParams): void
 * }} handlers
 * @returns {void}
 */
export function registerRouteHandlers({ applyStubs, applyJournal, applyTester, applyNetEm, applyQueues }) {
  onApplyStubsRoute = applyStubs;
  onApplyJournalRoute = applyJournal;
  onApplyTesterRoute = applyTester;
  onApplyNetEmRoute = applyNetEm;
  onApplyQueuesRoute = applyQueues;
}

/**
 * @returns {void}
 */
export function applyRouteFromUrl() {
  dispatch({ type: 'SET_SYNCING_ROUTE', syncing: true });
  let normalizeLegacyCasual = false;
  try {
    const { route, params } = parseHash();
    const tabId = TAB_ROUTES[route] || 'tab-stub-detail';
    activateTab(tabId, false);

    if (route === 'stubs' || !route) {
      if (onApplyStubsRoute) onApplyStubsRoute(params);
    } else if (route === 'journal') {
      if (onApplyJournalRoute) onApplyJournalRoute(params);
    } else if (route === 'tester') {
      if (onApplyTesterRoute) onApplyTesterRoute(params);
    } else if (route === 'casual' || route === 'tab-casual') {
      if (onApplyTesterRoute) onApplyTesterRoute(params, 'casual');
      normalizeLegacyCasual = true;
    } else if (route === 'netem') {
      if (onApplyNetEmRoute) onApplyNetEmRoute(params);
    } else if (route === 'queues') {
      if (onApplyQueuesRoute) onApplyQueuesRoute(params);
    }
  } finally {
    dispatch({ type: 'SET_SYNCING_ROUTE', syncing: false });
  }
  if (normalizeLegacyCasual) {
    setRoute('tester', { proto: 'casual' }, true);
  }
}
