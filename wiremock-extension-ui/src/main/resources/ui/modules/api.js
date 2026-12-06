/**
 * WireMock Admin API client and asynchronous data loader.
 * Endpoints: /__admin/mappings, /__admin/requests, /__admin/scenarios, /__admin/stubs/*
 */
import { state } from './state.js';
import {
  loading,
  success,
  failure,
  isFailure,
  withStubsSlice,
  getTargetConfig,
  getActiveStubs,
  getDisabledStubs,
  getStaticStubs,
  getDynamicRuleCount,
  getTotalStubCount,
  getCapabilities
} from './core/app-state.js';
import { elements } from './dom.js';
import { detectCapabilities } from './capabilities.js';

/**
 * Decoupled UI callbacks registered by app.js to keep api.js acyclic.
 * @type {{
 *   renderStubList: ?function(): void,
 *   renderJournal: ?function(): void,
 *   renderScenarios: ?function(!Array<*>): void,
 *   renderProjectSelector: ?function(): void,
 *   updateFilterCounts: ?function(): void,
 *   updateBulkToolbar: ?function(): void,
 *   applyRouteFromUrl: ?function(): void,
 *   parseHeadersInput: ?function(string): !Object<string, string>,
 *   updateTesterRoute: ?function(boolean): void,
 *   displaySentRequest: ?function(string, string, string, string): void,
 *   displayResponseResult: ?function((number|string), string, number, !Array<string>, string): void,
 *   saveTesterHistoryItem: ?function(!Object<string, *>): void,
 *   loadTesterHistoryFromStorage: ?function(): void
 * }}
 */
const apiCallbacks = {
  renderStubList: null,
  renderJournal: null,
  renderScenarios: null,
  renderProjectSelector: null,
  updateFilterCounts: null,
  updateBulkToolbar: null,
  applyRouteFromUrl: null,
  parseHeadersInput: null,
  updateTesterRoute: null,
  displaySentRequest: null,
  displayResponseResult: null,
  saveTesterHistoryItem: null,
  loadTesterHistoryFromStorage: null
};

/**
 * Registers UI renderer and tester callbacks for API orchestration functions.
 * @param {!Object<string, *>} handlers
 */
export function registerApiCallbacks(handlers) {
  Object.assign(apiCallbacks, handlers);
}

export function apiUrl(endpoint) {
  if (!endpoint) return '';
  if (endpoint.startsWith('http://') || endpoint.startsWith('https://')) {
    return endpoint;
  }
  const clean = endpoint.startsWith('/') ? endpoint : `/${endpoint}`;
  const targetConfig = getTargetConfig(state);
  if (state.connectionStrategy === 'direct' && targetConfig) {
    return `${targetConfig.fullUrl}${clean}`;
  }
  return clean;
}

export function doFetch(url, options = {}) {
  const targetUrl = apiUrl(url);
  const headers = Object.assign({}, options.headers || {});
  const targetConfig = getTargetConfig(state);
  if (state.connectionStrategy === 'proxy' && targetConfig) {
    headers['X-Forwarded-Host'] = targetConfig.host;
    headers['X-Forwarded-Proto'] = targetConfig.proto;
    if (targetConfig.prefix) {
      headers['X-Forwarded-Prefix'] = targetConfig.prefix;
    }
  }
  const fetchOptions = Object.assign({}, options, { headers });

  if (typeof fetch !== 'undefined') {
    return fetch(targetUrl, fetchOptions);
  }
  return new Promise((resolve, reject) => {
    try {
      const xhr = new XMLHttpRequest();
      xhr.open(fetchOptions.method || 'GET', targetUrl);
      if (fetchOptions.headers) {
        Object.entries(fetchOptions.headers).forEach(([k, v]) => xhr.setRequestHeader(k, v));
      }
      xhr.onload = () => {
        const respHeaders = {
          forEach(cb) {
            const raw = xhr.getAllResponseHeaders() || '';
            raw.trim().split(/[\r\n]+/).forEach(line => {
              const parts = line.split(': ');
              if (parts.length >= 2) cb(parts.slice(1).join(': '), parts[0]);
            });
          }
        };
        resolve({
          status: xhr.status,
          statusText: xhr.statusText,
          headers: respHeaders,
          text: () => Promise.resolve(xhr.responseText),
          json: () => Promise.resolve(JSON.parse(xhr.responseText)),
          ok: xhr.status >= 200 && xhr.status < 300
        });
      };
      xhr.onerror = () => reject(new Error('Network error from ' + targetUrl));
      xhr.send(fetchOptions.body || null);
    } catch (err) {
      reject(err);
    }
  });
}

export function apiGet(endpoint) {
  return doFetch(endpoint, { method: 'GET' }).then(res => {
    if (!res.ok) throw new Error(`HTTP ${res.status} from ${endpoint}`);
    return res.json();
  });
}

