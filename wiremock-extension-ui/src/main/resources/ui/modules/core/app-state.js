/**
 * Pure Functional Core: RemoteData ADT, ModalState tagged union, WireMock target URL/strategy
 * parsing, essential application state factory, and derived UI selectors.
 * Zero DOM, zero browser globals (window/document/fetch/localStorage/Date.now).
 */

import { normalizeStatefulModelsToStubs } from './stub-helpers.js';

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
 *   active: !Array<!Object<string, *>>,
 *   disabled: !Array<!Object<string, *>>,
 *   statefulModels: !Array<!Object<string, *>>
 * }}
 */
export let StubsPayload;

/**
 * @typedef {{
 *   requests: !Array<!Object<string, *>>,
 *   meta: ?Object<string, *>,
 *   serverFiltered: boolean
 * }}
 */
export let JournalPayload;

/**
 * @typedef {{
 *   kind: string,
 *   editingStubId: (?string|undefined),
 *   draftStub: (?Object<string, *>|undefined),
 *   isClone: (boolean|undefined),
 *   activeTab: (string|undefined)
 * }}
 */
export let ModalState;

/**
 * @typedef {{
 *   apiBaseUrl: string,
 *   connectionStrategy: string,
 *   stubsResource: !RemoteData,
 *   selectedStubId: ?string,
 *   contextStubId: ?string,
 *   selectedProject: ?string,
 *   statusFilter: string,
 *   selectedStubIds: !Set<string>,
 *   journalResource: !RemoteData,
 *   journalVerdictFilter: string,
 *   journalTimeRange: string,
 *   journalSince: ?string,
 *   journalUntil: ?string,
 *   expandedRequestId: ?string,
 *   journalLimit: number,
 *   scenariosResource: !RemoteData,
 *   testerHistory: !Array<!Object<string, *>>,
 *   testerHistoryCollapsed: boolean,
 *   testerViewMode: string,
 *   lastRawResponseBody: string,
 *   activeInspectorTab: string,
 *   activeTab: string,
 *   isSyncingRoute: boolean,
 *   capabilitiesResource: !RemoteData,
 *   modal: !ModalState
 * }}
 */
export let AppState;

/** @type {!CapabilitiesState} */
export const DEFAULT_CAPABILITIES = Object.freeze({
  core: true,
  lifecycle: true,
  stateful: true,
  netem: true,
  metrics: true
});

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
 * Constructs the closed modal state.
 *
 * @return {!ModalState}
 */
export function closedModal() {
  return { kind: 'closed' };
}

/**
 * Constructs the stub editor modal state.
 *
 * @param {?string=} editingStubId
 * @param {boolean=} isClone
 * @param {?Object<string, *>=} draftStub
 * @return {!ModalState}
 */
export function stubEditorModal(editingStubId = null, isClone = false, draftStub = null) {
  return {
    kind: 'stub-editor',
    editingStubId: editingStubId || null,
    isClone: Boolean(isClone),
    draftStub: draftStub || null
  };
}

/**
 * Constructs the unified import / OpenAPI modal state.
 *
 * @param {string=} activeTab
 * @return {!ModalState}
 */
export function importModal(activeTab = 'openapi') {
  return {
    kind: 'import',
    activeTab: activeTab === 'bundle' ? 'bundle' : 'openapi'
  };
}

/**
 * Constructs the dynamic stateful model modal state.
 *
 * @return {!ModalState}
 */
export function dynamicStubModal() {
  return { kind: 'dynamic-stub' };
}

/**
 * Constructs the target host configuration modal state.
 *
 * @return {!ModalState}
 */
export function targetHostModal() {
  return { kind: 'target-host' };
}

/**
 * Constructs the TCP NetEm add-toxic modal state.
 *
 * @return {!ModalState}
 */
export function netemToxicModal() {
  return { kind: 'netem-toxic' };
}

/**
 * Purely updates one or more slices of the stubs RemoteData payload, preserving existing slices.
 *
 * @param {?RemoteData} stubsResource
 * @param {{
 *   active: (!Array<!Object<string, *>>|undefined),
 *   disabled: (!Array<!Object<string, *>>|undefined),
 *   statefulModels: (!Array<!Object<string, *>>|undefined)
 * }} patch
 * @return {!RemoteData}
 */
