/**
 * WireMock Console UI - Application Entry Point (ES Module).
 * Pure Vanilla JS, zero NPM dependencies.
 *
 * Composition root wiring route handlers, feature initializers, and test exports.
 */

import { dispatch, getWireMockUri } from './modules/state.js';
import { elements } from './modules/dom.js';
import { initDialogSystem, showToast } from './modules/dialog.js';
import {
  createDiagnosticState,
  recordEvent,
  recordError,
  buildAnonymizedReport
} from './modules/core/diagnostics.js';
import {
  highlightJson,
  formatPayload,
  formatXml,
  minifyXml,
  highlightXml,
  highlightPayload,
  detectFormat,
  validatePayload
} from './modules/highlighter.js';
import {
  discoverEmbeddedPayloads,
  applyNestedPathEdit,
  spliceEmbeddedPayloadEdit,
  buildPolyglotSegments
} from './modules/polyglot-ast.js';
import {
  mountCodeEditor,
  getEditorEngine,
  setEditorEngine,
  isHighlightApiSupported
} from './modules/code-editor.js';
import {
  mountPolyglotViewer,
  renderPolyglotTreeHtml
} from './modules/polyglot-viewer.js';
import {
  initDocumentWorkspace,
  openDocumentWorkspace,
  closeDocumentWorkspace,
  isWorkspaceOpen,
  isWorkspaceDirty,
  getWorkspaceRootText
} from './modules/document-workspace.js';
import {
  parseHash,
  setRoute,
  activateTab,
  applyRouteFromUrl,
  registerRouteHandlers
} from './modules/router.js';
import {
  generateCurl,
  generateJavaStubFor,
  renderStubList,
  selectStub,
  getAllCatalogStubs,
  findCatalogStubById,
  initStubsTab
} from './modules/stubs.js';
import {
  getRequestVerdict,
  renderJournal,
  registerJournalLoader,
  initJournalTab
} from './modules/journal.js';
import {
  registerScenarioFetchers,
  initScenariosTab
} from './modules/scenarios.js';
import {
  applyTesterRouteParams,
  getTesterBody,
  setTesterBody,
  buildTesterShareLink,
  renderLocalHeaderChips,
  executeTesterRequest,
  initTesterTab
} from './modules/tester.js';
import {
  openSettingsModal,
  closeSettingsModal,
  switchSettingsTab,
  updateTargetHostDisplay,
  initTargetConnectionModal
} from './modules/settings.js';
import { setupOpenApiModal } from './modules/openapi.js';
import { initStubLifecycleHandlers } from './modules/lifecycle.js';
import { exportStubs, initBundleImport } from './modules/import-export.js';
import { getVisibleSelectedStubIds } from './modules/bulk-actions.js';
import {
  doFetch,
  registerDemoFallbackHandler,
  enableDemoMode,
  disableDemoMode,
  isDemoModeActive
} from './modules/api.js';
import {
  loadMappings,
  loadJournal,
  loadScenarios,
  loadData
} from './modules/app-loader.js';
import {
  initNetEmTab,
  activateNetEm,
  deactivateNetEm
} from './modules/netem.js';
import {
  initQueues,
  refreshQueues,
  filterDestinations,
  filterMessages
} from './modules/queues.js';
import {
  renderTargetCapabilities,
  applyCapabilityVisibility
} from './modules/capabilities.js';

/** @returns {!Array<!Object>} */
export function getAllStubs() {
  return getAllCatalogStubs();
}

export {
  loadMappings,
  executeTesterRequest,
  highlightJson,
  generateCurl,
  generateJavaStubFor,
  getRequestVerdict,
  parseHash,
  setRoute,
  activateTab,
  exportStubs,
  renderTargetCapabilities,
  applyCapabilityVisibility,
  getWireMockUri,
  updateTargetHostDisplay,
  openDocumentWorkspace,
  closeDocumentWorkspace,
  isWorkspaceOpen,
  isWorkspaceDirty,
  getWorkspaceRootText,
  openSettingsModal,
  closeSettingsModal,
  switchSettingsTab,
  getTesterBody,
  setTesterBody,
  buildTesterShareLink,
  getVisibleSelectedStubIds,
  enableDemoMode,
  disableDemoMode,
  isDemoModeActive,
  discoverEmbeddedPayloads,
  validatePayload,
  applyNestedPathEdit,
  spliceEmbeddedPayloadEdit,
  buildPolyglotSegments,
  mountCodeEditor,
  getEditorEngine,
  setEditorEngine,
  isHighlightApiSupported,
  mountPolyglotViewer,
  renderPolyglotTreeHtml,
  formatPayload,
  formatXml,
  minifyXml,
  highlightXml,
  highlightPayload,
  detectFormat,
  initQueues,
  refreshQueues,
  filterDestinations,
  filterMessages,
  getAnonymizedDiagnosticReport
};