export function apiPost(endpoint, body = {}) {
  return doFetch(endpoint, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: typeof body === 'string' ? body : JSON.stringify(body)
  }).then(res => {
    if (!res.ok) throw new Error(`HTTP ${res.status} from ${endpoint}`);
    return res.text().then(text => {
      if (!text || !text.trim()) return {};
      try {
        return JSON.parse(text);
      } catch {
        return {};
      }
    });
  });
}

export function apiPut(endpoint, body = {}) {
  return doFetch(endpoint, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: typeof body === 'string' ? body : JSON.stringify(body)
  }).then(res => {
    if (!res.ok) throw new Error(`HTTP ${res.status} from ${endpoint}`);
    return res.text().then(text => {
      if (!text || !text.trim()) return {};
      try {
        return JSON.parse(text);
      } catch {
        return {};
      }
    });
  });
}

export function apiDelete(endpoint) {
  return doFetch(endpoint, { method: 'DELETE' }).then(res => {
    if (!res.ok) throw new Error(`HTTP ${res.status} from ${endpoint}`);
    return res.status === 204 ? {} : res.json().catch(() => ({}));
  });
}

export function loadMappings() {
  state.stubsResource = loading();
  return apiGet('/__admin/mappings')
    .then(data => {
      state.stubsResource = withStubsSlice(state.stubsResource, { active: data.mappings || [] });
    })
    .catch(err => {
      state.stubsResource = failure(err && err.message ? err.message : 'Failed to load stubs');
      if (elements.stubList) {
        elements.stubList.innerHTML = `<div class="empty-state text-error">Failed to load stubs: ${err.message}</div>`;
      }
    });
}

export function loadDisabledStubs() {
  return apiGet('/__admin/stubs/disabled')
    .then(data => {
      if (!isFailure(state.stubsResource)) {
        state.stubsResource = withStubsSlice(state.stubsResource, { disabled: data.mappings || [] });
      }
    })
    .catch(() => {
      // In case endpoint is not available or empty
      if (!isFailure(state.stubsResource)) {
        state.stubsResource = withStubsSlice(state.stubsResource, { disabled: [] });
      }
    });
}

export function toggleStubState(stubId) {
  return apiPost(`/__admin/stubs/${stubId}/toggle`);
}

export function deleteStubMapping(stubId) {
  // Try /__admin/stubs/${stubId} first (cleans up active and disabled), fallback to mappings
  return apiDelete(`/__admin/stubs/${stubId}`)
    .catch(() => apiDelete(`/__admin/mappings/${stubId}`).catch(() => bulkStubs('delete', [stubId])));
}

export function saveStubMapping(stubId, stubData) {
  // Use /__admin/stubs/${stubId} which supports both active and disabled stubs safely
  return apiPut(`/__admin/stubs/${stubId}`, stubData)
    .catch(err => {
      // Fallback to core /__admin/mappings/${stubId} if stubs endpoint unavailable
      return apiPut(`/__admin/mappings/${stubId}`, stubData);
    });
}

export function createStubMapping(stubData) {
  return apiPost('/__admin/mappings', stubData);
}

export function bulkStubs(action, ids) {
  return apiPost('/__admin/stubs/bulk', { action, ids });
}

export function importMappings(payload) {
  return apiPost('/__admin/mappings/import', payload);
}

export function loadJournal() {
  const limit = state.journalLimit || 100;
  const unmatchedOnly = elements.filterUnmatchedOnly && elements.filterUnmatchedOnly.checked;
  const q = (elements.journalSearch ? elements.journalSearch.value : '').trim();
  const verdict = state.journalVerdictFilter || 'all';

  const params = new URLSearchParams();
  params.set('limit', String(limit));
  if (q) params.set('q', q);
  if (verdict && verdict !== 'all') params.set('verdict', verdict);
  if (unmatchedOnly) params.set('unmatched', 'true');
  if (state.journalSince) params.set('since', state.journalSince);
  if (state.journalUntil) params.set('until', state.journalUntil);

  const serverEndpoint = `/__admin/ui/api/requests?${params.toString()}`;
  state.journalResource = loading();

  return apiGet(serverEndpoint)
    .then(data => {
      const requests = data.requests || [];
      const meta = data.meta || null;
      state.journalResource = success({ requests, meta, serverFiltered: true });
      if (elements.statRequests) {
        elements.statRequests.textContent = (meta && meta.total !== undefined)
          ? meta.total
          : requests.length;
      }
      if (elements.journalCount) {
        elements.journalCount.textContent = (meta && meta.filtered !== undefined)
          ? meta.filtered
          : requests.length;
      }
      if (apiCallbacks.renderJournal) apiCallbacks.renderJournal();
    })
    .catch(() => {
      // Fallback for vanilla WireMock instances without /ui/api/requests
      const fallbackEndpoint = unmatchedOnly
        ? `/__admin/requests?limit=${limit}&unmatched=true`
        : `/__admin/requests?limit=${limit}`;
      return apiGet(fallbackEndpoint).then(data => {
        const requests = data.requests || [];
        state.journalResource = success({ requests, meta: null, serverFiltered: false });
        if (elements.statRequests) elements.statRequests.textContent = requests.length;
        if (elements.journalCount) elements.journalCount.textContent = requests.length;
        if (apiCallbacks.renderJournal) apiCallbacks.renderJournal();
      });
    })
    .catch(err => {
      state.journalResource = failure(err && err.message ? err.message : 'Could not load journal');
      console.warn('Could not load journal', err);
    });
}

