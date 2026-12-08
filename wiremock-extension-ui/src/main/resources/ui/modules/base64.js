/**
 * Utility for detecting, parsing, and deep-decoding Base64-encoded JSON payloads.
 * Supports standard Base64, URL-safe Base64, MIME wrapped lines, and UTF-8 multi-byte characters.
 */
import { decodeBase64ToUtf8, tryDecodeBase64Json } from './charset-codec.js';
import {
  isJsonPathExcluded,
  loadExcludedJsonPaths,
  DEFAULT_EXCLUDED_JSON_PATHS
} from './settings.js';

export { decodeBase64ToUtf8, tryDecodeBase64Json };

/** @type {number} */
const MAX_DEPTH = 64;

/**
 * @typedef {{
 *   modified: boolean,
 *   decoded: *
 * }}
 */
export let DeepDecodeResult;

/**
 * @typedef {{
 *   hasBase64: boolean,
 *   raw: *,
 *   decoded: *,
 *   decodedFormatted: string
 * }}
 */
export let DecodedBase64Payload;

/**
 * @typedef {{
 *   path: string,
 *   value: *
 * }}
 */
export let JsonPathEntry;

/**
 * @typedef {{
 *   matchesJsonPath: {
 *     expression: string,
 *     equalTo: string
 *   }
 * }}
 */
export let JsonPathBodyPattern;

/**
 * Recursively inspects an object or array and decodes any string values
 * that contain Base64-encoded JSON.
 *
 * @param {*} input
 * @returns {!DeepDecodeResult}
 */
export function deepDecodeBase64InObject(input) {
  let modified = false;

  /**
   * @param {*} node
   * @param {number} depth
   * @returns {*}
   */
  function walk(node, depth) {
    if (depth >= MAX_DEPTH || node === null || typeof node !== 'object') {
      return node;
    }
    if (Array.isArray(node)) {
      return node.map(item => {
        if (typeof item === 'string') {
          const decoded = tryDecodeBase64Json(item);
          if (decoded !== null) {
            modified = true;
            return walk(decoded, depth + 1);
          }
          return item;
        }
        return walk(item, depth + 1);
      });
    }
    /** @type {!Object<string, *>} */
    const result = {};
    const objNode = /** @type {!Object<string, *>} */ (node);
    for (const key of Object.keys(objNode)) {
      const value = objNode[key];
      if (typeof value === 'string') {
        const decoded = tryDecodeBase64Json(value);
        if (decoded !== null) {
          modified = true;
          result[key] = walk(decoded, depth + 1);
        } else {
          result[key] = value;
        }
      } else if (typeof value === 'object' && value !== null) {
        result[key] = walk(value, depth + 1);
      } else {
        result[key] = value;
      }
    }
    return result;
  }

  const decoded = walk(input, 0);
  return { modified, decoded };
}

/**
 * Parses and decodes a request or response body if it contains Base64-encoded JSON.
 * Handles:
 * - JSON payloads containing string fields with Base64 JSON
 * - Direct Base64-encoded JSON strings
 * - Already-parsed JSON objects
 *
 * @param {*} rawInput
 * @returns {!DecodedBase64Payload}
 */
export function decodeBase64Payload(rawInput) {
  if (rawInput === null || rawInput === undefined) {
    return { hasBase64: false, raw: '', decoded: null, decodedFormatted: '' };
  }

  const str = typeof rawInput === 'string' ? rawInput.trim() : '';

  // 1. Direct Base64 string that decodes to a JSON object or array
  if (str) {
    const directDecoded = tryDecodeBase64Json(str);
    if (directDecoded !== null) {
      const { decoded: finalDecoded } = deepDecodeBase64InObject(directDecoded);
      return {
        hasBase64: true,
        raw: rawInput,
        decoded: finalDecoded,
        decodedFormatted: JSON.stringify(finalDecoded, null, 2)
      };
    }
  }

  // 2. Structured JSON (string or object) containing nested Base64 JSON fields
  let parsedJson = null;
  if (typeof rawInput === 'object' && rawInput !== null) {
    parsedJson = rawInput;
  } else if (str && ((str.startsWith('{') && str.endsWith('}')) || (str.startsWith('[') && str.endsWith(']')))) {
    try {
      parsedJson = JSON.parse(str);
    } catch (_) {}
  }

  if (parsedJson !== null) {
    const { modified, decoded } = deepDecodeBase64InObject(parsedJson);
    if (modified) {
      return {
        hasBase64: true,
        raw: rawInput,
        decoded,
        decodedFormatted: JSON.stringify(decoded, null, 2)
      };
    }
  }

  return {
    hasBase64: false,
    raw: rawInput,
    decoded: null,
    decodedFormatted: ''
  };
}

/**
 * Normalizes a payload into a parsed JSON object/array (with all nested Base64-encoded JSON strings
 * such as FML_ARCHIVE_JSON decoded into nested JSON structures), or returns null if not JSON.
 *
 * @param {*} input
 * @returns {*} Decoded JSON object or array, or null if input is not valid JSON
 */