// Normalize base pathname with trailing slash for relative neighbor URLs (e.g. ../swagger-ui/)
if (window.location.pathname && !window.location.pathname.endsWith('/')) {
  if (window.history && window.history.replaceState) {
    window.history.replaceState(null, '', window.location.pathname + '/' + window.location.search + window.location.hash);
  }
}

// Wire inter-module callbacks and feature modules
registerDemoFallbackHandler(updateTargetHostDisplay);
registerJournalLoader(loadJournal);
registerScenarioFetchers({ doFetch, loadScenarios });
initDialogSystem();
initDocumentWorkspace();
setupOpenApiModal();
initBundleImport();

// Feature module initializers
initStubsTab();
initStubLifecycleHandlers();
initJournalTab();
initTesterTab();
initScenariosTab();
initTargetConnectionModal({ loadData, loadVersionInfo, onHeadersChanged: renderLocalHeaderChips });
initNetEmTab();
initQueues();

registerRouteHandlers({
  applyStubs: (params) => {
    const q = params.get('q') || '';
    if (elements.searchBox && elements.searchBox.value !== q) {
      elements.searchBox.value = q;
    }
    renderStubList();
    const stubId = params.get('stubId');
    if (stubId) {
      const match = findCatalogStubById(stubId);
      if (match) selectStub(match, false);
    }
  },
  applyJournal: (params) => {
    const q = params.get('q') || '';
    if (elements.journalSearch && elements.journalSearch.value !== q) {
      elements.journalSearch.value = q;
    }
    const unmatched = params.get('unmatched') === 'true';
    const prevUnmatched = elements.filterUnmatchedOnly ? elements.filterUnmatchedOnly.checked : false;
    if (elements.filterUnmatchedOnly) {
      elements.filterUnmatchedOnly.checked = unmatched;
    }
    dispatch({ type: 'SET_EXPANDED_REQUEST', reqId: params.get('reqId') || null });
    if (unmatched !== prevUnmatched) {
      renderJournal();
      loadJournal();
    } else {
      renderJournal();
    }
  },
  applyTester: (params, forcedProto = null) => {
    applyTesterRouteParams(params, forcedProto);
  },
  applyNetEm: () => {
    activateNetEm();
  },
  applyQueues: () => {
    refreshQueues();
  }
});

let diagnosticState = createDiagnosticState(50, 20);
let buildProvenance = { commit: 'unknown', buildTimestamp: '' };

/**
 * @param {string} type
 * @param {string=} detail
 * @returns {void}
 */
function recordDiagnosticEvent(type, detail = '') {
  diagnosticState = recordEvent(diagnosticState, type, detail, new Date().toISOString());
}

/**
 * @param {string} message
 * @returns {void}
 */
function showGlobalErrorBanner(message) {
  const banner = document.getElementById('global-error-banner');
  const msgEl = document.getElementById('global-error-message');
  if (msgEl) {
    msgEl.textContent = message;
  }
  if (banner) {
    banner.classList.remove('hidden');
  }
}

/** @returns {!Object} */
function getAnonymizedDiagnosticReport() {
  return buildAnonymizedReport(diagnosticState, {
    commit: buildProvenance.commit,
    buildTimestamp: buildProvenance.buildTimestamp,
    route: window.location.hash || '#stubs',
    demoMode: isDemoModeActive(),
    userAgent: typeof navigator !== 'undefined' ? navigator.userAgent : '',
    generatedAt: new Date().toISOString(),
  });
}