export function loadScenarios() {
  state.scenariosResource = loading();
  return apiGet('/__admin/scenarios')
    .then(data => {
      const apiScenarios = data.scenarios || [];
      const scenarioMap = new Map();

      apiScenarios.forEach(sc => {
        scenarioMap.set(sc.name, {
          id: sc.id || sc.name,
          name: sc.name,
          state: sc.state || 'Started',
          possibleStates: new Set(sc.possibleStates || ['Started'])
        });
      });

      const allStubs = getStaticStubs(state);
      allStubs.forEach(stub => {
        if (stub.scenarioName) {
          if (!scenarioMap.has(stub.scenarioName)) {
            scenarioMap.set(stub.scenarioName, {
              id: stub.scenarioName,
              name: stub.scenarioName,
              state: 'Started',
              possibleStates: new Set(['Started'])
            });
          }
          const entry = scenarioMap.get(stub.scenarioName);
          if (stub.requiredScenarioState) entry.possibleStates.add(stub.requiredScenarioState);
          if (stub.newScenarioState) entry.possibleStates.add(stub.newScenarioState);
        }
      });

      const allScenarios = Array.from(scenarioMap.values()).map(sc => ({
        ...sc,
        possibleStates: Array.from(sc.possibleStates)
      }));

      state.scenariosResource = success(allScenarios);
      if (elements.statScenarios) elements.statScenarios.textContent = allScenarios.length;
      if (apiCallbacks.renderScenarios) apiCallbacks.renderScenarios(allScenarios);
    })
    .catch(err => {
      state.scenariosResource = failure(err && err.message ? err.message : 'Could not load scenarios');
      console.warn('Could not load scenarios', err);
    });
}

export function loadStatefulModels() {
  return apiGet('/__admin/stateful/models')
    .then(data => {
      if (!isFailure(state.stubsResource)) {
        state.stubsResource = withStubsSlice(state.stubsResource, {
          statefulModels: Array.isArray(data) ? data : []
        });
      }
    })
    .catch(() => {
      if (!isFailure(state.stubsResource)) {
        state.stubsResource = withStubsSlice(state.stubsResource, { statefulModels: [] });
      }
    });
}

export function createStatefulModel(modelData) {
  return apiPost('/__admin/stateful/rules', modelData);
}

export function deleteStatefulSession(correlationId) {
  return apiDelete(`/__admin/stateful/sessions/${encodeURIComponent(correlationId)}`);
}

export function loadData() {
  if (apiCallbacks.loadTesterHistoryFromStorage) apiCallbacks.loadTesterHistoryFromStorage();
  return detectCapabilities(doFetch)
    .then(caps => {
      const promises = [loadMappings(), loadJournal()];
      if (caps.lifecycle) {
        promises.push(loadDisabledStubs());
      }
      if (caps.stateful) {
        promises.push(loadStatefulModels());
      }
      return Promise.all(promises);
    })
    .then(() => {
      if (apiCallbacks.renderStubList) apiCallbacks.renderStubList();
      if (apiCallbacks.renderProjectSelector) apiCallbacks.renderProjectSelector();
      if (apiCallbacks.updateFilterCounts) apiCallbacks.updateFilterCounts();
      if (apiCallbacks.updateBulkToolbar) apiCallbacks.updateBulkToolbar();
      const activeCount = getActiveStubs(state).length;
      const disabledCount = getDisabledStubs(state).length;
      const dynamicCount = getDynamicRuleCount(state);
      const totalStubs = getTotalStubCount(state);
      const caps = getCapabilities(state);
      if (elements.statStubs) elements.statStubs.textContent = totalStubs;
      if (elements.stubsCountLabel) {
        if (!caps.lifecycle && !caps.stateful) {
          elements.stubsCountLabel.textContent = `${activeCount} active`;
        } else if (!caps.lifecycle) {
          elements.stubsCountLabel.textContent = dynamicCount > 0
            ? `${activeCount} active · ${dynamicCount} dynamic`
            : `${activeCount} active`;
        } else {
          elements.stubsCountLabel.textContent = dynamicCount > 0
            ? `${activeCount} active · ${disabledCount} disabled · ${dynamicCount} dynamic`
            : `${activeCount} active · ${disabledCount} disabled`;
        }
      }
      return loadScenarios();
    })
    .then(() => {
      if (apiCallbacks.applyRouteFromUrl) apiCallbacks.applyRouteFromUrl();
    })
    .catch(err => {
      console.error('Error refreshing data', err);
    });
}

