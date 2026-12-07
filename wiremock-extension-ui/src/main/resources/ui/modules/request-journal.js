/**
 * Canonical domain model and stateful store for WireMock Request Journal entries.
 *
 * Encapsulates:
 * - Traffic verdict classification (proxied, bridged, templated stub, stub, proxy_error, unmatched).
 * - Request protocol detection (http, casual, kafka, amqp, async).
 * - Client-side filtering (search expression, verdict, protocol, unmatched-only, time window).
 * - Progressive virtual/lazy-scroll pagination window and fast lookup by request ID.
 */
import { matchesJournalEntry } from './filter.js';

/**
 * @param {?Object|undefined} headers
 * @param {string} name
 * @returns {*}
 */
export function getHeader(headers, name) {
  if (!headers) return null;
  const lower = name.toLowerCase();
  for (const [k, v] of Object.entries(headers)) {
    if (k.toLowerCase() === lower) return v;
  }
  return null;
}

/**
 * Classifies a WireMock ServeEvent into one of the core verdicts:
 * - 'proxy_error' (⚠️ PROXY_ERROR): 502 Bad Gateway or x-async-error failure
 * - 'unmatched'   (⚠️ UNMATCHED): No stub or proxy route matched (HTTP 404)
 * - 'proxied'     (🌐 PROXIED / 🔀 BRIDGED): Matched a proxyBaseUrl stub or async bridge
 * - 'stub'        (📌 STUB / 📌 STUB · TPL): Served offline by a static or templated stub
 *
 * @param {!Object} req
 * @returns {{
 *   key: string,
 *   type: string,
 *   label: string,
 *   cssClass: string,
 *   proxyUrl: (string|undefined),
 *   isTemplated: (boolean|undefined),
 *   stubDetail: string,
 *   tooltip: string
 * }}
 */
export function getRequestVerdict(req) {
  const resHeaders = (req.response && req.response.headers) || (req.responseDefinition && req.responseDefinition.headers) || {};
  const status = req.response ? req.response.status : (req.responseDefinition ? req.responseDefinition.status : 0);
  const asyncError = getHeader(resHeaders, 'x-async-error');
  if (status === 502 || Boolean(asyncError)) {
    const errorMsg = asyncError || 'Bad Gateway (502)';
    return {
      key: 'proxy_error',
      type: 'proxy_error',
      label: '⚠️ PROXY_ERROR',
      cssClass: 'pill-unmatched pill-proxy-error',
      stubDetail: `Proxy Error (502): ${errorMsg}`,
      tooltip: `Async or proxy forwarding failure (502 Bad Gateway): ${errorMsg}`
    };
  }
  if (!req.wasMatched) {
    return {
      key: 'unmatched',
      type: 'unmatched',
      label: '⚠️ UNMATCHED',
      cssClass: 'pill-unmatched',
      stubDetail: 'Unmatched (404)',
      tooltip: 'No stub or service proxy route matched this request'
    };
  }
  const proxyUrl = (req.responseDefinition && req.responseDefinition.proxyBaseUrl)
    || (req.stubMapping && req.stubMapping.response && req.stubMapping.response.proxyBaseUrl)
    || (req.stubMapping && req.stubMapping.metadata && (req.stubMapping.metadata.proxyBaseUrl || (req.stubMapping.metadata.mode === 'proxy' && req.stubMapping.metadata.targetBaseUrl)));
  const isProxyMode = Boolean(proxyUrl || (req.stubMapping && req.stubMapping.metadata && req.stubMapping.metadata.mode === 'proxy'));
  const rawName = (req.stubMapping && req.stubMapping.name)
    || (req.response && req.response.headers && req.response.headers['Matched-Stub-Name']);
  if (isProxyMode) {
    const isAsync = (req.request && req.request.url && req.request.url.startsWith('/__async/'))
      || Boolean(getHeader(resHeaders, 'x-async-protocol'))
      || Boolean(req.request && req.request.headers && getHeader(req.request.headers, 'x-async-protocol'))
      || Boolean(getHeader(resHeaders, 'x-wiremock-async-protocol'))
      || Boolean(req.request && req.request.headers && getHeader(req.request.headers, 'x-wiremock-async-protocol'));
    const isBridged = isAsync;
    const detail = proxyUrl
      ? (rawName ? `${rawName} (${isBridged ? 'Bridged' : 'Proxied'} to ${proxyUrl})` : `${isBridged ? 'Bridged' : 'Proxied'} to ${proxyUrl}`)
      : (rawName ? `${rawName} (${isBridged ? 'Bridged' : 'Proxied'})` : (isBridged ? 'Bridged' : 'Proxied'));
    return {
      key: 'proxied',
      type: 'proxied',
      label: isBridged ? '🔀 BRIDGED' : '🌐 PROXIED',
      cssClass: isBridged ? 'pill-matched pill-proxied pill-bridged' : 'pill-matched pill-proxied',
      proxyUrl: proxyUrl || 'upstream',
      stubDetail: detail,
      tooltip: isBridged
        ? `Forwarded across queue bridge to (${proxyUrl || 'upstream broker'}) — ready to Snapshot into an offline stub`
        : `Forwarded to live upstream (${proxyUrl || 'proxy route'}) — ready to Snapshot into an offline stub`
    };
  }
  const transformers = (req.stubMapping && req.stubMapping.response && req.stubMapping.response.transformers)
    || (req.responseDefinition && req.responseDefinition.transformers) || [];
  const resBody = (req.stubMapping && req.stubMapping.response && req.stubMapping.response.body) || '';
  const isTemplated = Boolean(req.stubMapping && req.stubMapping.response && req.stubMapping.response.isTemplated)
    || transformers.includes('response-template')
    || (typeof resBody === 'string' && resBody.includes('{{'));
  return {
    key: 'stub',
    type: 'stubbed',
    label: isTemplated ? '📌 STUB · TPL' : '📌 STUB',
    cssClass: 'pill-matched pill-stub pill-stubbed',
    isTemplated,
    stubDetail: rawName ? `Stub: ${rawName}` : 'Stubbed',
    tooltip: isTemplated
      ? 'Served offline by a parameterized Handlebars response-template stub'
      : 'Served offline by a static WireMock stub mapping'
  };
}

