/**
 * Pure Functional Core: Stub URL, project/API grouping, and stateful model normalization helpers.
 * Zero DOM, zero window/document/fetch/localStorage/Date.now() access.
 */

/**
 * Extracts the best display URL/path from a WireMock stub request pattern.
 * @param {?Object<string, *>} req
 * @return {string}
 */
export function getStubUrl(req) {
  if (!req) return '/';
  return String(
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
 * Extracts a logical base path segment for grouping unlabelled stubs.
 * @param {string} path
 * @return {string}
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
 * Resolves the project name for a stub from metadata or URL base segment heuristic.
 * @param {!Object<string, *>} stub
 * @return {string}
 */
export function getStubProject(stub) {
  if (stub.metadata && stub.metadata.project) {
    return String(stub.metadata.project);
  }
  const url = getStubUrl(/** @type {?Object<string, *>} */ (stub.request || null));
  const base = extractBaseSegment(url);
  return base ? `api-${base}` : 'Ungrouped';
}

/**
 * Resolves the API label for a stub from metadata or tags.
 * @param {!Object<string, *>} stub
 * @return {string}
 */
export function getStubApi(stub) {
  if (stub.metadata && stub.metadata.api) {
    return String(stub.metadata.api);
  }
  if (stub.metadata && Array.isArray(stub.metadata.tags) && stub.metadata.tags.length > 0) {
    return String(stub.metadata.tags[0]);
  }
  return 'General';
}

/**
 * Normalizes stateful model rules into unified stub representations.
 * @param {!Array<!Object<string, *>>} models
 * @return {!Array<!Object<string, *>>}
 */
export function normalizeStatefulModelsToStubs(models) {
  if (!Array.isArray(models)) return [];
  const result = [];

  models.forEach((model) => {
    const entity = String(model.entity || 'entity');
    const rules = Array.isArray(model.rules) ? model.rules : [];

    rules.forEach((rule, ruleIdx) => {
      const method = (rule.route && rule.route.method) || 'GET';
      const path = (rule.route && rule.route.pathPattern) || `/${entity}`;
      const statusCode = (rule.response && rule.response.statusCode) || 200;
      const id = `dynamic-${entity}-${ruleIdx}`;

      const invariants = Array.isArray(rule.invariants) ? rule.invariants : [];
      const mutations = Array.isArray(rule.mutations) ? rule.mutations : [];

      result.push({
        id: id,
        isDynamic: true,
        name: `[🧠 STATEFUL] ${entity.toUpperCase()}: ${method} ${path}`,
        priority: 1,
        request: {
          method: method,
          urlPathTemplate: path
        },
        response: {
          status: statusCode
        },
        model: model,
        rule: rule,
        entity: entity,
        urlRange: `${String(path).replace(/{[^}]+}/g, '*')}`,
        invariants: invariants,
        mutations: mutations,
        metadata: {
          project: `🧠 ${entity}`,
          tags: ['dynamic', 'stateful', entity]
        }
      });
    });
  });

  return result;
}
