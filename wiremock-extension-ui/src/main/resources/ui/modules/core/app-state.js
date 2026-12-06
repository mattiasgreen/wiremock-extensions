/**
 * Pure Functional Core: RemoteData ADT, WireMock target URL/strategy parsing,
 * initial application state factory, and derived UI selectors.
 * Zero DOM, zero browser globals (window/document/fetch/localStorage/Date.now).
 */

/**
 * @typedef {{
 *   kind: string,
 *   data: (*|undefined),
 *   error: (string|undefined)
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
 *   stateful: boolean,
 *   netem: boolean,
 *   metrics: boolean
 * }}
 */
export let CapabilitiesState;

/**
 * @typedef {{
 *   apiBaseUrl: string,
 *   targetConfig: ?TargetConfig,
 *   connectionStrategy: string,
 *   currentStubs: !Array<!Object<string, *>>,
 *   disabledStubs: !Array<!Object<string, *>>,
 *   selectedStubId: ?string,
 *   selectedProject: ?string,
 *   statusFilter: string,
 *   selectedStubIds: !Set<string>,
 *   statefulModels: !Array<!Object<string, *>>,
 *   currentRequests: !Array<!Object<string, *>>,
 *   journalVerdictFilter: string,
 *   journalTimeRange: string,
 *   journalSince: ?string,
 *   journalUntil: ?string,
 *   expandedRequestId: ?string,
 *   journalLimit: number,
 *   allScenarios: !Array<!Object<string, *>>,
 *   testerHistory: !Array<!Object<string, *>>,
 *   testerHistoryCollapsed: boolean,
 *   testerViewMode: string,
 *   lastRawResponseBody: string,
 *   activeInspectorTab: string,
 *   activeTab: string,
 *   isSyncingRoute: boolean,
 *   capabilities: !CapabilitiesState,
 *   capabilitiesDetected: boolean
 * }}
 */
export let AppState;

/**
 * Constructs a RemoteData value in the 'not_asked' state.
 *
 * @return {!RemoteData}
 */
export function notAsked() {
  return { kind: 'not_asked' };
}

/**
 * Constructs a RemoteData value in the 'loading' state.
 *
 * @return {!RemoteData}
 */
export function loading() {
  return { kind: 'loading' };
}

/**
 * Constructs a RemoteData value in the 'failure' state.
 *
 * @param {string} error
 * @return {!RemoteData}
 */
export function failure(error) {
  return { kind: 'failure', error: String(error || '') };
}

/**
 * Constructs a RemoteData value in the 'success' state.
 *
 * @template T
 * @param {T} data
 * @return {!RemoteData}
 */
export function success(data) {
  return { kind: 'success', data };
}

/**
 * Returns true if the RemoteData value is in the 'not_asked' state.
 *
 * @param {?RemoteData=} rd
 * @return {boolean}
 */
export function isNotAsked(rd) {
  return Boolean(rd && rd.kind === 'not_asked');
}

/**
 * Returns true if the RemoteData value is in the 'loading' state.
 *
 * @param {?RemoteData=} rd
 * @return {boolean}
 */
export function isLoading(rd) {
  return Boolean(rd && rd.kind === 'loading');
}

/**
 * Returns true if the RemoteData value is in the 'failure' state.
 *
 * @param {?RemoteData=} rd
 * @return {boolean}
 */
export function isFailure(rd) {
  return Boolean(rd && rd.kind === 'failure');
}

/**
 * Returns true if the RemoteData value is in the 'success' state.
 *
 * @param {?RemoteData=} rd
 * @return {boolean}
 */
export function isSuccess(rd) {
  return Boolean(rd && rd.kind === 'success');
}

/**
 * Parses a raw WireMock target URL into protocol, host, path prefix, and canonical fullUrl.
 *
 * @param {?string=} rawUrl
 * @return {?TargetConfig}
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
    const prefix = parsed.pathname && parsed.pathname !== '/' ? parsed.pathname.replace(/\/+$/, '') : '';
    return {
      proto,
      host,
      prefix,
      fullUrl: `${parsed.protocol}//${parsed.host}${prefix}`
    };
  } catch (e) {
    return null;
  }
}

/**
 * Resolves the WireMock target URL from query string or hash query parameters.
 *
 * @param {string=} search
 * @param {string=} hash
 * @return {string}
 */
