/**
 * Request Journal viewer, diff inspector, and auto-refresh poller.
 * Contract: Bound to #journal-table, #journal-search, #journal-auto-refresh.
 */
import { state, dispatch, uiActions, registerUiActions } from './state.js';
import { getCapabilities } from './core/app-state.js';
import { elements, escapeHtml } from './dom.js';
import { confirmDialog, showToast } from './dialog.js';
import { highlightJson, detectFormat } from './highlighter.js';
import {
  renderPolyglotTreeHtml,
  collectSegmentsAndNodes,
  formatCasualBufferDescriptor,
  formatPayloadDescriptor,
  detectCharset
} from './polyglot-viewer.js';
import { openDocumentWorkspace } from './document-workspace.js';
import {
  decodeBase64Payload,
  normalizeJsonPayload,
  stripIgnoredProperties,
  buildJsonPathBodyPatterns
} from './base64.js';
import { setRoute, activateTab } from './router.js';
import { extractRequestSource } from './filter.js';
import {
  requestJournal,
  getRequestVerdict,
  getRequestResolution,
  detectRequestProtocol,
  getHeader
} from './request-journal.js';
import { generateCurl, generateJavaStubFor } from './stub-catalog.js';
import { updateTesterRoute, populateCasualTester } from './tester.js';
import { openStubEditorFromRequest, openStubEditor } from './lifecycle.js';
import {
  getSnapshotStubTemplate,
  doFetch,
  snapshotFilteredRecordings,
  fetchJournalRequestDetail
} from './api.js';
import { loadExcludedJsonPaths } from './settings.js';

/** @returns {!Promise<void>} */
function loadJournal() {
  return uiActions.loadJournal ? uiActions.loadJournal() : Promise.resolve();
}

let journalAutoRefreshTimer = null;
let loadJournalFn = null;

/**
 * @param {?function(): !Promise<void>} fn
 * @returns {void}
 */
export function registerJournalLoader(fn) {
  loadJournalFn = fn;
}

const loadingRequestIds = new Set();
const inFlightDetailRequests = new Map();

/**
 * @param {string} reqId
 * @returns {!Promise<?Object>}
 */
export function ensureFullRequest(reqId) {
  if (!reqId) return Promise.resolve(null);
  const existing = requestJournal.findById(reqId);
  if (!existing || !existing['summaryOnly']) {
    return Promise.resolve(existing || null);
  }
  if (inFlightDetailRequests.has(reqId)) {
    return inFlightDetailRequests.get(reqId);
  }
  loadingRequestIds.add(reqId);
  const promise = fetchJournalRequestDetail(reqId)
    .then(fullEvent => {
      if (fullEvent) {
        return requestJournal.hydrateRequest(reqId, fullEvent) || existing;
      }
      return existing;
    })
    .catch(err => {
      console.warn('Failed to lazy-fetch journal request detail:', err);
      return existing;
    })
    .finally(() => {
      loadingRequestIds.delete(reqId);
      inFlightDetailRequests.delete(reqId);
    });
  inFlightDetailRequests.set(reqId, promise);
  return promise;
}

/**
 * @param {?string} reqId
 * @returns {void}
 */
function hydrateAndRender(reqId) {
  if (!reqId) return;
  const existing = requestJournal.findById(reqId);
  if (!existing || !existing['summaryOnly']) return;
  ensureFullRequest(reqId).then(() => {
    lastJournalRenderKey = '';
    if (state.expandedRequestId === reqId) {
      renderJournal(false);
    }
  });
}

/**
 * @param {string} reqId
 * @param {boolean=} updateRoute
 * @returns {void}
 */
export function toggleJournalDetail(reqId, updateRoute = true) {
  const next = dispatch({ type: 'TOGGLE_EXPANDED_REQUEST', reqId });
  if (next.expandedRequestId) {
    hydrateAndRender(next.expandedRequestId);
  }
  renderJournal(false);
  if (updateRoute) {
    setRoute('journal', { reqId: state.expandedRequestId });
  }
}

export { getRequestVerdict, getRequestResolution, detectRequestProtocol };

/**
 * @param {number|string|null|undefined} ts
 * @returns {string}
 */