export function withStubsSlice(stubsResource, patch) {
  const prev = /** @type {?StubsPayload} */ (isSuccess(stubsResource) ? stubsResource.data : null);
  /** @type {!StubsPayload} */
  const next = {
    active: patch.active !== undefined ? patch.active : (prev && Array.isArray(prev.active) ? prev.active : []),
    disabled: patch.disabled !== undefined ? patch.disabled : (prev && Array.isArray(prev.disabled) ? prev.disabled : []),
    statefulModels: patch.statefulModels !== undefined
      ? patch.statefulModels
      : (prev && Array.isArray(prev.statefulModels) ? prev.statefulModels : [])
  };
  return success(next);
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
 * Creates a fresh initial application state object containing only essential state.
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
    connectionStrategy: strategy,
    stubsResource: notAsked(),
    selectedStubId: null,
    contextStubId: null,
    selectedProject: null,
    statusFilter: 'all',
    selectedStubIds: new Set(),
    journalResource: notAsked(),
    journalVerdictFilter: 'all',
    journalTimeRange: 'all',
    journalSince: null,
    journalUntil: null,
    expandedRequestId: null,
    journalLimit: 100,
    scenariosResource: notAsked(),
    testerHistory: [],
    testerHistoryCollapsed: false,
    testerViewMode: 'highlighted',
    lastRawResponseBody: '',
    activeInspectorTab: 'response',
    activeTab: 'tab-stub-detail',
    isSyncingRoute: false,
    capabilitiesResource: notAsked(),
    modal: closedModal()
  };
}

/**
 * Derives the parsed TargetConfig from essential apiBaseUrl state.
 *
 * @param {?AppState=} appState
 * @return {?TargetConfig}
 */
export function getTargetConfig(appState) {
  if (!appState || !appState.apiBaseUrl) return null;
  return parseTargetUrl(appState.apiBaseUrl);
}

/**
 * Returns true when the UI is configured to point at an explicit remote WireMock target.
 *
 * @param {?AppState=} appState
 * @return {boolean}
 */
export function isRemoteTarget(appState) {
  const cfg = getTargetConfig(appState);
  return Boolean(cfg && cfg.fullUrl);
}

/**
 * Returns the active WireMock stub mappings from stubsResource (empty array if not loaded).
 *
 * @param {?AppState=} appState
 * @return {!Array<!Object<string, *>>}
 */
export function getActiveStubs(appState) {
  if (!appState || !isSuccess(appState.stubsResource)) return [];
  const data = /** @type {?StubsPayload} */ (appState.stubsResource.data);
  return data && Array.isArray(data.active) ? data.active : [];
}

/**
 * Returns the disabled WireMock stub mappings from stubsResource (empty array if not loaded).
 *
 * @param {?AppState=} appState
 * @return {!Array<!Object<string, *>>}
 */
export function getDisabledStubs(appState) {
  if (!appState || !isSuccess(appState.stubsResource)) return [];
  const data = /** @type {?StubsPayload} */ (appState.stubsResource.data);
  return data && Array.isArray(data.disabled) ? data.disabled : [];
}

/**
 * Returns the stateful simulation models from stubsResource (empty array if not loaded).
 *
 * @param {?AppState=} appState
 * @return {!Array<!Object<string, *>>}
 */
export function getStatefulModels(appState) {
  if (!appState || !isSuccess(appState.stubsResource)) return [];
  const data = /** @type {?StubsPayload} */ (appState.stubsResource.data);
  return data && Array.isArray(data.statefulModels) ? data.statefulModels : [];
}

/**
 * Returns combined active and disabled static stubs.
 *
 * @param {?AppState=} appState
 * @return {!Array<!Object<string, *>>}
 */
export function getStaticStubs(appState) {
  return [...getActiveStubs(appState), ...getDisabledStubs(appState)];
}

/**
 * Returns all stubs: active, disabled, and normalized dynamic stateful rules.
 *
 * @param {?AppState=} appState
 * @return {!Array<!Object<string, *>>}
 */
export function getAllStubs(appState) {
  return [
    ...getActiveStubs(appState),
    ...getDisabledStubs(appState),
    ...normalizeStatefulModelsToStubs(getStatefulModels(appState))
  ];
}

/**
 * Returns true if the given stub ID belongs to the disabled stub list.
 *
 * @param {?AppState=} appState
 * @param {?string=} stubId
 * @return {boolean}
 */
export function isStubDisabled(appState, stubId) {
  if (!stubId) return false;
  return getDisabledStubs(appState).some(d => d.id === stubId);
}

/**
 * Finds a stub by ID across active, disabled, and dynamic stubs.
 *
 * @param {?AppState=} appState
 * @param {?string=} stubId
 * @return {?Object<string, *>}
 */
export function findStubById(appState, stubId) {
  if (!stubId) return null;
  return getAllStubs(appState).find(s => s.id === stubId) || null;
}

