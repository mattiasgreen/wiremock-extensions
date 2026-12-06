/**
 * Pure Functional Core: Diagnostic Ring-Buffer & Anonymized Report Builder.
 * Zero DOM, zero window/document/fetch/localStorage/Date.now() access.
 */

/**
 * @typedef {{
 *   maxEvents: number,
 *   maxErrors: number,
 *   events: !Array<!Object<string, string>>,
 *   errors: !Array<!Object<string, string>>
 * }}
 */
export let DiagnosticState;

/**
 * Creates a fresh immutable diagnostic ring-buffer state.
 *
 * @param {number=} maxEvents
 * @param {number=} maxErrors
 * @return {!DiagnosticState}
 */
export function createDiagnosticState(maxEvents = 50, maxErrors = 20) {
  return {
    maxEvents,
    maxErrors,
    events: [],
    errors: []
  };
}

/**
 * Redacts credentials, tokens, IPv4 addresses, and OS user home paths from arbitrary text.
 *
 * @param {string} input
 * @return {string}
 */
export function redactText(input) {
  if (!input) return '';
  let out = String(input);
  // Bearer / Basic tokens
  out = out.replace(/\b(Bearer|Basic)\s+[A-Za-z0-9\-._~+/]+=*/gi, '$1 [REDACTED]');
  // Sensitive headers or key=value pairs
  out = out.replace(
    /((?:authorization|cookie|set-cookie|x-api-key|api[_-]?key|token|secret|password|passwd)\s*[:=]\s*)([^\s&;,]+)/gi,
    '$1[REDACTED]'
  );
  // IPv4 addresses
  out = out.replace(/\b\d{1,3}(?:\.\d{1,3}){3}\b/g, '[REDACTED_IP]');
  // OS home directory usernames (Windows & POSIX)
  out = out.replace(/([A-Za-z]:\\Users\\)[^\\\s/]+/g, '$1[REDACTED_USER]');
  out = out.replace(/(\/(?:Users|home)\/)[^/\s\\]+/g, '$1[REDACTED_USER]');
  return out;
}

/**
 * Appends a redacted event to the bounded ring-buffer without mutating the input state.
 *
 * @param {!DiagnosticState} current
 * @param {string} kind
 * @param {string} detail
 * @param {string} timestampIso
 * @return {!DiagnosticState}
 */
export function recordEvent(current, kind, detail, timestampIso) {
  const entry = {
    'kind': redactText(kind),
    'detail': redactText(detail),
    'timestamp': timestampIso
  };
  const next = current.events.concat([entry]);
  const trimmed = next.length > current.maxEvents ? next.slice(next.length - current.maxEvents) : next;
  return {
    maxEvents: current.maxEvents,
    maxErrors: current.maxErrors,
    events: trimmed,
    errors: current.errors
  };
}

/**
 * Appends a redacted unhandled error to the bounded ring-buffer without mutating the input state.
 *
 * @param {!DiagnosticState} current
 * @param {string} source
 * @param {string} message
 * @param {string} timestampIso
 * @return {!DiagnosticState}
 */
export function recordError(current, source, message, timestampIso) {
  const entry = {
    'source': redactText(source),
    'message': redactText(message),
    'timestamp': timestampIso
  };
  const next = current.errors.concat([entry]);
  const trimmed = next.length > current.maxErrors ? next.slice(next.length - current.maxErrors) : next;
  return {
    maxEvents: current.maxEvents,
    maxErrors: current.maxErrors,
    events: current.events,
    errors: trimmed
  };
}

/**
 * Builds a self-contained, anonymized JSON diagnostic report ready for clipboard export.
 *
 * @param {!DiagnosticState} current
 * @param {!Object<string, string>} provenance
 * @param {string} routeSummary
 * @param {string} generatedAtIso
 * @return {string}
 */
export function buildAnonymizedReport(current, provenance, routeSummary, generatedAtIso) {
  const payload = {
    'schemaVersion': 1,
    'generatedAt': generatedAtIso,
    'provenance': provenance,
    'route': redactText(routeSummary),
    'recentEvents': current.events,
    'recentErrors': current.errors
  };
  return JSON.stringify(payload, null, 2);
}