export const getRequestResolution = getRequestVerdict;

/**
 * @param {?Object|undefined} req
 * @returns {string}
 */
export function detectRequestProtocol(req) {
  const reqHeaders = (req && req.request && req.request.headers) || {};
  const url = (req && req.request && req.request.url) || '';
  const isCasual = Boolean(
    getHeader(reqHeaders, 'x-casual-service') ||
    getHeader(reqHeaders, 'x-casual-queue') ||
    url.startsWith('/__casual/')
  );
  if (isCasual) return 'casual';
  const isAsync = Boolean(
    getHeader(reqHeaders, 'x-async-channel') ||
    getHeader(reqHeaders, 'x-async-protocol') ||
    getHeader(reqHeaders, 'x-async-destination') ||
    getHeader(reqHeaders, 'x-wiremock-async-protocol') ||
    url.startsWith('/__async/')
  );
  if (isAsync) {
    const proto = (getHeader(reqHeaders, 'x-async-protocol')
      || getHeader(reqHeaders, 'x-wiremock-async-protocol')
      || (url.startsWith('/__async/') ? url.split('/')[2] : 'async') || 'async').toLowerCase();
    return proto;
  }
  return 'http';
}

export class RequestJournal {
  constructor() {
    /** @type {!Array<!Object>} */
    this._requests = [];
    /** @type {?Object} */
    this._meta = null;
    /** @type {boolean} */
    this._serverFiltered = false;
    /** @type {string} */
    this._serverQuery = '';
    /** @type {!Map<string, !Object>} */
    this._hydratedById = new Map();
    /** @type {number} */
    this._maxHydratedCache = 100;
    /** @type {!Array<!Object>} */
    this._lastFiltered = [];
    /** @type {number} */
    this._visibleCount = 50;
    /** @type {number} */
    this._pageSize = 50;
  }

  /**
   * @param {!Array<!Object>=} requests
   * @param {?Object=} meta
   * @param {boolean=} serverFiltered
   * @param {string=} serverQuery
   * @returns {void}
   */
  setRequests(requests = [], meta = null, serverFiltered = false, serverQuery = '') {
    const incoming = Array.isArray(requests) ? requests : [];
    this._requests = incoming.map(req => {
      if (req && req.id && req.summaryOnly && this._hydratedById.has(req.id)) {
        const cached = this._hydratedById.get(req.id);
        return {
          ...cached,
          sourceIp: req.sourceIp || cached.sourceIp || '',
          sourceHost: req.sourceHost || cached.sourceHost || '',
          summaryOnly: false
        };
      }
      return req;
    });
    this._meta = meta || null;
    this._serverFiltered = Boolean(serverFiltered);
    this._serverQuery = (serverQuery || '').trim();
    this._lastFiltered = [...this._requests];
    this._visibleCount = this._pageSize;
  }