export function executeTesterRequest() {
  if (!elements.testerUrl || !elements.testerMethod) return;
  const method = elements.testerMethod.value;
  let url = elements.testerUrl.value.trim();
  if (!url.startsWith('/') && !url.startsWith('http')) {
    url = '/' + url;
  }
  const headersText = elements.testerHeaders ? elements.testerHeaders.value : '';
  const headers = apiCallbacks.parseHeadersInput ? apiCallbacks.parseHeadersInput(headersText) : {};
  const bodyText = elements.testerBody ? elements.testerBody.value.trim() : '';

  if (apiCallbacks.updateTesterRoute) apiCallbacks.updateTesterRoute(false);
  if (apiCallbacks.displaySentRequest) apiCallbacks.displaySentRequest(method, url, headersText, bodyText);

  if (elements.btnTesterSend) {
    elements.btnTesterSend.disabled = true;
    elements.btnTesterSend.textContent = '⏳ Sending...';
  }
  if (elements.testerResponseStatus) {
    elements.testerResponseStatus.textContent = '...';
    elements.testerResponseStatus.className = 'card-value';
  }
  if (elements.testerResponseTime) {
    elements.testerResponseTime.textContent = 'measuring...';
  }
  if (elements.testerResponseSize) {
    elements.testerResponseSize.textContent = '—';
  }

  const startTime = performance.now();
  const fetchOptions = {
    method: method,
    headers: headers
  };
  if (bodyText && ['POST', 'PUT', 'PATCH', 'DELETE'].indexOf(method) !== -1) {
    fetchOptions.body = bodyText;
  }

  let responseMeta = { status: 0, statusText: '', headerLines: [] };

  doFetch(url, fetchOptions)
    .then(res => {
      responseMeta.status = res.status;
      responseMeta.statusText = res.statusText || '';
      const headerLines = [];
      if (res.headers && res.headers.forEach) {
        res.headers.forEach((val, key) => {
          headerLines.push(`${key}: ${val}`);
        });
      }
      responseMeta.headerLines = headerLines;
      return res.text();
    })
    .then(body => {
      const elapsed = Math.round(performance.now() - startTime);
      if (apiCallbacks.displayResponseResult) {
        apiCallbacks.displayResponseResult(responseMeta.status, responseMeta.statusText, elapsed, responseMeta.headerLines, body);
      }

      if (apiCallbacks.saveTesterHistoryItem) {
        apiCallbacks.saveTesterHistoryItem({
          timestamp: Date.now(),
          method: method,
          url: url,
          headersText: headersText,
          bodyText: bodyText,
          status: responseMeta.status,
          statusText: responseMeta.statusText,
          duration: elapsed,
          size: new Blob([body]).size,
          responseHeaders: responseMeta.headerLines,
          responseBody: body
        });
      }

      loadJournal();
    })
    .catch(err => {
      const elapsed = Math.round(performance.now() - startTime);
      if (apiCallbacks.displayResponseResult) {
        apiCallbacks.displayResponseResult('ERROR', err.message, elapsed, [], 'Fetch error: ' + err.message);
      }

      if (apiCallbacks.saveTesterHistoryItem) {
        apiCallbacks.saveTesterHistoryItem({
          timestamp: Date.now(),
          method: method,
          url: url,
          headersText: headersText,
          bodyText: bodyText,
          status: 0,
          statusText: err.message,
          duration: elapsed,
          size: 0,
          responseHeaders: [],
          responseBody: 'Fetch error: ' + err.message
        });
      }
    })
    .finally(() => {
      if (elements.btnTesterSend) {
        elements.btnTesterSend.disabled = false;
        elements.btnTesterSend.textContent = '🚀 Send';
      }
    });
}

export function inspectOpenApi(spec) {
  return doFetch('/__admin/openapi/inspect', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ spec })
  }).then(res => res.json());
}

export function snapshotProjectRecordings(project) {
  const enc = encodeURIComponent(project || '*');
  return apiPost(`/__admin/projects/${enc}/recordings/snapshot`);
}

export function snapshotFilteredRecordings(requestIds, project, activate = false) {
  return apiPost('/__admin/stubs/snapshot-filtered', {
    requestIds,
    project,
    activate
  });
}

export function setProjectMode(project, mode) {
  const enc = encodeURIComponent(project);
  return apiPost(`/__admin/projects/${enc}/mode`, { mode });
}

export { detectCapabilities };