export function normalizeJsonPayload(input) {
  if (input === null || input === undefined) return null;

  let parsed = null;
  if (typeof input === 'object') {
    parsed = input;
  } else if (typeof input === 'string') {
    const trimmed = input.trim();
    if ((trimmed.startsWith('{') && trimmed.endsWith('}')) || (trimmed.startsWith('[') && trimmed.endsWith(']'))) {
      try {
        parsed = JSON.parse(trimmed);
      } catch (_) {
        return null;
      }
    } else {
      // Check if the raw string is a direct Base64-encoded JSON string
      const directDecoded = tryDecodeBase64Json(trimmed);
      if (directDecoded !== null) {
        parsed = directDecoded;
      } else {
        return null;
      }
    }
  } else {
    return null;
  }

  if (parsed !== null && typeof parsed === 'object') {
    const { decoded } = deepDecodeBase64InObject(parsed);
    return decoded;
  }
  return null;
}

/**
 * Common volatile / transient header & envelope JSON properties that should be omitted
 * when generating request matchers from snapshot traffic.
 * @type {!Array<string>}
 */
export const DEFAULT_IGNORED_JSON_PROPERTIES = DEFAULT_EXCLUDED_JSON_PATHS;

/**
 * Checks if a property key matches any ignored transient property name.
 *
 * @param {string} key
 * @param {?Array<string>=} excludedPaths
 * @returns {boolean}
 */
export function isIgnoredJsonProperty(key, excludedPaths = null) {
  if (!key || typeof key !== 'string') return false;
  const list = excludedPaths || loadExcludedJsonPaths();
  return isJsonPathExcluded(`$.${key}`, key, list);
}

/**
 * Recursively strips ignored transient properties (e.g. CORRELATION_ID, REQUEST_TIMESTAMP)
 * from an object or array.
 *
 * @param {*} input
 * @param {?Array<string>=} excludedPaths
 * @returns {*}
 */
export function stripIgnoredProperties(input, excludedPaths = null) {
  if (input === null || typeof input !== 'object') {
    return input;
  }
  const list = excludedPaths || loadExcludedJsonPaths();

  /**
   * @param {*} node
   * @param {number} depth
   * @returns {*}
   */
  function walk(node, depth) {
    if (depth >= MAX_DEPTH || node === null || typeof node !== 'object') {
      return node;
    }
    if (Array.isArray(node)) {
      return node.map(item => walk(item, depth + 1));
    }
    /** @type {!Object<string, *>} */
    const result = {};
    const objNode = /** @type {!Object<string, *>} */ (node);
    for (const key of Object.keys(objNode)) {
      if (isIgnoredJsonProperty(key, list)) {
        continue;
      }
      result[key] = walk(objNode[key], depth + 1);
    }
    return result;
  }

  return walk(input, 0);
}

/**
 * Flattens a JSON object into a list of leaf property paths and their values in a single pass,
 * automatically pruning any paths or keys that match the exclusion rules.
 *
 * @param {*} obj
 * @param {!Array<string>=} excludedPaths
 * @param {string=} prefix
 * @returns {!Array<!JsonPathEntry>}
 */
export function extractJsonPaths(obj, excludedPaths = [], prefix = '$') {
  if (obj === null || typeof obj !== 'object') return [];
  /** @type {!Array<!JsonPathEntry>} */
  const paths = [];

  /**
   * @param {*} current
   * @param {string} path
   * @param {string=} key
   * @param {number=} depth
   * @returns {void}
   */
  function walk(current, path, key = '', depth = 0) {
    if (depth >= MAX_DEPTH) {
      return;
    }
    if (key && isJsonPathExcluded(path, key, excludedPaths)) {
      return; // Prune excluded branch immediately
    }
    if (current === null || current === undefined) {
      paths.push({ path, value: null });
      return;
    }
    if (typeof current !== 'object') {
      paths.push({ path, value: current });
      return;
    }
    if (Array.isArray(current)) {
      if (current.length === 0) {
        paths.push({ path, value: [] });
      } else {
        current.forEach((item, idx) => {
          walk(item, `${path}[${idx}]`, String(idx), depth + 1);
        });
      }
      return;
    }
    const objCurrent = /** @type {!Object<string, *>} */ (current);
    const keys = Object.keys(objCurrent);
    if (keys.length === 0) {
      paths.push({ path, value: {} });
    } else {
      for (const k of keys) {
        const keyProp = /^[a-zA-Z_][a-zA-Z0-9_]*$/.test(k) ? `.${k}` : `['${k}']`;
        walk(objCurrent[k], `${path}${keyProp}`, k, depth + 1);
      }
    }
  }

  walk(obj, prefix, '', 0);
  return paths;
}

/**
 * Builds a list of WireMock matchesJsonPath bodyPattern objects from a normalized JSON object,
 * pruning transient properties and configured JSON exclusion paths in a single pass.
 *
 * @param {*} normalizedJson
 * @param {?Array<string>=} excludedPaths
 * @returns {!Array<!JsonPathBodyPattern>}
 */
export function buildJsonPathBodyPatterns(normalizedJson, excludedPaths = null) {
  const list = excludedPaths !== null ? excludedPaths : loadExcludedJsonPaths();
  const paths = extractJsonPaths(normalizedJson, list);
  if (paths.length === 0) {
    return [];
  }
  return paths.map(({ path, value }) => ({
    matchesJsonPath: {
      expression: path,
      equalTo: typeof value === 'object' ? JSON.stringify(value) : String(value)
    }
  }));
}
