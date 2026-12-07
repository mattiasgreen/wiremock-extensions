/**
 * Canonical frontend domain module for WireMock stub management.
 *
 * Encapsulates:
 * - Native priority-tier classification (5 = active stub, 10 = proxy, 50 = offline guard, 100+ = parked/disabled).
 * - Authoritative store for WireMock mappings, selection state, and project derivation.
 * - Multi-token boolean query evaluation and status filtering.
 * - Pure request URL, cURL, and Java WireMock DSL generators.
 */
import { matchesStub } from './filter.js';

export const PRIORITY_ACTIVE_STUB = 5;
export const PRIORITY_ACTIVE_PROXY = 10;
export const PRIORITY_OFFLINE_GUARD = 50;
export const PRIORITY_PARKED = 100;

let catalogOriginResolver = () =>
  (typeof window !== 'undefined' && window.location && window.location.origin && window.location.origin !== 'null'
    ? window.location.origin
    : '') || 'http://localhost:8080';

/**
 * @param {function(): string} fn
 * @returns {void}
 */
export function setCatalogOriginResolver(fn) {
  if (typeof fn === 'function') {
    catalogOriginResolver = fn;
  }
}

/**
 * @param {?string|undefined} origin
 * @returns {string}
 */
function getCatalogOrigin(origin) {
  if (origin) return String(origin).replace(/\/+$/, '');
  try {
    const resolved = catalogOriginResolver ? catalogOriginResolver() : '';
    if (resolved) return String(resolved).replace(/\/+$/, '');
  } catch {
    // Ignore resolver failures and fall back to localhost
  }
  return 'http://localhost:8080';
}

/**
 * @param {?Object|undefined} stub
 * @returns {boolean}
 */
export function isStubParked(stub) {
  return Boolean(stub && typeof stub.priority === 'number' && stub.priority >= PRIORITY_PARKED);
}

/**
 * @param {?Object|undefined} stub
 * @returns {boolean}
 */
export function isProxyStub(stub) {
  return Boolean(
    (stub && stub.response && stub.response.proxyBaseUrl) ||
      (stub && stub.metadata && String(stub.metadata.mode || '').toLowerCase() === 'proxy')
  );
}

/**
 * @param {?Object|undefined} stub
 * @returns {boolean}
 */
export function isOfflineGuardStub(stub) {
  return Boolean(stub && stub.metadata && String(stub.metadata.role || '').toLowerCase() === 'offline-guard');
}

/**
 * @param {?Object|undefined} req
 * @returns {string}
 */
export function getStubUrl(req) {
  if (!req) return '/';
  return (
    req.url ||
    req.urlPath ||
    req.urlPathTemplate ||
    req.urlPattern ||
    req.urlPathPattern ||
    req.urlPathMatching ||
    '/'
  );
}

/**
 * @param {?string|undefined} path
 * @returns {string}
 */
export function extractBaseSegment(path) {
  if (!path || path === '/') return 'Root';
  const clean = path.replace(/^https?:\/\/[^/]+/, '').split('?')[0];
  const parts = clean.split('/').filter(Boolean);
  if (parts.length === 0) return 'Root';
  if (parts[0].toLowerCase() === 'api' && parts.length > 1) {
    if (/^v\d+$/i.test(parts[1]) && parts.length > 2) {
      return parts[2].toLowerCase();
    }
    return parts[1].toLowerCase();
  }
  return parts[0].toLowerCase();
}

/**
 * @param {?Object|undefined} stub
 * @returns {string}
 */
export function getStubProject(stub) {
  if (!stub) return 'Ungrouped';
  if (stub.metadata && stub.metadata.project) {
    return String(stub.metadata.project);
  }
  const url = getStubUrl(stub.request);
  const base = extractBaseSegment(url);
  return base ? `api-${base}` : 'Ungrouped';
}

/**
 * @param {?Object|undefined} stub
 * @returns {string}
 */
export function getStubApi(stub) {
  if (!stub) return 'General';
  if (stub.metadata && stub.metadata.api) {
    return String(stub.metadata.api);
  }
  if (stub.metadata && Array.isArray(stub.metadata.tags) && stub.metadata.tags.length > 0) {
    return String(stub.metadata.tags[0]);
  }
  return 'General';
}