export function resolveTargetFromParams(search = '', hash = '') {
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
 * Resolves the connection strategy ('proxy' or 'direct') from query or hash parameters.
 *
 * @param {string=} search
 * @param {string=} hash
 * @return {string}
 */
export function resolveStrategyFromParams(search = '', hash = '') {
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
 * Computes the effective WireMock base URI from target config, browser origin/pathname,
 * and optional raw apiBaseUrl fallback.
 *
 * @param {?TargetConfig=} targetConfig
 * @param {string=} origin
 * @param {string=} pathname
 * @param {string=} apiBaseUrl
 * @return {string}
 */
export function computeWireMockUri(targetConfig = null, origin = '', pathname = '', apiBaseUrl = '') {
  if (targetConfig && targetConfig.fullUrl) {
    return targetConfig.fullUrl;
  }
  if (apiBaseUrl) {
    return apiBaseUrl.replace(/\/+$/, '');
  }
  const safeOrigin = origin && origin !== 'null' ? origin : '';
  const safePathname = pathname || '';
  const idx = safePathname.indexOf('/__admin/ui');
  const prefix = idx > 0 ? safePathname.substring(0, idx) : '';
  const combined = (safeOrigin + prefix).replace(/\/+$/, '');
  if (combined) {
    return combined;
  }
  return 'http://localhost:8080';
}

/**
 * Creates a fresh initial application state object.
 *
 * @param {string=} apiBaseUrl
 * @param {string=} connectionStrategy
 * @return {!AppState}
 */
export function createInitialAppState(apiBaseUrl = '', connectionStrategy = 'proxy') {
  const cleanTarget = (apiBaseUrl || '').trim().replace(/\/+$/, '');
  const strategy = connectionStrategy === 'direct' ? 'direct' : 'proxy';
  return {
    apiBaseUrl: cleanTarget,
    targetConfig: parseTargetUrl(cleanTarget),
    connectionStrategy: strategy,
    currentStubs: [],
    disabledStubs: [],
    selectedStubId: null,
    selectedProject: null,
    statusFilter: 'all',
    selectedStubIds: new Set(),
    statefulModels: [],
    currentRequests: [],
    journalVerdictFilter: 'all',
    journalTimeRange: 'all',
    journalSince: null,
    journalUntil: null,
    expandedRequestId: null,
    journalLimit: 100,
    allScenarios: [],
    testerHistory: [],
    testerHistoryCollapsed: false,
    testerViewMode: 'highlighted',
    lastRawResponseBody: '',
    activeInspectorTab: 'response',
    activeTab: 'tab-stub-detail',
    isSyncingRoute: false,
    capabilities: {
      core: true,
      lifecycle: true,
      stateful: true,
      netem: true,
      metrics: true
    },
    capabilitiesDetected: false
  };
}

/**
 * Returns true when the UI is configured to point at an explicit remote WireMock target.
 *
 * @param {?AppState=} appState
 * @return {boolean}
 */
export function isRemoteTarget(appState) {
  return Boolean(appState && appState.targetConfig && appState.targetConfig.fullUrl);
}

/**
 * Returns true when at least one stub is selected for bulk actions.
 *
 * @param {?AppState=} appState
 * @return {boolean}
 */
export function hasActiveStubSelection(appState) {
  return Boolean(appState && appState.selectedStubIds && appState.selectedStubIds.size > 0);
}

/**
 * Returns the combined count of active and disabled stubs in state.
 *
 * @param {?AppState=} appState
 * @return {number}
 */
export function getTotalStubCount(appState) {
  if (!appState) return 0;
  const activeCount = Array.isArray(appState.currentStubs) ? appState.currentStubs.length : 0;
  const disabledCount = Array.isArray(appState.disabledStubs) ? appState.disabledStubs.length : 0;
  return activeCount + disabledCount;
}
