/**
 * Top-level UI data orchestrator coordinating Admin API fetches and console view refreshes.
 */
import { state, dispatch, uiActions, registerUiActions } from './state.js';
import { getCapabilities } from './core/app-state.js';
import { requestJournal } from './request-journal.js';
import { elements } from './dom.js';
import { apiGet, doFetch, detectCapabilities } from './api.js';
import { isStubParked } from './stub-catalog.js';
import { renderScenarios } from './scenarios.js';
import { updateFilterCounts } from './stubs.js';
import { updateBulkToolbar } from './bulk-actions.js';
import { loadTesterHistoryFromStorage } from './tester.js';
import { applyRouteFromUrl } from './router.js';

/**
 * @returns {!Promise<void>}
 */
export function loadMappings() {
  dispatch({ type: 'STUBS_LOADING' });
  return apiGet('/__admin/mappings')
    .then(data => {
      const mappings = data.mappings || [];
      dispatch({ type: 'STUBS_LOADED', mappings });
    })
    .catch(err => {
      dispatch({ type: 'STUBS_FAILED', error: err });
      if (elements.stubList) {
        elements.stubList.innerHTML = `<div class="empty-state text-error">Failed to load stubs: ${err.message}</div>`;
      }
    });
}

/** @type {number} */
let journalFetchSeq = 0;

/**
 * @returns {!Promise<void>}
 */
export function loadJournal() {
  const seq = ++journalFetchSeq;
  const limit = state.journalLimit || 100;
  const unmatchedOnly = elements.filterUnmatchedOnly && elements.filterUnmatchedOnly.checked;
  const q = (elements.journalSearch ? elements.journalSearch.value : '').trim();
  const verdict = state.journalVerdictFilter || 'all';

  const params = new URLSearchParams();
  params.set('limit', String(limit));
  params.set('summary', 'true');
  if (q) params.set('q', q);
  if (verdict && verdict !== 'all') params.set('verdict', verdict);
  if (unmatchedOnly) params.set('unmatched', 'true');
  if (state.journalSince) params.set('since', state.journalSince);
  if (state.journalUntil) params.set('until', state.journalUntil);

  const serverEndpoint = `/__admin/ui/api/requests?${params.toString()}`;
  dispatch({ type: 'JOURNAL_LOADING' });

  return apiGet(serverEndpoint)
    .then(data => {
      if (seq !== journalFetchSeq) return;
      const requests = data.requests || [];
      const meta = data.meta || null;
      dispatch({ type: 'JOURNAL_LOADED', requests, meta, serverFiltered: true });
      requestJournal.setRequests(requests, meta, true, q);
      if (elements.statRequests) {
        elements.statRequests.textContent =
          meta && meta.total !== undefined ? meta.total : requestJournal.getTotalCount();
      }
      if (elements.journalCount) {
        elements.journalCount.textContent =
          meta && meta.filtered !== undefined ? meta.filtered : requestJournal.getTotalCount();
      }
      if (uiActions.renderJournal) uiActions.renderJournal();
    })
    .catch(() => {
      const fallbackEndpoint = unmatchedOnly
        ? `/__admin/requests?limit=${limit}&unmatched=true`
        : `/__admin/requests?limit=${limit}`;
      return apiGet(fallbackEndpoint).then(data => {
        if (seq !== journalFetchSeq) return;
        const requests = data.requests || [];
        dispatch({ type: 'JOURNAL_LOADED', requests, meta: null, serverFiltered: false });
        requestJournal.setRequests(requests, null, false);
        if (elements.statRequests) elements.statRequests.textContent = requestJournal.getTotalCount();
        if (elements.journalCount) elements.journalCount.textContent = requestJournal.getTotalCount();
        if (uiActions.renderJournal) uiActions.renderJournal();
      });
    })
    .catch(err => {
      if (seq === journalFetchSeq) {
        dispatch({ type: 'JOURNAL_FAILED', error: err });
      }
      console.warn('Could not load journal', err);
    });
}

/**
 * @returns {!Promise<void>}
 */
export function loadScenarios() {
  dispatch({ type: 'SCENARIOS_LOADING' });
  return apiGet('/__admin/scenarios')
    .then(data => {
      const apiScenarios = data.scenarios || [];
      const scenarioMap = new Map();

      apiScenarios.forEach(sc => {
        scenarioMap.set(sc.name, {
          id: sc.name,
          name: sc.name,
          state: sc.state || 'Started',
          possibleStates: new Set(sc.possibleStates || ['Started'])
        });
      });

      const allStubs = state.currentStubs || [];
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

      dispatch({ type: 'SCENARIOS_LOADED', scenarios: allScenarios });
      if (elements.statScenarios) elements.statScenarios.textContent = allScenarios.length;
      renderScenarios(allScenarios);
    })
    .catch(err => {
      dispatch({ type: 'SCENARIOS_FAILED', error: err });
      console.warn('Could not load scenarios', err);
    });
}

/**
 * @returns {!Promise<void>}
 */
export function loadData() {
  loadTesterHistoryFromStorage();
  return detectCapabilities(doFetch)
    .then(() => Promise.all([loadMappings(), loadJournal()]))
    .then(() => {
      if (uiActions.renderStubList) uiActions.renderStubList();
      updateFilterCounts();
      updateBulkToolbar();
      const stubs = state.currentStubs || [];
      const activeCount = stubs.filter(s => !isStubParked(s)).length;
      const disabledCount = stubs.filter(isStubParked).length;
      const totalStubs = stubs.length;
      if (elements.statStubs) elements.statStubs.textContent = totalStubs;
      if (elements.stubsCountLabel) {
        const parts = [`${activeCount} active`];
        if (disabledCount > 0 || getCapabilities(state).lifecycle) {
          parts.push(`${disabledCount} disabled`);
        }
        elements.stubsCountLabel.textContent = parts.join(' · ');
      }
      return loadScenarios();
    })
    .then(() => {
      applyRouteFromUrl();
    })
    .catch(err => {
      console.error('Error refreshing data', err);
    });
}

registerUiActions({ loadData, loadJournal });