/**
 * @param {string} method
 * @param {string} path
 * @param {!Object<string, string>=} headers
 * @param {string=} body
 * @param {?string=} origin
 * @returns {string}
 */
export function generateCurl(method, path, headers = {}, body = '', origin = null) {
  const base = getCatalogOrigin(origin);
  const cleanPath = path || '/';
  const fullUrl = cleanPath.startsWith('http') ? cleanPath : `${base}${cleanPath.startsWith('/') ? '' : '/'}${cleanPath}`;
  const parts = [`curl -X ${method || 'GET'} "${fullUrl}"`];
  for (const [k, v] of Object.entries(headers)) {
    if (v) parts.push(`-H "${k}: ${v}"`);
  }
  if (body && ['POST', 'PUT', 'PATCH', 'DELETE'].includes((method || 'GET').toUpperCase())) {
    const escapedBody = String(body).replace(/"/g, '\\"');
    parts.push(`-d "${escapedBody}"`);
  }
  return parts.join(' \\\n  ');
}

/**
 * @param {?Object} stub
 * @param {?string=} origin
 * @returns {string}
 */
export function generateCreateStubCurl(stub, origin = null) {
  if (!stub) return '';
  const base = getCatalogOrigin(origin);
  const endpoint = `${base}/__admin/mappings`;
  const jsonStr = JSON.stringify(stub, null, 2);

  return [
    `curl -X POST "${endpoint}" \\`,
    `  -H "Content-Type: application/json" \\`,
    `  --data-binary @- << 'EOF'`,
    jsonStr,
    `EOF`
  ].join('\n');
}

/**
 * @param {?Object} stub
 * @returns {string}
 */
export function generateJavaStubFor(stub) {
  if (!stub) return '';
  const req = stub.request || {};
  const res = stub.response || {};
  const method = (req.method || 'ANY').toLowerCase();
  const wmMethod = ['get', 'post', 'put', 'delete', 'patch', 'head', 'options'].includes(method) ? method : 'any';

  let urlMatcher = `urlEqualTo("${(req.url || '/').replace(/"/g, '\\"')}")`;
  if (req.urlPathTemplate) {
    urlMatcher = `urlPathTemplate("${req.urlPathTemplate.replace(/"/g, '\\"')}")`;
  } else if (req.urlPattern || req.urlPathPattern || req.urlPathMatching) {
    const pat = req.urlPattern || req.urlPathPattern || req.urlPathMatching;
    urlMatcher = `urlMatching("${pat.replace(/\\/g, '\\\\').replace(/"/g, '\\"')}")`;
  } else if (req.urlPath) {
    urlMatcher = `urlPathEqualTo("${req.urlPath.replace(/"/g, '\\"')}")`;
  }

  const lines = [`stubFor(${wmMethod}(${urlMatcher})`];
  if (stub.name) {
    lines.push(`    .withName("${String(stub.name).replace(/"/g, '\\"')}")`);
  }
  if (stub.priority && stub.priority !== 5) {
    lines.push(`    .atPriority(${stub.priority})`);
  }
  if (req.headers) {
    for (const [k, v] of Object.entries(req.headers)) {
      const val = v.equalTo || v.contains || v.matches || '';
      const op = v.contains ? 'containing' : (v.matches ? 'matching' : 'equalTo');
      if (val) {
        lines.push(`    .withHeader("${k.replace(/"/g, '\\"')}", ${op}("${String(val).replace(/"/g, '\\"')}"))`);
      }
    }
  }
  if (req.bodyPatterns && req.bodyPatterns.length > 0) {
    req.bodyPatterns.forEach(bp => {
      if (bp.equalToJson) {
        const jsonStr = typeof bp.equalToJson === 'string' ? bp.equalToJson : JSON.stringify(bp.equalToJson);
        lines.push(`    .withRequestBody(equalToJson("${jsonStr.replace(/\\/g, '\\\\').replace(/"/g, '\\"')}", true, true))`);
      } else if (bp.contains) {
        lines.push(`    .withRequestBody(containing("${String(bp.contains).replace(/"/g, '\\"')}"))`);
      } else if (bp.matchesJsonPath) {
        if (typeof bp.matchesJsonPath === 'object' && bp.matchesJsonPath !== null) {
          const expr = bp.matchesJsonPath.expression || '';
          const sub = bp.matchesJsonPath.equalTo !== undefined ? bp.matchesJsonPath.equalTo : bp.matchesJsonPath.contains;
          if (sub !== undefined) {
            lines.push(`    .withRequestBody(matchingJsonPath("${String(expr).replace(/"/g, '\\"')}", equalTo("${String(sub).replace(/"/g, '\\"')}")))`);
          } else {
            lines.push(`    .withRequestBody(matchingJsonPath("${String(expr).replace(/"/g, '\\"')}"))`);
          }
        } else if (bp.equalTo) {
          lines.push(`    .withRequestBody(matchingJsonPath("${String(bp.matchesJsonPath).replace(/"/g, '\\"')}", equalTo("${String(bp.equalTo).replace(/"/g, '\\"')}")))`);
        } else {
          lines.push(`    .withRequestBody(matchingJsonPath("${String(bp.matchesJsonPath).replace(/"/g, '\\"')}"))`);
        }
      } else if (bp.equalTo) {
        lines.push(`    .withRequestBody(equalTo("${String(bp.equalTo).replace(/"/g, '\\"')}"))`);
      }
    });
  }

  if (res.proxyBaseUrl) {
    lines.push(`    .willReturn(aResponse().proxiedFrom("${String(res.proxyBaseUrl).replace(/"/g, '\\"')}")));`);
    return lines.join('\n');
  }

  const status = res.status || 200;
  lines.push(`    .willReturn(aResponse()`);
  lines.push(`        .withStatus(${status})`);
  if (res.headers) {
    for (const [k, v] of Object.entries(res.headers)) {
      lines.push(`        .withHeader("${k.replace(/"/g, '\\"')}", "${String(v).replace(/"/g, '\\"')}")`);
    }
  }
  const rawBody = res.jsonBody ? JSON.stringify(res.jsonBody) : (res.body || '');
  if (rawBody) {
    lines.push(`        .withBody("${String(rawBody).replace(/\\/g, '\\\\').replace(/"/g, '\\"').replace(/\r?\n/g, '\\n')}")`);
  }
  if (Array.isArray(res.transformers) && res.transformers.includes('response-template')) {
    lines.push(`        .withTransformers("response-template")`);
  }
  lines.push(`    ));`);
  return lines.join('\n');
}

export class StubCatalog {
  constructor() {
    /** @type {!Array<!Object>} */
    this._mappings = [];
    /** @type {?string} */
    this._selectedStubId = null;
    /** @type {!Set<string>} */
    this._selectedIds = new Set();
  }

  /**
   * @param {{ mappings: (!Array<!Object>|undefined), active: (!Array<!Object>|undefined), disabled: (!Array<!Object>|undefined) }=} opts
   * @returns {void}
   */
  setRawCollections({ mappings, active = [], disabled = [] } = {}) {
    if (Array.isArray(mappings)) {
      this._mappings = mappings;
    } else {
      const normalizedActive = Array.isArray(active) ? active : [];
      const normalizedDisabled = (Array.isArray(disabled) ? disabled : []).map(d => ({
        ...d,
        priority: isStubParked(d) ? d.priority : PRIORITY_PARKED
      }));
      this._mappings = [...normalizedActive, ...normalizedDisabled];
    }
  }

  /**
   * @param {!Array<!Object>} mappings
   * @returns {void}
   */
  setMappings(mappings) {
    this._mappings = Array.isArray(mappings) ? mappings : [];
  }

  /** @returns {!Array<!Object>} */
  getAll() {
    const seen = new Set();
    const result = [];
    for (const s of this._mappings) {
      if (!s) continue;
      if (s.id) {
        if (seen.has(s.id)) continue;
        seen.add(s.id);
      }
      result.push({ ...s });
    }
    return result;
  }

  /**
   * @param {?string} id
   * @returns {?Object}
   */
  getById(id) {
    if (!id) return null;
    return this.getAll().find(s => s.id === id) || null;
  }

  /**
   * @param {{ search: (string|undefined), status: (string|undefined), project: (string|undefined) }=} opts
   * @returns {!Array<!Object>}
   */
  query({ search = '', status = 'all', project = '' } = {}) {
    const filter = (search || '').trim();
    const all = this.getAll();

    return all.filter(s => {
      const isDisabled = isStubParked(s);

      if (status === 'active' && isDisabled) return false;
      if (status === 'disabled' && !isDisabled) return false;

      if (project) {
        const proj = getStubProject(s);
        if (proj !== project) return false;
      }

      if (!filter) return true;
      const url = getStubUrl(s.request);
      const proj = getStubProject(s);
      return matchesStub(s, filter, url, proj);
    });
  }

  /**
   * @param {?string=} projectFilter
   * @returns {{ all: number, active: number, disabled: number }}
   */
  getCounts(projectFilter = null) {
    let mappingList = this._mappings;

    if (projectFilter) {
      mappingList = mappingList.filter(s => getStubProject(s) === projectFilter);
    }

    const activeCount = mappingList.filter(s => !isStubParked(s)).length;
    const disabledCount = mappingList.filter(isStubParked).length;

    return {
      all: mappingList.length,
      active: activeCount,
      disabled: disabledCount
    };
  }

  /**
   * @returns {!Array<{ name: string, total: number, active: number, disabled: number }>}
   */
  getProjects() {
    const projectsMap = new Map();

    this._mappings.forEach(stub => {
      const proj = getStubProject(stub);
      const parked = isStubParked(stub);
      if (!projectsMap.has(proj)) {
        projectsMap.set(proj, { name: proj, total: 0, active: 0, disabled: 0 });
      }
      const entry = projectsMap.get(proj);
      entry.total++;
      if (parked) entry.disabled++;
      else entry.active++;
    });

    return Array.from(projectsMap.values()).sort((a, b) => a.name.localeCompare(b.name));
  }

  // Single-Stub & Bulk Selection Tracking
  /** @returns {?string} */
  getSelectedStubId() {
    return this._selectedStubId;
  }

  /**
   * @param {?string} id
   * @returns {void}
   */
  setSelectedStubId(id) {
    this._selectedStubId = id || null;
  }

  /** @returns {?Object} */
  getSelectedStub() {
    return this.getById(this._selectedStubId);
  }

  /** @returns {!Set<string>} */
  get selectedIds() {
    return this._selectedIds;
  }

  /**
   * @param {?Iterable<string>} iterable
   * @returns {void}
   */
  replaceSelectedIds(iterable) {
    this._selectedIds.clear();
    if (iterable) {
      for (const id of iterable) {
        if (id) this._selectedIds.add(id);
      }
    }
  }

  /** @returns {!Set<string>} */
  getSelectedIds() {
    return new Set(this._selectedIds);
  }

  /**
   * @param {string} id
   * @returns {boolean}
   */
  isSelected(id) {
    return this._selectedIds.has(id);
  }

  /**
   * @param {string} id
   * @returns {void}
   */
  select(id) {
    if (id) this._selectedIds.add(id);
  }

  /**
   * @param {string} id
   * @returns {void}
   */
  deselect(id) {
    if (id) this._selectedIds.delete(id);
  }

  /**
   * @param {string} id
   * @returns {boolean}
   */
  toggleSelect(id) {
    if (!id) return false;
    if (this._selectedIds.has(id)) {
      this._selectedIds.delete(id);
      return false;
    } else {
      this._selectedIds.add(id);
      return true;
    }
  }

  /**
   * @param {!Array<string>=} ids
   * @returns {void}
   */
  selectAll(ids = []) {
    ids.forEach(id => {
      if (id) this._selectedIds.add(id);
    });
  }

  /** @returns {void} */
  clearSelection() {
    this._selectedIds.clear();
  }

  /** @returns {number} */
  getSelectedCount() {
    return this._selectedIds.size;
  }
}

export const stubCatalog = new StubCatalog();
