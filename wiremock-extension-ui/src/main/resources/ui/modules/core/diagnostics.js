/**
 * @fileoverview Pure anonymized diagnostics core (bounded ring-buffers + STRIDE redaction).
 * Zero browser globals, zero DOM access, zero network/storage I/O.
 */

/**
 * @typedef {{
 *   timestamp: string,
 *   type: string,
 *   detail: string
 * }}
 */
export let DiagnosticEvent;

/**
 * @typedef {{
 *   timestamp: string,
 *   source: string,
 *   message: string,
 *   stack: string
 * }}
 */
export let DiagnosticError;

/**
 * @typedef {{
 *   maxEvents: number,
 *   maxErrors: number,
 *   events: !Array<!DiagnosticEvent>,
 *   errors: !Array<!DiagnosticError>
 * }}
 */
export let DiagnosticState;

/**
 * @typedef {{
 *   commit: (string|undefined),
 *   buildTimestamp: (string|undefined),
 *   route: (string|undefined),
 *   demoMode: (boolean|undefined),
 *   userAgent: (string|undefined),
 *   generatedAt: (string|undefined)
 * }}
 */
export let DiagnosticProvenance;

/**
 * Creates a fresh bounded diagnostic ring-buffer state.
 *
 * @param {number=} maxEvents
 * @param {number=} maxErrors
 * @returns {!DiagnosticState}
 */
export function createDiagnosticState(maxEvents = 50, maxErrors = 20) {
  const safeMaxEvents = Math.max(1, Math.floor(Number(maxEvents) || 50));
  const safeMaxErrors = Math.max(1, Math.floor(Number(maxErrors) || 20));
  return {
    maxEvents: safeMaxEvents,
    maxErrors: safeMaxErrors,
    events: [],
    errors: [],
  };
}

/**
 * Strips sensitive tokens, credentials, auth/cookie/api-key headers & query params,
 * IPv4 addresses, and OS user home directory paths from arbitrary text.
 *
 * @param {*} input
 * @returns {string}
 */
export function redactText(input) {
  if (input === null || input === undefined) {
    return '';
  }
  let text = String(input);

  // Bearer and Basic credentials
  text = text.replace(/\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{4,}/gi, '$1 [REDACTED]');

  // Sensitive HTTP headers (header: value)
  text = text.replace(
    /\b(Authorization|Proxy-Authorization|Cookie|Set-Cookie|X-Api-Key|Api-Key|X-Auth-Token|X-Access-Token)\s*:\s*[^\r\n,;]+/gi,
    '$1: [REDACTED]'
  );

  // Sensitive query parameters (?key=val or &token=val)
  text = text.replace(
    /([?&](?:access_token|id_token|refresh_token|token|api_key|apikey|key|secret|password|passwd|auth|sig|signature|session)=)[^&#\s]+/gi,
    '$1[REDACTED]'
  );

  // OS user home paths (Windows and POSIX)
  text = text.replace(/[A-Za-z]:[\\/]Users[\\/][^\\/\s:'"]+/gi, '[REDACTED_HOME]');
  text = text.replace(/\/(?:Users|home)\/[^/\s:'"]+/g, '[REDACTED_HOME]');

  // IPv4 addresses
  text = text.replace(/\b(?:\d{1,3}\.){3}\d{1,3}\b/g, '[REDACTED_IP]');

  return text;
}

/**
 * Appends a redacted event into the bounded diagnostic ring buffer.
 *
 * @param {!DiagnosticState} state
 * @param {string} type
 * @param {string=} detail
 * @param {string=} timestampIso
 * @returns {!DiagnosticState}
 */
export function recordEvent(state, type, detail = '', timestampIso = '') {
  const entry = {
    timestamp: redactText(timestampIso),
    type: redactText(type || 'event'),
    detail: redactText(detail),
  };
  const nextEvents = state.events.concat([entry]);
  const trimmed = nextEvents.length > state.maxEvents
    ? nextEvents.slice(nextEvents.length - state.maxEvents)
    : nextEvents;
  return {
    maxEvents: state.maxEvents,
    maxErrors: state.maxErrors,
    events: trimmed,
    errors: state.errors,
  };
}

/**
 * Appends a redacted error into the bounded diagnostic ring buffer.
 *
 * @param {!DiagnosticState} state
 * @param {string} source
 * @param {string} message
 * @param {string=} stack
 * @param {string=} timestampIso
 * @returns {!DiagnosticState}
 */
export function recordError(state, source, message, stack = '', timestampIso = '') {
  const entry = {
    timestamp: redactText(timestampIso),
    source: redactText(source || 'error'),
    message: redactText(message || 'Unknown error'),
    stack: redactText(stack),
  };
  const nextErrors = state.errors.concat([entry]);
  const trimmed = nextErrors.length > state.maxErrors
    ? nextErrors.slice(nextErrors.length - state.maxErrors)
    : nextErrors;
  return {
    maxEvents: state.maxEvents,
    maxErrors: state.maxErrors,
    events: state.events,
    errors: trimmed,
  };
}

/**
 * Produces an anonymized, schema-versioned diagnostic report suitable for clipboard export.
 *
 * @param {!DiagnosticState} state
 * @param {!DiagnosticProvenance=} provenance
 * @returns {{
 *   schemaVersion: number,
 *   provenance: {
 *     app: string,
 *     commit: string,
 *     buildTimestamp: string,
 *     route: string,
 *     demoMode: boolean,
 *     userAgent: string,
 *     generatedAt: string
 *   },
 *   recentEvents: !Array<!DiagnosticEvent>,
 *   recentErrors: !Array<!DiagnosticError>
 * }}
 */
export function buildAnonymizedReport(state, provenance = {}) {
  const prov = provenance || {};
  return {
    schemaVersion: 1,
    provenance: {
      app: 'wiremock-extension-ui',
      commit: redactText(prov.commit || 'unknown'),
      buildTimestamp: redactText(prov.buildTimestamp || ''),
      route: redactText(prov.route || ''),
      demoMode: Boolean(prov.demoMode),
      userAgent: redactText(prov.userAgent || ''),
      generatedAt: redactText(prov.generatedAt || ''),
    },
    recentEvents: state.events.slice(),
    recentErrors: state.errors.slice(),
  };
}