  /**
   * @param {string} id
   * @param {?Object} fullEvent
   * @returns {?Object}
   */
  hydrateRequest(id, fullEvent) {
    if (!id || !fullEvent) return null;
    const existing = this.findById(id);
    const hydrated = {
      ...fullEvent,
      id: fullEvent.id || id,
      sourceIp: fullEvent.sourceIp || (existing && existing.sourceIp) || '',
      sourceHost: fullEvent.sourceHost || (existing && existing.sourceHost) || '',
      summaryOnly: false
    };
    if (this._hydratedById.has(id)) {
      this._hydratedById.delete(id);
    } else if (this._hydratedById.size >= this._maxHydratedCache) {
      const oldestKey = this._hydratedById.keys().next().value;
      if (oldestKey !== undefined) this._hydratedById.delete(oldestKey);
    }
    this._hydratedById.set(id, hydrated);

    const replaceIn = (arr) => {
      const idx = arr.findIndex(r => r && r.id === id);
      if (idx >= 0) arr[idx] = hydrated;
    };
    replaceIn(this._requests);
    replaceIn(this._lastFiltered);
    return hydrated;
  }

  /** @returns {void} */
  clearHydratedCache() {
    this._hydratedById.clear();
  }

  /** @returns {!Array<!Object>} */
  getRequests() {
    return this._requests;
  }

  /** @returns {?Object} */
  getMeta() {
    return this._meta;
  }

  /** @returns {boolean} */
  isServerFiltered() {
    return this._serverFiltered;
  }

  /** @returns {number} */
  getTotalCount() {
    return this._requests.length;
  }

  /**
   * @param {?string} id
   * @returns {(!Object|undefined)}
   */
  findById(id) {
    if (!id) return undefined;
    return this._requests.find(r => r && r.id === id);
  }

  /**
   * @param {{
   *   search: (string|undefined),
   *   unmatchedOnly: (boolean|undefined),
   *   verdictFilter: (string|undefined),
   *   protocolFilter: (string|undefined),
   *   since: (?string|undefined),
   *   until: (?string|undefined)
   * }=} opts
   * @returns {!Array<!Object>}
   */
  query({
    search = '',
    unmatchedOnly = false,
    verdictFilter = 'all',
    protocolFilter = 'all',
    since = null,
    until = null
  } = {}) {
    const filter = (search || '').trim();
    const sinceMs = since ? new Date(since).getTime() : null;
    const untilMs = until ? new Date(until).getTime() : null;

    this._lastFiltered = this._requests.filter(r => {
      const verdict = getRequestVerdict(r);
      if (unmatchedOnly && verdict.key !== 'unmatched') return false;
      if (verdictFilter !== 'all' && verdict.key !== verdictFilter) return false;
      const proto = detectRequestProtocol(r);
      if (protocolFilter !== 'all' && proto !== protocolFilter) return false;
      if (sinceMs !== null || untilMs !== null) {
        const loggedDate = r.request && r.request.loggedDate;
        if (loggedDate) {
          const t = typeof loggedDate === 'number' ? loggedDate : new Date(loggedDate).getTime();
          if (!isNaN(t)) {
            if (sinceMs !== null && t < sinceMs) return false;
            if (untilMs !== null && t > untilMs) return false;
          }
        }
      }
      if (!filter) return true;
      if (this._serverFiltered && filter === this._serverQuery) return true;
      return matchesJournalEntry(r, filter, `${verdict.key} ${verdict.type} ${verdict.label} ${proto}`);
    });
    return this._lastFiltered;
  }

  /** @returns {!Array<!Object>} */
  getLastFiltered() {
    return this._lastFiltered;
  }

  /** @returns {!Array<!Object>} */
  getFilteredProxied() {
    return (this._lastFiltered || []).filter(r => getRequestVerdict(r).key === 'proxied');
  }

  /**
   * @param {number=} pageSize
   * @returns {void}
   */
  resetVisibleWindow(pageSize = 50) {
    this._pageSize = pageSize > 0 ? pageSize : 50;
    this._visibleCount = this._pageSize;
  }

  /** @returns {!Array<!Object>} */
  getVisibleSlice() {
    return this._lastFiltered.slice(0, this._visibleCount);
  }

  /**
   * @param {number=} batchSize
   * @returns {!Array<!Object>}
   */
  nextVisibleBatch(batchSize = this._pageSize) {
    const step = batchSize > 0 ? batchSize : this._pageSize;
    if (this._visibleCount >= this._lastFiltered.length) return [];
    const nextBatch = this._lastFiltered.slice(this._visibleCount, this._visibleCount + step);
    this._visibleCount += nextBatch.length;
    return nextBatch;
  }

  /** @returns {{ shown: number, filtered: number, total: number }} */
  getVisibleStats() {
    const filtered = this._lastFiltered.length;
    const shown = Math.min(this._visibleCount, filtered);
    return {
      shown,
      filtered,
      total: this._requests.length
    };
  }
}

export const requestJournal = new RequestJournal();