/**
 * Finds a static (active or disabled) stub by ID.
 *
 * @param {?AppState=} appState
 * @param {?string=} stubId
 * @return {?Object<string, *>}
 */
export function findStaticStubById(appState, stubId) {
  if (!stubId) return null;
  return getStaticStubs(appState).find(s => s.id === stubId) || null;
}

/**
 * Derives the currently selected stub object from essential selectedStubId.
 *
 * @param {?AppState=} appState
 * @return {?Object<string, *>}
 */
export function getSelectedStub(appState) {
  if (!appState || !appState.selectedStubId) return null;
  return findStubById(appState, appState.selectedStubId);
}

/**
 * Derives the HTTP tester context stub object from essential contextStubId.
 *
 * @param {?AppState=} appState
 * @return {?Object<string, *>}
 */
export function getContextStub(appState) {
  if (!appState || !appState.contextStubId) return null;
  return findStubById(appState, appState.contextStubId);
}

/**
 * Returns the number of dynamic stateful rules across all loaded stateful models.
 *
 * @param {?AppState=} appState
 * @return {number}
 */
export function getDynamicRuleCount(appState) {
  return getStatefulModels(appState).reduce((acc, m) => acc + ((m.rules && m.rules.length) || 0), 0);
}

/**
 * Returns the combined count of active, disabled, and dynamic stateful stubs in state.
 *
 * @param {?AppState=} appState
 * @return {number}
 */
export function getTotalStubCount(appState) {
  if (!appState) return 0;
  return getActiveStubs(appState).length + getDisabledStubs(appState).length + getDynamicRuleCount(appState);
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
 * Returns the loaded journal requests from journalResource (empty array if not loaded).
 *
 * @param {?AppState=} appState
 * @return {!Array<!Object<string, *>>}
 */
export function getJournalRequests(appState) {
  if (!appState || !isSuccess(appState.journalResource)) return [];
  const data = /** @type {?JournalPayload} */ (appState.journalResource.data);
  return data && Array.isArray(data.requests) ? data.requests : [];
}

/**
 * Returns the optional server journal metadata from journalResource.
 *
 * @param {?AppState=} appState
 * @return {?Object<string, *>}
 */
export function getJournalMeta(appState) {
  if (!appState || !isSuccess(appState.journalResource)) return null;
  const data = /** @type {?JournalPayload} */ (appState.journalResource.data);
  return (data && data.meta) || null;
}

/**
 * Returns the loaded scenarios array from scenariosResource (empty array if not loaded).
 *
 * @param {?AppState=} appState
 * @return {!Array<!Object<string, *>>}
 */
export function getScenarios(appState) {
  if (!appState || !isSuccess(appState.scenariosResource)) return [];
  return Array.isArray(appState.scenariosResource.data) ? appState.scenariosResource.data : [];
}

/**
 * Returns the resolved WireMock capabilities, falling back to DEFAULT_CAPABILITIES before detection.
 *
 * @param {?AppState=} appState
 * @return {!CapabilitiesState}
 */
export function getCapabilities(appState) {
  if (appState && isSuccess(appState.capabilitiesResource) && appState.capabilitiesResource.data) {
    return /** @type {!CapabilitiesState} */ (appState.capabilitiesResource.data);
  }
  return DEFAULT_CAPABILITIES;
}

/**
 * Returns true once capability probing has settled (success or failure).
 *
 * @param {?AppState=} appState
 * @return {boolean}
 */
export function areCapabilitiesDetected(appState) {
  if (!appState) return false;
  return isSuccess(appState.capabilitiesResource) || isFailure(appState.capabilitiesResource);
}

/**
 * Returns true if the active modal matches the specified kind.
 *
 * @param {?AppState} appState
 * @param {string} kind
 * @return {boolean}
 */
export function isModalOpen(appState, kind) {
  return Boolean(appState && appState.modal && appState.modal.kind === kind);
}

/**
 * Derives the stub currently being edited/cloned in the stub-editor modal.
 *
 * @param {?AppState=} appState
 * @return {?Object<string, *>}
 */
export function getEditingStub(appState) {
  if (!appState || !appState.modal || appState.modal.kind !== 'stub-editor') return null;
  if (appState.modal.editingStubId) {
    return findStaticStubById(appState, appState.modal.editingStubId);
  }
  return appState.modal.draftStub || null;
}

/**
 * Returns true when the stub-editor modal is open in clone mode.
 *
 * @param {?AppState=} appState
 * @return {boolean}
 */
export function isStubEditorClone(appState) {
  return Boolean(appState && appState.modal && appState.modal.kind === 'stub-editor' && appState.modal.isClone);
}