/** @returns {!Promise<void>} */
async function copyDiagnosticsReport() {
  recordDiagnosticEvent('copy-diagnostics', window.location.hash || '#stubs');
  const json = JSON.stringify(getAnonymizedDiagnosticReport(), null, 2);
  try {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      await navigator.clipboard.writeText(json);
      showToast('Anonymized diagnostic report copied to clipboard', { type: 'success' });
      return;
    }
  } catch (err) {
    // Fall back to execCommand copy below
  }
  const textarea = document.createElement('textarea');
  textarea.value = json;
  textarea.setAttribute('readonly', '');
  textarea.style.position = 'fixed';
  textarea.style.opacity = '0';
  document.body.appendChild(textarea);
  textarea.select();
  try {
    document.execCommand('copy');
    showToast('Anonymized diagnostic report copied to clipboard', { type: 'success' });
  } catch (err) {
    showToast('Failed to copy diagnostic report', { type: 'error' });
  } finally {
    textarea.remove();
  }
}

/** @returns {void} */
function initDiagnosticsBoundary() {
  window.addEventListener('error', (event) => {
    const errObj = event && event.error;
    const msg = (event && event.message) || (errObj && errObj.message) || 'Unexpected runtime error';
    const stack = (errObj && errObj.stack) || '';
    diagnosticState = recordError(diagnosticState, 'window.error', msg, stack, new Date().toISOString());
    const latest = diagnosticState.errors[diagnosticState.errors.length - 1];
    showGlobalErrorBanner(`Unexpected error: ${latest ? latest.message : msg}`);
  });

  window.addEventListener('unhandledrejection', (event) => {
    const reason = event && event.reason;
    const msg = reason instanceof Error ? reason.message : String(reason || 'Unhandled promise rejection');
    const stack = reason instanceof Error && reason.stack ? reason.stack : '';
    diagnosticState = recordError(diagnosticState, 'unhandledrejection', msg, stack, new Date().toISOString());
    const latest = diagnosticState.errors[diagnosticState.errors.length - 1];
    showGlobalErrorBanner(`Unhandled error: ${latest ? latest.message : msg}`);
  });

  const copyBtn = document.getElementById('btn-copy-diagnostics');
  if (copyBtn) {
    copyBtn.addEventListener('click', () => {
      copyDiagnosticsReport();
    });
  }
  const bannerCopyBtn = document.getElementById('btn-error-copy-diagnostics');
  if (bannerCopyBtn) {
    bannerCopyBtn.addEventListener('click', () => {
      copyDiagnosticsReport();
    });
  }
  const dismissBtn = document.getElementById('btn-error-dismiss');
  if (dismissBtn) {
    dismissBtn.addEventListener('click', () => {
      const banner = document.getElementById('global-error-banner');
      if (banner) banner.classList.add('hidden');
    });
  }
}

// Event Listeners: Navigation
elements.tabs.forEach(tab => {
  tab.addEventListener('click', () => {
    const target = tab.getAttribute('data-tab') || (tab.dataset && tab.dataset.tab);
    recordDiagnosticEvent('tab-switch', String(target || ''));
    activateTab(target, true);
    if (target === 'tab-netem') {
      activateNetEm();
    } else {
      deactivateNetEm();
    }
    if (target === 'tab-queues') {
      refreshQueues();
    }
  });
});

window.addEventListener('hashchange', applyRouteFromUrl);

// UI Build Version Badge Loader (always reads the UI's own build-info.json)
/** @returns {void} */
function loadVersionInfo() {
  const badge = document.getElementById('app-version-badge');
  if (!badge) return;
  fetch('build-info.json', { cache: 'no-store' })
    .then(res => (res.ok ? res.json() : null))
    .then(data => {
      if (data && data.commit) {
        const ts = data.buildTimestamp || '';
        buildProvenance = { commit: String(data.commit), buildTimestamp: String(ts) };
        badge.textContent = ts ? `${data.commit} · ${ts}` : data.commit;
        badge.title = ts
          ? `UI Commit: ${data.commit} | Built: ${ts}`
          : `UI Commit: ${data.commit}`;
      }
    })
    .catch(() => {});
}

/** @returns {void} */
function boot() {
  initDiagnosticsBoundary();
  recordDiagnosticEvent('boot', window.location.hash || '#stubs');
  updateTargetHostDisplay();
  renderLocalHeaderChips();
  loadData();
  loadVersionInfo();
  refreshQueues();
  const { route } = parseHash();
  if (route === 'netem') {
    activateNetEm();
  } else if (route === 'queues') {
    refreshQueues();
  }
}

// Initial Boot
if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', boot);
} else {
  boot();
}