function formatJournalTime(ts) {
  if (!ts) return '-';
  const d = new Date(ts);
  if (Number.isNaN(d.getTime())) return '-';
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}:${String(d.getSeconds()).padStart(2, '0')}`;
}

let scrollListenerAttached = false;
let eventsDelegated = false;
let lastJournalRenderKey = '';

/**
 * @param {!Object} req
 * @returns {string}
 */
function buildRowHtml(req) {
  const isExpanded = req.id === state.expandedRequestId;
  const time = formatJournalTime(req.request && req.request.loggedDate);
  const method = (req.request && req.request.method) || '-';
  const url = (req.request && req.request.url) || '-';
  const status = (req.response && req.response.status) || (req.responseDefinition && req.responseDefinition.status) || 404;
  const duration = (req.timing && req.timing.totalTime !== undefined) ? `${req.timing.totalTime}ms` : '-';

  const reqHeaders = (req.request && req.request.headers) || {};
  const correlationId = getHeader(reqHeaders, 'x-correlation-id');
  const resHeaders = (req.response && req.response.headers) || (req.responseDefinition && req.responseDefinition.headers) || {};
  const casualService = getHeader(reqHeaders, 'x-casual-service')
    || (url.startsWith('/__casual/services/') ? url.substring('/__casual/services/'.length) : null);
  const casualQueue = getHeader(reqHeaders, 'x-casual-queue')
    || (url.startsWith('/__casual/queues/') ? url.split('/')[3] : null);
  const casualOperationRaw = getHeader(reqHeaders, 'x-casual-operation')
    || (url.endsWith('/enqueue') ? 'ENQUEUE' : (url.endsWith('/dequeue') ? 'DEQUEUE' : null));
  const casualOperation = casualOperationRaw ? casualOperationRaw.toUpperCase() : null;
  const isCasual = Boolean(casualService || casualQueue || url.startsWith('/__casual/'));
  const asyncChannel = getHeader(reqHeaders, 'x-async-channel')
    || (url.startsWith('/__async/') ? url.split('/')[3] || url.substring('/__async/'.length) : null);
  const asyncProtocolRaw = (getHeader(reqHeaders, 'x-async-protocol')
    || (url.startsWith('/__async/') ? url.split('/')[2] : 'async') || 'async').toUpperCase();
  const isAsync = Boolean(asyncChannel || url.startsWith('/__async/'));

  // 1. Determine Protocol
  let protocol = 'HTTP';
  if (isCasual) {
    protocol = 'CASUAL';
  } else if (isAsync) {
    protocol = (asyncProtocolRaw === 'ASYNC' ? 'ASYNC' : asyncProtocolRaw);
  }

  // 2. Determine Operation (reflecting SUT action)
  let operation = method;
  if (isCasual) {
    if (casualOperation) {
      operation = casualOperation;
    } else {
      operation = 'CALL';
    }
  } else if (isAsync) {
    if (method === 'ENQUEUE' || method === 'DEQUEUE' || method === 'CONSUME' || method === 'PRODUCE' || method === 'PUBLISH') {
      operation = method;
    } else if (protocol === 'KAFKA') {
      operation = 'PRODUCE';
    } else if (protocol === 'AMQP') {
      operation = 'PUBLISH';
    } else {
      operation = method;
    }
  }

  // 3. Determine Clean Target
  let cleanTarget = url;
  if (isCasual) {
    if (casualService) {
      cleanTarget = casualService;
    } else if (casualQueue) {
      cleanTarget = `${casualQueue}${casualOperation ? ' (' + casualOperation.toLowerCase() + ')' : ''}`;
    }
  } else if (isAsync) {
    if (asyncChannel) {
      cleanTarget = asyncChannel;
    } else if (url.startsWith('/__async/kafka/')) {
      cleanTarget = url.substring('/__async/kafka/'.length);
    } else if (url.startsWith('/__async/amqp/')) {
      cleanTarget = url.substring('/__async/amqp/'.length);
    }
  }

  // 4. Tooltips
  let protocolTooltip = 'HTTP REST Protocol';
  if (protocol === 'KAFKA') protocolTooltip = 'Kafka Binary Wire Sink (:9092)';
  else if (protocol === 'AMQP') protocolTooltip = 'AMQP 1.0 Broker (:5672)';
  else if (protocol === 'CASUAL') protocolTooltip = 'Casual XATMI Domain Gateway (:7772)';
  else if (protocol === 'ASYNC') protocolTooltip = 'Asynchronous Messaging Engine';

  let operationTooltip = `HTTP ${method}`;
  if (isCasual) {
    operationTooltip = casualOperation ? `Casual Queue ${casualOperation}` : 'Casual XATMI Service Call (tpcall)';
  } else if (isAsync) {
    if (operation === 'PRODUCE') operationTooltip = 'SUT produced record to topic (KafkaProducer.send)';
    else if (operation === 'PUBLISH') operationTooltip = 'SUT published message to queue/channel';
    else if (operation === 'CONSUME') operationTooltip = 'SUT consumed message from queue/topic';
    else operationTooltip = `${protocol} ${operation}`;
  }

  const casualErrorState = isCasual
    ? (getHeader(resHeaders, 'x-casual-error-state')
        || (status >= 200 && status < 300 ? 'OK' : (status === 404 ? 'TPENOENT' : 'TPESVCFAIL')))
    : null;
  const displayStatus = isCasual ? casualErrorState : status;
  const verdict = getRequestVerdict(req);
  const src = extractRequestSource(req);
  const sourceFilterToken = src.ip || src.shortHost || src.host;

  let html = `
    <tr class="journal-row ${isExpanded ? 'expanded' : ''}" data-request-id="${req.id}" data-verdict="${verdict.key}" data-protocol="${protocol.toLowerCase()}" data-testid="journal-row">
      <td><span class="journal-chevron">▶</span></td>
      <td>${time}</td>
      <td class="journal-source-cell" data-testid="journal-source-cell">
        ${sourceFilterToken ? `
        <button type="button" class="journal-source-chip btn-journal-filter-source" data-source="${escapeHtml(sourceFilterToken)}" data-source-ip="${escapeHtml(src.ip)}" data-source-host="${escapeHtml(src.host)}" title="${escapeHtml(src.tooltip + ' — click to filter')}">
          <span class="journal-source-primary">${escapeHtml(src.displayPrimary)}</span>
          ${src.displaySecondary ? `<span class="journal-source-ip">${escapeHtml(src.displaySecondary)}</span>` : ''}
        </button>
        ` : '<span class="muted-text">-</span>'}
      </td>
      <td><span class="protocol-badge http-badge protocol-${protocol.toLowerCase()} badge-${protocol}" title="${protocolTooltip}">${protocol}</span></td>
      <td><span class="http-badge badge-${operation}" title="${operationTooltip}">${operation}</span></td>
      <td title="${escapeHtml(url)}">
        <span class="journal-target-clean">${escapeHtml(cleanTarget)}</span>
        ${cleanTarget !== url ? `<span class="journal-target-raw" style="color: var(--text-muted); font-size: 0.78rem; margin-left: 6px; opacity: 0.75;">(${escapeHtml(url)})</span>` : ''}
      </td>
      <td>${escapeHtml(String(displayStatus))}</td>
      <td class="${verdict.cssClass}" title="${escapeHtml(verdict.tooltip)}">${verdict.label}</td>
      <td>${duration}</td>
    </tr>
  `;

  if (isExpanded) {
    const isLoadingBodies = Boolean(req['summaryOnly']);
    const reqHeadersHtml = highlightJson(reqHeaders);
    const reqBodyRaw = (req.request && (req.request.body || req.request.bodyAsBase64)) || '';
    const reqFmt = reqBodyRaw ? detectFormat(reqBodyRaw) : 'text';
    const reqSizeKb = reqBodyRaw ? (new Blob([reqBodyRaw]).size / 1024).toFixed(1) : '0.0';
    const reqB64 = decodeBase64Payload(reqBodyRaw);
    const reqBodyHtml = isLoadingBodies
      ? '<span style="color: var(--text-muted);" data-testid="journal-detail-loading">⏳ Loading body...</span>'
      : (reqBodyRaw
        ? renderPolyglotTreeHtml(reqBodyRaw, { mode: 'rich', editable: false, headers: reqHeaders })
        : '<span style="color: var(--text-muted);">(empty)</span>');
    const reqBodyDecodedHtml = reqB64.hasBase64
      ? renderPolyglotTreeHtml(reqB64.decodedFormatted, { mode: 'rich', editable: false, headers: reqHeaders })
      : '';

    const resHeadersHtml = highlightJson(resHeaders);
    const resBodyRaw = (req.response && (req.response.body || req.response.base64Body))
      || (req.responseDefinition && (req.responseDefinition.body || req.responseDefinition.base64Body)) || '';
    const resFmt = resBodyRaw ? detectFormat(resBodyRaw) : 'text';
    const resSizeKb = resBodyRaw ? (new Blob([resBodyRaw]).size / 1024).toFixed(1) : '0.0';
    const resB64 = decodeBase64Payload(resBodyRaw);
    const resBodyHtml = isLoadingBodies
      ? '<span style="color: var(--text-muted);" data-testid="journal-detail-loading">⏳ Loading body...</span>'
      : (resBodyRaw
        ? renderPolyglotTreeHtml(resBodyRaw, { mode: 'rich', editable: false, headers: resHeaders })
        : '<span style="color: var(--text-muted);">(empty)</span>');
    const resBodyDecodedHtml = resB64.hasBase64
      ? renderPolyglotTreeHtml(resB64.decodedFormatted, { mode: 'rich', editable: false, headers: resHeaders })
      : '';

    const reqCharset = detectCharset(reqBodyRaw, reqHeaders);
    const resCharset = detectCharset(resBodyRaw, resHeaders);
    const reqBufferType = isCasual ? (getHeader(reqHeaders, 'x-casual-buffer-type') || 'JSON') : null;
    const resBufferType = isCasual ? (getHeader(resHeaders, 'x-casual-buffer-type') || reqBufferType || 'JSON') : null;
    const reqBadgeLabel = isCasual
      ? formatCasualBufferDescriptor(String(reqBufferType || 'JSON'), reqFmt, reqSizeKb, reqCharset)
      : formatPayloadDescriptor({ format: reqFmt, charset: reqCharset, sizeKb: reqSizeKb });
    const resBadgeLabel = isCasual
      ? formatCasualBufferDescriptor(String(resBufferType || 'JSON'), resFmt, resSizeKb, resCharset)
      : formatPayloadDescriptor({ format: resFmt, charset: resCharset, sizeKb: resSizeKb });

    const stubId = req.stubMapping && req.stubMapping.id;
    const stubName = verdict.stubDetail;

    html += `
      <tr class="journal-detail-row" data-request-id="${req.id}" data-testid="journal-detail-row">
        <td colspan="9">
          <div class="journal-detail-content">
            ${verdict.key === 'unmatched' ? `
            <div class="journal-unmatched-diagnostic" data-testid="journal-unmatched-diagnostic">
              <span>⚠️ <strong>Unmatched Request:</strong> WireMock had no matching stub or service proxy route for <code>${escapeHtml(operation)} ${escapeHtml(url)}</code>. Create a stub directly from this captured request or replay it in the HTTP Tester.</span>
              <button class="btn btn-small btn-primary btn-create-stub-from-req" data-id="${req.id}" data-testid="btn-create-stub-from-req">➕ Create Stub from Request</button>
            </div>
            ` : ''}
            <div class="journal-detail-grid">
              <div class="journal-detail-card">
                <div class="journal-card-header">
                  <span>${isCasual ? `Casual Request: tpcall("${escapeHtml(casualService || cleanTarget)}")` : isAsync ? `${protocol} ${operation}: ${escapeHtml(cleanTarget || url)}` : `Request: ${escapeHtml(method)} ${escapeHtml(url)}`}</span>
                  <div style="display: flex; gap: 6px; flex-wrap: wrap;">
                    ${sourceFilterToken ? `<button type="button" class="btn btn-small btn-journal-filter-source" data-source="${escapeHtml(sourceFilterToken)}" data-source-ip="${escapeHtml(src.ip)}" data-source-host="${escapeHtml(src.host)}" title="Filter Journal by caller: ${escapeHtml(src.tooltip)}">🖥️ ${escapeHtml(src.displayPrimary)}</button>` : ''}
                    <button class="btn btn-small btn-primary btn-journal-to-tester" data-id="${req.id}" data-testid="btn-journal-to-tester" title="Pre-fill ${isCasual ? 'Casual ' : 'HTTP '}Tester with this exact request">🚀 Replay in ${isCasual ? 'Casual ' : ''}Tester</button>
                    <button class="btn btn-small btn-journal-copy-curl" data-id="${req.id}" data-testid="btn-journal-copy-curl" title="Copy request as cURL command">📋 Copy cURL</button>
                    <button class="btn btn-small btn-copy-req" data-id="${req.id}">📋 Copy Request</button>
                  </div>
                </div>
                ${(src.ip || src.host) ? `
                <div class="journal-section-title">Source Caller</div>
                <div class="journal-source-detail" data-testid="journal-source-detail">
                  ${src.host ? `<strong>${escapeHtml(src.host)}</strong> <span class="muted-text">(${escapeHtml(src.ip)})</span>` : `<code>${escapeHtml(src.ip)}</code>`}
                </div>
                ` : ''}
                <div class="journal-section-title">Headers</div>
                <pre class="code-block-mini code-block-headers">${reqHeadersHtml}</pre>
                <div class="journal-section-header">
                  <div style="display: flex; align-items: center; gap: 8px;">
                    <div class="journal-section-title">Body</div>
                    ${reqBodyRaw ? `
                      <span class="preview-pill-group">
                        <span class="preview-pill-badge btn-journal-toggle-body" data-target="jrn-req-body-${req.id}" role="button" tabindex="0" title="Click to collapse">${escapeHtml(reqBadgeLabel)}</span>
                        <button type="button" class="btn-payload-maximize btn-journal-maximize" data-type="req" data-id="${req.id}" title="Open Request Body in Document Workspace">⛶ Workspace</button>
                      </span>
                    ` : ''}
                  </div>
                  ${reqB64.hasBase64 ? `
                    <div class="journal-b64-controls">
                      <span class="badge-b64-detected" data-testid="b64-badge" title="Base64-encoded JSON detected in request body">🔓 Base64 JSON</span>
                      <div class="btn-group-toggle">
                        <button type="button" class="btn btn-tiny btn-b64-toggle" data-view="raw" data-target="req-body-${req.id}" data-testid="btn-b64-raw" title="Show raw transmitted payload">Raw</button>
                        <button type="button" class="btn btn-tiny btn-b64-toggle active" data-view="decoded" data-target="req-body-${req.id}" data-testid="btn-b64-decoded" title="Show Base64 decoded JSON">Decoded</button>
                      </div>
                      <button type="button" class="btn btn-tiny btn-copy-body" data-target="req-body-${req.id}" data-testid="btn-copy-body" title="Copy visible body content">📋 Copy Body</button>
                    </div>
                  ` : ''}
                </div>
                <div id="jrn-req-body-${req.id}">
                  ${reqB64.hasBase64 ? `
                    <div id="req-body-${req.id}" class="journal-body-container" data-active-view="decoded">
                      <pre class="code-block-mini code-block-body journal-body-raw hidden" data-testid="journal-body-raw">${highlightJson(reqBodyRaw)}</pre>
                      <div class="code-block-mini code-block-body journal-body-decoded" data-body-owner="req" data-req-id="${req.id}" data-b64-decoded="true" data-testid="journal-body-decoded">${reqBodyDecodedHtml}</div>
                    </div>
                  ` : `
                    <div class="code-block-mini code-block-body" data-body-owner="req" data-req-id="${req.id}">${reqBodyHtml}</div>
                  `}
                </div>
              </div>
              <div class="journal-detail-card">
                <div class="journal-card-header">
                  <span>${isCasual ? `Casual Response: ${escapeHtml(String(displayStatus))} (${escapeHtml(stubName)})` : `Response: Status ${status} (${escapeHtml(stubName)})`}</span>
                  <div style="display: flex; gap: 6px; flex-wrap: wrap;">
                    ${verdict.key !== 'unmatched' ? `
                      <button class="btn btn-small btn-snapshot-req ${!getCapabilities(state).lifecycle ? 'cap-disabled' : ''}" data-id="${req.id}" ${!getCapabilities(state).lifecycle ? 'disabled title="Snapshotting into offline stubs requires wiremock-extension-ui lifecycle endpoint"' : `title="${verdict.key === 'proxied' ? 'Snapshot this live proxied response into a disabled static stub for offline simulation' : 'Save a disabled snapshot copy of this response'}"`}>📸 Snapshot Stub</button>
                    ` : ''}
                    ${verdict.key !== 'unmatched' ? `
                      <button class="btn btn-small btn-journal-copy-java" data-id="${req.id}" data-testid="btn-journal-copy-java" title="Copy WireMock Java stubFor() snippet for this request/response pair">☕ Copy Java</button>
                    ` : ''}
                    ${stubId ? `
                      <button class="btn btn-small btn-journal-inspect-stub" data-stub-id="${escapeHtml(stubId)}" title="Jump to the matched stub in the Stubs tab">🔗 Inspect Stub</button>
                    ` : ''}
                    <button class="btn btn-small btn-copy-resp" data-id="${req.id}">📋 Copy Response</button>
                  </div>
                </div>
                <div class="journal-section-title">Headers</div>
                <pre class="code-block-mini code-block-headers">${resHeadersHtml}</pre>
                <div class="journal-section-header">
                  <div style="display: flex; align-items: center; gap: 8px;">
                    <div class="journal-section-title">Body</div>
                    ${resBodyRaw ? `
                      <span class="preview-pill-group">
                        <span class="preview-pill-badge btn-journal-toggle-body" data-target="jrn-res-body-${req.id}" role="button" tabindex="0" title="Click to collapse">${escapeHtml(resBadgeLabel)}</span>
                        <button type="button" class="btn-payload-maximize btn-journal-maximize" data-type="res" data-id="${req.id}" title="Open Response Body in Document Workspace">⛶ Workspace</button>
                      </span>
                    ` : ''}
                  </div>
                  ${resB64.hasBase64 ? `
                    <div class="journal-b64-controls">
                      <span class="badge-b64-detected" data-testid="b64-badge" title="Base64-encoded JSON detected in response body">🔓 Base64 JSON</span>
                      <div class="btn-group-toggle">
                        <button type="button" class="btn btn-tiny btn-b64-toggle" data-view="raw" data-target="res-body-${req.id}" data-testid="btn-b64-raw" title="Show raw transmitted payload">Raw</button>
                        <button type="button" class="btn btn-tiny btn-b64-toggle active" data-view="decoded" data-target="res-body-${req.id}" data-testid="btn-b64-decoded" title="Show Base64 decoded JSON">Decoded</button>
                      </div>
                      <button type="button" class="btn btn-tiny btn-copy-body" data-target="res-body-${req.id}" data-testid="btn-copy-body" title="Copy visible body content">📋 Copy Body</button>
                    </div>
                  ` : ''}
                </div>
                <div id="jrn-res-body-${req.id}">
                  ${resB64.hasBase64 ? `
                    <div id="res-body-${req.id}" class="journal-body-container" data-active-view="decoded">
                      <pre class="code-block-mini code-block-body journal-body-raw hidden" data-testid="journal-body-raw">${highlightJson(resBodyRaw)}</pre>
                      <div class="code-block-mini code-block-body journal-body-decoded" data-body-owner="res" data-req-id="${req.id}" data-b64-decoded="true" data-testid="journal-body-decoded">${resBodyDecodedHtml}</div>
                    </div>
                  ` : `
                    <div class="code-block-mini code-block-body" data-body-owner="res" data-req-id="${req.id}">${resBodyHtml}</div>
                  `}
                </div>
              </div>
            </div>
          </div>
        </td>
      </tr>
    `;
  }
  return html;
}

/** @returns {void} */
function updateCountDisplay() {
  if (!elements.journalFilteredCount) return;
  const { shown, filtered: total, total: overallTotal } = requestJournal.getVisibleStats();
  if (total === overallTotal) {
    elements.journalFilteredCount.textContent = total > shown
      ? `Showing ${shown} of ${total}`
      : `Showing ${total} of ${total}`;
  } else {
    elements.journalFilteredCount.textContent = total > shown
      ? `Showing ${shown} of ${total} matching (${overallTotal} total)`
      : `Showing ${total} of ${total} matching (${overallTotal} total)`;
  }
}

/** @returns {void} */
function appendMoreRows() {
  const nextBatch = requestJournal.nextVisibleBatch(50);
  if (nextBatch.length === 0) return;

  lastJournalRenderKey = '';
  const tempTbody = document.createElement('tbody');
  tempTbody.innerHTML = nextBatch.map(req => buildRowHtml(req)).join('');
  while (tempTbody.firstChild) {
    elements.journalList.appendChild(tempTbody.firstChild);
  }
  updateCountDisplay();
}

/** @returns {void} */
function setupLazyScroll() {
  if (scrollListenerAttached) return;
  const container = (elements.journalTable && elements.journalTable.closest('.table-container'))
    || (elements.journalList && elements.journalList.closest('.table-container'))
    || document.querySelector('#tab-journal .table-container');
  if (!container) return;
  scrollListenerAttached = true;
  container.addEventListener('scroll', () => {
    if (container.scrollTop + container.clientHeight >= container.scrollHeight - 80) {
      appendMoreRows();
    }
  });
}

/**
 * @param {!Object} req
 * @param {!Object=} options
 * @returns {!Object}
 */
export function buildSnapshotStubMapping(req, options = {}) {
  const project = (req.stubMapping && req.stubMapping.metadata && req.stubMapping.metadata.project) || 'Recorded Traffic';
  const status = (req.response && req.response.status) || (req.responseDefinition && req.responseDefinition.status) || 200;
  const rawResBody = (req.response && (req.response.body || req.response.base64Body))
    || (req.responseDefinition && (req.responseDefinition.body || req.responseDefinition.base64Body)) || '';
  const headers = (req.response && req.response.headers) || (req.responseDefinition && req.responseDefinition.headers) || {};

  const method = req.request ? req.request.method : 'POST';
  const url = req.request ? req.request.url : '/';

  const requestMatch = {
    method: method,
    url: url
  };

  const rawBody = req.request && (req.request.body || req.request.bodyAsBase64);
  if (rawBody) {
    const normalizedJson = normalizeJsonPayload(rawBody);
    if (normalizedJson !== null) {
      const jsonPathPatterns = buildJsonPathBodyPatterns(normalizedJson);
      if (options.useEqualToJson || jsonPathPatterns.length === 0) {
        requestMatch.bodyPatterns = [{
          equalToJson: stripIgnoredProperties(normalizedJson),
          ignoreArrayOrder: true,
          ignoreExtraElements: true
        }];
      } else {
        requestMatch.bodyPatterns = jsonPathPatterns;
      }
    } else if (req.request.body) {
      requestMatch.bodyPatterns = [{ equalTo: req.request.body }];
    } else {
      requestMatch.bodyPatterns = [{ binaryEqualTo: req.request.bodyAsBase64 }];
    }
  }

  let finalResBody = '';
  const normalizedResJson = normalizeJsonPayload(rawResBody);
  if (normalizedResJson !== null) {
    finalResBody = JSON.stringify(normalizedResJson, null, 2);
  } else if (typeof rawResBody === 'string') {
    finalResBody = rawResBody;
  } else if (rawResBody) {
    finalResBody = JSON.stringify(rawResBody, null, 2);
  }

  return {
    name: `[SNAPSHOT ${method} ${status}] ${url}`,
    priority: 100,
    request: requestMatch,
    response: {
      status: status,
      headers: headers,
      body: finalResBody
    },
    metadata: {
      source: 'recorded-proxy',
      project: project,
      mode: 'static',
      recordedAt: new Date().toISOString()
    }
  };
}

/** @returns {void} */
function setupEventDelegation() {
  if (eventsDelegated || !elements.journalList) return;
  eventsDelegated = true;

  elements.journalList.addEventListener('click', async (e) => {
    const sourceBtn = e.target.closest('.btn-journal-filter-source');
    if (sourceBtn) {
      e.stopPropagation();
      const sourceVal = sourceBtn.getAttribute('data-source') || '';
      const sourceHost = sourceBtn.getAttribute('data-source-host') || '';
      const sourceIp = sourceBtn.getAttribute('data-source-ip') || '';
      const shortHost = sourceHost ? sourceHost.split('.')[0] : '';
      const chipLabel = (shortHost && sourceIp) ? `${shortHost} (${sourceIp})` : sourceVal;
      if (elements.journalSearch) {
        elements.journalSearch.value = sourceVal;
      }
      if (elements.journalContextBanner) {
        elements.journalContextBanner.classList.remove('hidden');
        if (elements.journalFilterChipText) {
          elements.journalFilterChipText.textContent = `Source: ${chipLabel}`;
        }
      }
      renderJournal();
      setRoute('journal', { q: sourceVal }, true);
      if (loadJournalFn) loadJournalFn();
      else loadJournal();
      return;
    }

    const toggleBodyBtn = e.target.closest('.btn-journal-toggle-body');
    if (toggleBodyBtn) {
      e.stopPropagation();
      const targetId = toggleBodyBtn.getAttribute('data-target');
      const targetEl = document.getElementById(targetId);
      if (targetEl) {
        const isHidden = targetEl.classList.toggle('hidden');
        toggleBodyBtn.title = isHidden ? 'Click to expand' : 'Click to collapse';
      }
      return;
    }

    const nestedToggleBtn = e.target.closest('.btn-nested-toggle');
    if (nestedToggleBtn) {
      e.stopPropagation();
      const block = nestedToggleBtn.closest('.nested-payload-block');
      if (block) {
        const isCollapsed = block.classList.toggle('collapsed');
        const body = block.querySelector(':scope > .nested-payload-body');
        if (body) body.classList.toggle('hidden', isCollapsed);
        nestedToggleBtn.textContent = isCollapsed ? '▸' : '▾';
        nestedToggleBtn.setAttribute('aria-expanded', String(!isCollapsed));
      }
      return;
    }

    const resolveJournalNestedContext = (btn) => {
      const block = btn.closest('.nested-payload-block');
      const host = btn.closest('[data-body-owner]');
      if (!block || !host) return null;
      const owner = host.getAttribute('data-body-owner');
      const reqId = host.getAttribute('data-req-id');
      const isDecoded = host.getAttribute('data-b64-decoded') === 'true';
      const req = requestJournal.findById(reqId);
      if (!req) return null;
      const rawBody = owner === 'req'
        ? ((req.request && (req.request.body || req.request.bodyAsBase64)) || '')
        : ((req.response && (req.response.body || req.response.base64Body))
          || (req.responseDefinition && (req.responseDefinition.body || req.responseDefinition.base64Body)) || '');
      const text = isDecoded ? decodeBase64Payload(rawBody).decodedFormatted : rawBody;
      const headers = owner === 'req'
        ? (req.request && req.request.headers) || {}
        : (req.response && req.response.headers) || (req.responseDefinition && req.responseDefinition.headers) || {};
      return { block, owner, reqId, req, text, headers };
    };

    const nestedCopyBtn = e.target.closest('.btn-nested-copy');
    if (nestedCopyBtn) {
      e.stopPropagation();
      const ctx = resolveJournalNestedContext(nestedCopyBtn);
      if (ctx) {
        const nodeId = nestedCopyBtn.getAttribute('data-node-id');
        const collected = collectSegmentsAndNodes(ctx.text, 5, ctx.headers);
        const chain = nodeId ? collected.nodeMap.get(nodeId) : null;
        const node = chain && chain.length > 0 ? chain[chain.length - 1] : null;
        const copyText = node
          ? (node.unescapedValue ?? node.formattedValue ?? '')
          : (ctx.block.querySelector('.nested-payload-code')?.textContent || '');
        if (navigator.clipboard && navigator.clipboard.writeText) {
          navigator.clipboard.writeText(copyText).catch(() => {});
        }
        nestedCopyBtn.textContent = '✅ Copied!';
        showToast('Payload copied to clipboard', { type: 'success' });
        setTimeout(() => { nestedCopyBtn.textContent = '📋 Copy'; }, 1500);
      }
      return;
    }

    const nestedOpenBtn = e.target.closest('.btn-nested-open-workspace');
    if (nestedOpenBtn) {
      e.stopPropagation();
      const ctx = resolveJournalNestedContext(nestedOpenBtn);
      if (ctx) {
        openDocumentWorkspace({
          title: `Journal ${ctx.owner === 'req' ? 'Request' : 'Response'}: ${(ctx.req.request && ctx.req.request.url) || ctx.reqId}`,
          text: ctx.text,
          format: detectFormat(ctx.text),
          headers: ctx.headers,
          editable: false,
          initialSectionPath: ctx.block.getAttribute('data-node-path') || null
        });
      }
      return;
    }

    const topLensBtn = e.target.closest('.btn-journal-top-lens') || e.target.closest('.btn-journal-maximize');
    if (topLensBtn) {
      e.stopPropagation();
      const type = topLensBtn.getAttribute('data-type');
      const reqId = topLensBtn.getAttribute('data-id');
      const req = requestJournal.findById(reqId);
      if (req) {
        const bodyRaw = type === 'req'
          ? ((req.request && (req.request.body || req.request.bodyAsBase64)) || '')
          : ((req.response && (req.response.body || req.response.base64Body)) || (req.responseDefinition && (req.responseDefinition.body || req.responseDefinition.base64Body)) || '');
        const headers = type === 'req'
          ? (req.request && req.request.headers) || {}
          : (req.response && req.response.headers) || (req.responseDefinition && req.responseDefinition.headers) || {};
        if (bodyRaw) {
          const fmt = detectFormat(bodyRaw);
          openDocumentWorkspace({
            title: `Journal ${type === 'req' ? 'Request' : 'Response'}: ${(req.request && req.request.url) || reqId}`,
            text: bodyRaw,
            format: fmt,
            headers,
            editable: false
          });
        }
      }
      return;
    }

    const toTesterBtn = e.target.closest('.btn-journal-to-tester');
    if (toTesterBtn) {
      e.stopPropagation();
      const targetId = toTesterBtn.getAttribute('data-id') || (toTesterBtn.dataset && toTesterBtn.dataset.id);
      const req = await ensureFullRequest(targetId);
      if (req && req.request) {
        const reqHeaders = req.request.headers || {};
        const url = req.request.url || '';
        const casualService = getHeader(reqHeaders, 'x-casual-service')
          || (url.startsWith('/__casual/services/') ? url.substring('/__casual/services/'.length) : null);
        const isCasual = Boolean(casualService);

        if (isCasual) {
          const rawBufferType = String(getHeader(reqHeaders, 'x-casual-buffer-type') || 'JSON');
          populateCasualTester({
            service: String(casualService),
            payload: req.request.body || '',
            bufferType: rawBufferType,
            headers: req.request.headers || {},
            switchTab: true
          });
          return;
        }

        if (elements.testerMethod) elements.testerMethod.value = req.request.method || 'GET';
        if (elements.testerUrl) elements.testerUrl.value = req.request.url || '/';
        const headerLines = [];
        if (req.request.headers) {
          const skip = new Set(['host', 'content-length', 'connection', 'user-agent', 'accept-encoding']);
          for (const [k, v] of Object.entries(req.request.headers)) {
            if (!skip.has(k.toLowerCase())) {
              headerLines.push(`${k}: ${v}`);
            }
          }
        }
        if (elements.testerHeaders) elements.testerHeaders.value = headerLines.join('\n');
        if (elements.testerBody) elements.testerBody.value = req.request.body || '';
        if (uiActions.setTesterRequestPayload) {
          uiActions.setTesterRequestPayload(req.request.body || '');
        }
        activateTab('tab-tester', false);
        updateTesterRoute(false);
      }
      return;
    }

    const copyCurlBtn = e.target.closest('.btn-journal-copy-curl');
    if (copyCurlBtn) {
      e.stopPropagation();
      const targetId = copyCurlBtn.getAttribute('data-id') || (copyCurlBtn.dataset && copyCurlBtn.dataset.id);
      const req = await ensureFullRequest(targetId);
      if (req && req.request) {
        const cmd = generateCurl(req.request.method || 'GET', req.request.url || '/', req.request.headers || {}, req.request.body || '');
        if (navigator.clipboard && navigator.clipboard.writeText) {
          navigator.clipboard.writeText(cmd).catch(() => {});
        }
        copyCurlBtn.textContent = '✅ Copied!';
        setTimeout(() => copyCurlBtn.textContent = '📋 Copy cURL', 1500);
      }
      return;
    }

    const copyJavaBtn = e.target.closest('.btn-journal-copy-java');
    if (copyJavaBtn) {
      e.stopPropagation();
      const targetId = copyJavaBtn.getAttribute('data-id') || (copyJavaBtn.dataset && copyJavaBtn.dataset.id);
      const req = await ensureFullRequest(targetId);
      if (req && req.request) {
        const status = (req.response && req.response.status) || (req.responseDefinition && req.responseDefinition.status) || 200;
        const resBody = (req.response && req.response.body) || (req.responseDefinition && req.responseDefinition.body) || '';
        const resHeaders = (req.response && req.response.headers) || (req.responseDefinition && req.responseDefinition.headers) || {};
        const syntheticStub = {
          request: {
            method: req.request.method || 'GET',
            url: req.request.url || '/',
            bodyPatterns: req.request.body ? [{ equalToJson: req.request.body }] : undefined
          },
          response: {
            status,
            headers: { 'Content-Type': getHeader(resHeaders, 'content-type') || 'application/json' },
            body: typeof resBody === 'string' ? resBody : JSON.stringify(resBody)
          }
        };
        const snippet = generateJavaStubFor(syntheticStub);
        if (navigator.clipboard && navigator.clipboard.writeText) {
          navigator.clipboard.writeText(snippet).catch(() => {});
        }
        copyJavaBtn.textContent = '✅ Copied!';
        setTimeout(() => copyJavaBtn.textContent = '☕ Copy Java', 1500);
      }
      return;
    }

    const inspectStubBtn = e.target.closest('.btn-journal-inspect-stub');
    if (inspectStubBtn) {
      e.stopPropagation();
      const stubId = inspectStubBtn.getAttribute('data-stub-id');
      if (stubId) {
        const found = state.currentStubs.find(s => s.id === stubId);
        activateTab('tab-stubs', false);
        if (found && uiActions.selectStub) {
          uiActions.selectStub(found, true);
        }
      }
      return;
    }

    const createStubBtn = e.target.closest('.btn-create-stub-from-req');
    if (createStubBtn) {
      e.stopPropagation();
      const targetId = createStubBtn.getAttribute('data-id') || (createStubBtn.dataset && createStubBtn.dataset.id);
      const req = await ensureFullRequest(targetId);
      if (req && req.request) {
        openStubEditorFromRequest(req.request);
      }
      return;
    }

    const copyReqBtn = e.target.closest('.btn-copy-req');
    if (copyReqBtn) {
      e.stopPropagation();
      const targetId = copyReqBtn.getAttribute('data-id') || (copyReqBtn.dataset && copyReqBtn.dataset.id);
      const req = await ensureFullRequest(targetId);
      if (req) {
        if (navigator.clipboard && navigator.clipboard.writeText) {
          navigator.clipboard.writeText(JSON.stringify(req.request, null, 2)).catch(() => {});
        }
        copyReqBtn.textContent = '✅ Copied!';
        setTimeout(() => copyReqBtn.textContent = '📋 Copy Request', 1500);
      }
      return;
    }

    const copyRespBtn = e.target.closest('.btn-copy-resp');
    if (copyRespBtn) {
      e.stopPropagation();
      const targetId = copyRespBtn.getAttribute('data-id') || (copyRespBtn.dataset && copyRespBtn.dataset.id);
      const req = await ensureFullRequest(targetId);
      if (req) {
        if (navigator.clipboard && navigator.clipboard.writeText) {
          navigator.clipboard.writeText(JSON.stringify(req.response || req.responseDefinition, null, 2)).catch(() => {});
        }
        copyRespBtn.textContent = '✅ Copied!';
        setTimeout(() => copyRespBtn.textContent = '📋 Copy Response', 1500);
      }
      return;
    }

    const b64ToggleBtn = e.target.closest('.btn-b64-toggle');
    if (b64ToggleBtn) {
      e.stopPropagation();
      const view = b64ToggleBtn.getAttribute('data-view');
      const targetId = b64ToggleBtn.getAttribute('data-target');
      const container = document.getElementById(targetId);
      if (!container) return;

      const parentControls = b64ToggleBtn.closest('.journal-b64-controls');
      if (parentControls) {
        parentControls.querySelectorAll('.btn-b64-toggle').forEach(btn => {
          btn.classList.toggle('active', btn === b64ToggleBtn);
        });
      }

      container.setAttribute('data-active-view', view);
      const rawEl = container.querySelector('.journal-body-raw');
      const decodedEl = container.querySelector('.journal-body-decoded');

      if (view === 'raw') {
        if (rawEl) rawEl.classList.remove('hidden');
        if (decodedEl) decodedEl.classList.add('hidden');
      } else {
        if (rawEl) rawEl.classList.add('hidden');
        if (decodedEl) decodedEl.classList.remove('hidden');
      }
      return;
    }

    const copyBodyBtn = e.target.closest('.btn-copy-body');
    if (copyBodyBtn) {
      e.stopPropagation();
      const targetId = copyBodyBtn.getAttribute('data-target');
      const container = document.getElementById(targetId);
      if (container) {
        const activeView = container.getAttribute('data-active-view') || 'decoded';
        const activeEl = container.querySelector(activeView === 'raw' ? '.journal-body-raw' : '.journal-body-decoded');
        let textToCopy = activeEl ? (activeEl.textContent || '') : '';
        if (targetId && (targetId.startsWith('req-body-') || targetId.startsWith('res-body-'))) {
          const isReq = targetId.startsWith('req-body-');
          const reqId = targetId.slice(isReq ? 'req-body-'.length : 'res-body-'.length);
          const req = requestJournal.findById(reqId);
          if (req) {
            const rawBody = isReq
              ? ((req.request && (req.request.body || req.request.bodyAsBase64)) || '')
              : ((req.response && (req.response.body || req.response.base64Body))
                || (req.responseDefinition && (req.responseDefinition.body || req.responseDefinition.base64Body)) || '');
            textToCopy = activeView === 'raw' ? rawBody : decodeBase64Payload(rawBody).decodedFormatted;
          }
        }
        if (navigator.clipboard && navigator.clipboard.writeText) {
          navigator.clipboard.writeText(textToCopy).catch(() => {});
        }
        copyBodyBtn.textContent = '✅ Copied!';
        showToast('Body copied to clipboard', { type: 'success' });
        setTimeout(() => {
          copyBodyBtn.textContent = '📋 Copy Body';
        }, 1500);
      }
      return;
    }

    const snapshotBtn = e.target.closest('.btn-snapshot-req');
    if (snapshotBtn) {
      e.stopPropagation();
      const targetId = snapshotBtn.getAttribute('data-id') || (snapshotBtn.dataset && snapshotBtn.dataset.id);
      if (!targetId) return;

      const targetProject = 'Recorded Traffic';

      if (getCapabilities(state).lifecycle) {
        try {
          const template = await getSnapshotStubTemplate(targetId, targetProject, loadExcludedJsonPaths());
          openStubEditor(template, false, 'Snapshot Stub from Journal');
          return;
        } catch (err) {
          console.warn('Failed to fetch snapshot template from backend, using local fallback:', err);
        }
      }

      const req = await ensureFullRequest(targetId);
      if (!req) return;

      const stubData = buildSnapshotStubMapping(req);
      openStubEditor(stubData, false, 'Snapshot Stub from Journal');
      return;
    }

    const row = e.target.closest('.journal-row');
    if (row && !e.target.closest('button')) {
      const reqId = row.getAttribute('data-request-id') || (row.dataset && row.dataset.requestId);
      toggleJournalDetail(reqId, true);
    }
  });
}

/**
 * @param {boolean=} resetLimit
 * @returns {void}
 */
export function renderJournal(resetLimit = true) {
  setupEventDelegation();
  setupLazyScroll();

  const filter = (elements.journalSearch ? elements.journalSearch.value : '').trim();
  const unmatchedOnly = elements.filterUnmatchedOnly ? elements.filterUnmatchedOnly.checked : false;
  const verdictFilter = state.journalVerdictFilter || 'all';
  const protocolFilter = state.journalProtocolFilter || 'all';
  const sinceMs = state.journalSince ? new Date(state.journalSince).getTime() : null;
  const untilMs = state.journalUntil ? new Date(state.journalUntil).getTime() : null;

  requestJournal.query({
    search: filter,
    unmatchedOnly,
    verdictFilter,
    protocolFilter,
    since: state.journalSince,
    until: state.journalUntil
  });

  const proxiedFiltered = requestJournal.getFilteredProxied();
  if (elements.journalProxiedCount) {
    elements.journalProxiedCount.textContent = proxiedFiltered.length;
  }
  if (elements.btnJournalSnapshotFiltered) {
    if (!getCapabilities(state).lifecycle) {
      elements.btnJournalSnapshotFiltered.disabled = true;
      elements.btnJournalSnapshotFiltered.title = 'Batch snapshotting requires wiremock-extension-ui lifecycle endpoint';
    } else {
      elements.btnJournalSnapshotFiltered.disabled = proxiedFiltered.length === 0;
      elements.btnJournalSnapshotFiltered.title = proxiedFiltered.length > 0
        ? `Snapshot ${proxiedFiltered.length} proxied request(s) into disabled stubs (priority 100)`
        : 'No proxied requests match the active filter';
    }
  }

  if (resetLimit) {
    requestJournal.resetVisibleWindow(50);
  }

  const total = requestJournal.getLastFiltered().length;
  const itemsToRender = requestJournal.getVisibleSlice();

  updateCountDisplay();

  if (total === 0) {
    let emptyMsg;
    if (unmatchedOnly || verdictFilter === 'unmatched') {
      emptyMsg = 'No unmatched requests recorded.';
    } else if (filter || verdictFilter !== 'all' || protocolFilter !== 'all' || sinceMs !== null || untilMs !== null) {
      emptyMsg = 'No matching requests found.';
    } else {
      emptyMsg = 'No requests recorded yet.';
    }
    const emptyKey = `empty:${emptyMsg}`;
    if (lastJournalRenderKey === emptyKey && elements.journalList.childElementCount > 0) {
      return;
    }
    lastJournalRenderKey = emptyKey;
    elements.journalList.innerHTML = `<tr><td colspan="9" class="text-center">${emptyMsg}</td></tr>`;
    return;
  }

  const expandedReq = state.expandedRequestId ? requestJournal.findById(state.expandedRequestId) : null;
  if (expandedReq && expandedReq.summaryOnly && !loadingRequestIds.has(expandedReq.id)) {
    hydrateAndRender(expandedReq.id);
  }
  const expandedState = expandedReq ? (expandedReq.summaryOnly ? 'sum' : 'full') : 'none';
  const renderKey = `${state.expandedRequestId || ''}:${expandedState}|${itemsToRender.map(req => req.id).join(',')}`;
  if (lastJournalRenderKey === renderKey && elements.journalList.childElementCount > 0) {
    return;
  }
  lastJournalRenderKey = renderKey;
  elements.journalList.innerHTML = itemsToRender.map(req => buildRowHtml(req)).join('');
}

/** @returns {!Array<!Object>} */
export function getFilteredProxiedRequests() {
  return requestJournal.getFilteredProxied();
}

/** @returns {void} */
export function setupJournalAutoRefresh() {
  if (elements.journalAutoRefresh && elements.journalAutoRefresh.checked) {
    if (!journalAutoRefreshTimer) {
      journalAutoRefreshTimer = setInterval(() => {
        if (loadJournalFn) loadJournalFn();
      }, 3000);
    }
  } else {
    if (journalAutoRefreshTimer) {
      clearInterval(journalAutoRefreshTimer);
      journalAutoRefreshTimer = null;
    }
  }
}

/** @returns {void} */
export function initJournalTab() {
  ['all', 'proxied', 'stub', 'unmatched'].forEach(verdict => {
    const btn = document.getElementById(`btn-journal-verdict-${verdict}`);
    if (btn) {
      btn.addEventListener('click', () => {
        document.querySelectorAll('.journal-verdict-pill').forEach(p => p.classList.remove('active'));
        btn.classList.add('active');
        dispatch({ type: 'SET_JOURNAL_VERDICT_FILTER', verdict });
        const wasUnmatched = elements.filterUnmatchedOnly && elements.filterUnmatchedOnly.checked;
        const isNowUnmatched = (verdict === 'unmatched');
        if (elements.filterUnmatchedOnly) {
          elements.filterUnmatchedOnly.checked = isNowUnmatched;
        }
        renderJournal();
        loadJournal();
        setRoute('journal', { unmatched: isNowUnmatched ? 'true' : null }, true);
      });
    }
  });

  ['all', 'http', 'kafka', 'amqp', 'casual'].forEach(proto => {
    const btn = document.getElementById(`btn-journal-proto-${proto}`);
    if (btn) {
      btn.addEventListener('click', () => {
        document.querySelectorAll('.journal-protocol-pill').forEach(p => p.classList.remove('active'));
        btn.classList.add('active');
        dispatch({ type: 'SET_JOURNAL_PROTOCOL_FILTER', protocol: proto });
        renderJournal();
        setRoute('journal', { proto: proto !== 'all' ? proto : null }, true);
      });
    }
  });

  if (elements.filterUnmatchedOnly) {
    elements.filterUnmatchedOnly.addEventListener('change', () => {
      const isChecked = elements.filterUnmatchedOnly.checked;
      dispatch({ type: 'SET_JOURNAL_VERDICT_FILTER', verdict: isChecked ? 'unmatched' : 'all' });
      document.querySelectorAll('.journal-verdict-pill').forEach(p => p.classList.remove('active'));
      const activeBtn = document.getElementById(isChecked ? 'btn-journal-verdict-unmatched' : 'btn-journal-verdict-all');
      if (activeBtn) activeBtn.classList.add('active');
      renderJournal();
      loadJournal();
      setRoute('journal', { unmatched: isChecked ? 'true' : null }, true);
    });
  }

  if (elements.journalSearch) {
    elements.journalSearch.addEventListener('input', () => {
      renderJournal();
      setRoute('journal', { q: elements.journalSearch.value.trim() }, true);
    });
    elements.journalSearch.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') {
        e.preventDefault();
        loadJournal();
      }
    });
  }

  if (elements.journalTimeRange) {
    elements.journalTimeRange.addEventListener('change', () => {
      const range = elements.journalTimeRange.value;
      const now = Date.now();
      if (range === 'custom') {
        if (elements.journalCustomTime) elements.journalCustomTime.classList.remove('hidden');
        return;
      }
      if (elements.journalCustomTime) elements.journalCustomTime.classList.add('hidden');
      let since = null;
      if (range === '5m') {
        since = new Date(now - 5 * 60 * 1000).toISOString();
      } else if (range === '15m') {
        since = new Date(now - 15 * 60 * 1000).toISOString();
      } else if (range === '1h') {
        since = new Date(now - 60 * 60 * 1000).toISOString();
      } else if (range === '24h') {
        since = new Date(now - 24 * 60 * 60 * 1000).toISOString();
      }
      dispatch({ type: 'SET_JOURNAL_TIME_RANGE', since, until: null });
      renderJournal();
      loadJournal();
    });
  }

  if (elements.journalTimeSince) {
    const applySince = () => {
      const since = elements.journalTimeSince.value
        ? new Date(elements.journalTimeSince.value).toISOString()
        : null;
      dispatch({ type: 'SET_JOURNAL_TIME_RANGE', since });
      renderJournal();
      loadJournal();
    };
    elements.journalTimeSince.addEventListener('change', applySince);
    elements.journalTimeSince.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') {
        e.preventDefault();
        applySince();
      }
    });
  }

  if (elements.journalTimeUntil) {
    const applyUntil = () => {
      const until = elements.journalTimeUntil.value
        ? new Date(elements.journalTimeUntil.value).toISOString()
        : null;
      dispatch({ type: 'SET_JOURNAL_TIME_RANGE', until });
      renderJournal();
      loadJournal();
    };
    elements.journalTimeUntil.addEventListener('change', applyUntil);
    elements.journalTimeUntil.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') {
        e.preventDefault();
        applyUntil();
      }
    });
  }

  if (elements.btnJournalSnapshotFiltered) {
    elements.btnJournalSnapshotFiltered.addEventListener('click', async () => {
      const proxiedReqs = getFilteredProxiedRequests();
      if (!proxiedReqs || proxiedReqs.length === 0) return;
      const count = proxiedReqs.length;
      const targetProject = 'Recorded Traffic';

      elements.btnJournalSnapshotFiltered.disabled = true;
      const origText = elements.btnJournalSnapshotFiltered.innerHTML;
      elements.btnJournalSnapshotFiltered.textContent = '⏳ Snapshotting...';

      try {
        const requestIds = proxiedReqs.map(r => r.id);
        if (getCapabilities(state).lifecycle) {
          await snapshotFilteredRecordings(requestIds, targetProject, false, loadExcludedJsonPaths());
        } else {
          for (const req of proxiedReqs) {
            const status = (req.response && req.response.status) || (req.responseDefinition && req.responseDefinition.status) || 200;
            const resBody = (req.response && req.response.body) || (req.responseDefinition && req.responseDefinition.body) || '';
            await doFetch('/__admin/mappings', {
              method: 'POST',
              headers: { 'Content-Type': 'application/json' },
              body: JSON.stringify({
                name: `[RECORDED ${req.request.method} ${status}] ${req.request.url}`,
                priority: 5,
                request: { method: req.request.method, url: req.request.url },
                response: { status, body: resBody },
                metadata: { source: 'recorded-proxy', project: targetProject, mode: 'static' }
              })
            });
          }
        }
        if (uiActions.loadData) await uiActions.loadData();
        elements.btnJournalSnapshotFiltered.textContent = `✅ Snapshotted ${count}!`;
        setTimeout(() => {
          elements.btnJournalSnapshotFiltered.innerHTML = origText;
          renderJournal();
        }, 2000);
      } catch (err) {
        showToast('Failed to snapshot recordings: ' + err.message, { type: 'error' });
        elements.btnJournalSnapshotFiltered.innerHTML = origText;
        renderJournal();
      }
    });
  }

  if (elements.journalLimitInput) {
    const handleLimitChange = () => {
      const val = parseInt(elements.journalLimitInput.value, 10);
      dispatch({ type: 'SET_JOURNAL_LIMIT', limit: val });
      elements.journalLimitInput.value = state.journalLimit;
      loadJournal();
    };
    elements.journalLimitInput.addEventListener('change', handleLimitChange);
    elements.journalLimitInput.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') {
        e.preventDefault();
        handleLimitChange();
      }
    });
  }

  if (elements.journalAutoRefresh) {
    elements.journalAutoRefresh.addEventListener('change', setupJournalAutoRefresh);
  }

  if (elements.btnRefreshJournal) {
    elements.btnRefreshJournal.addEventListener('click', () => {
      elements.btnRefreshJournal.disabled = true;
      loadJournal().finally(() => {
        elements.btnRefreshJournal.disabled = false;
      });
    });
  }

  if (elements.btnResetJournal) {
    elements.btnResetJournal.addEventListener('click', async () => {
      const outcome = await confirmDialog({
        title: 'Clear Request Journal',
        message: 'Are you sure you want to clear the request journal?',
        confirmLabel: 'Clear Journal',
        cancelLabel: 'Cancel',
        danger: true
      });
      if (outcome !== 'confirm') return;
      doFetch('/__admin/requests', { method: 'DELETE' })
        .then(() => {
          loadJournal();
          showToast('Request journal cleared', { type: 'success' });
        })
        .catch(err => showToast('Failed to clear journal: ' + err.message, { type: 'error' }));
    });
  }

  if (elements.btnJournalClearStubFilter) {
    elements.btnJournalClearStubFilter.addEventListener('click', () => {
      if (elements.journalSearch) {
        elements.journalSearch.value = '';
      }
      if (elements.journalContextBanner) {
        elements.journalContextBanner.classList.add('hidden');
      }
      renderJournal();
      setRoute('journal', {}, false);
      loadJournal();
    });
  }
}

registerUiActions({ renderJournal });


