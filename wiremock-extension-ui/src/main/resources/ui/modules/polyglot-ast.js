/**
 * Zero-DOM Polyglot AST scanner, span-exact splice editor, and segment builder.
 * Discovers nested JSON, XML, KV, and Base64 payloads with exact character spans and
 * preserves duplicate siblings, nested same-named keys, and surrounding wire whitespace.
 */
import {
  normalizeCharsetName,
  detectCharset,
  encodeToBase64,
  decodeBase64WithCharset
} from './charset-codec.js';
import { parsePseudoJson } from './pseudo-json.js';
import {
  detectFormat,
  formatPayload,
  formatXml,
  minifyXml,
  validatePayload
} from './highlighter.js';

/** @typedef {string} */
export let ContainerEncoding;

/**
 * @typedef {{
 *   start: number,
 *   end: number
 * }}
 */
export let TextSpan;

/**
 * @typedef {{
 *   tokenStart: number,
 *   tokenEnd: number,
 *   valueStart: number,
 *   valueEnd: number,
 *   rawValue: string,
 *   path: string,
 *   key: string
 * }}
 */
export let JsonStringLiteral;

/**
 * @typedef {{
 *   tagName: string,
 *   path: string,
 *   key: string,
 *   encoding: ContainerEncoding,
 *   span: !TextSpan,
 *   rawValue: string,
 *   unescapedValue: string
 * }}
 */
export let XmlEmbeddedRegion;

/**
 * @typedef {{
 *   id: string,
 *   path: string,
 *   parentPath: string,
 *   key: string,
 *   format: string,
 *   encoding: ContainerEncoding,
 *   charset: string,
 *   span: !TextSpan,
 *   rawValue: string,
 *   unescapedValue: string,
 *   formattedValue: string,
 *   wireStyle: string,
 *   byteLength: number,
 *   children: !Array<!AstNode>
 * }}
 */
export let AstNode;

/**
 * @typedef {{
 *   type: string,
 *   text: (string|undefined),
 *   format: (string|undefined),
 *   node: (!AstNode|undefined)
 * }}
 */
export let PolyglotSegment;

/**
 * @typedef {{
 *   wireStyleOverride: (?string|undefined),
 *   parentPath: (?string|undefined),
 *   forceInvalid: (boolean|undefined),
 *   minifyOnSave: (boolean|undefined)
 * }}
 */
export let SpliceOptions;

/**
 * @typedef {{
 *   format: (string|undefined),
 *   encoding: (?string|undefined),
 *   charset: (string|undefined),
 *   sizeKb: (string|number|null|undefined)
 * }}
 */
export let PayloadDescriptorOptions;

/**
 * @typedef {{
 *   text: (string|undefined),
 *   payload: (string|undefined),
 *   descriptor: (!AstNode|undefined),
 *   targetNode: (!AstNode|undefined)
 * }}
 */
export let LensStackFrame;

/**
 * @typedef {{
 *   formattedText: string,
 *   format: string,
 *   charset: string,
 *   nodes: !Array<!AstNode>,
 *   segments: !Array<!PolyglotSegment>
 * }}
 */
export let PolyglotDocument;

/** @type {number} */
const MAX_DEPTH = 64;

/** @type {!Set<string>} */
const FORBIDDEN_PATH_KEYS = new Set(['__proto__', 'constructor', 'prototype']);

/**
 * Maximum payload size (512 KB) for full AST/Base64 polyglot scanning in `buildPolyglotSegments`.
 * Payloads exceeding this threshold return a single raw text segment safely.
 * @type {number}
 */
export const MAX_POLYGLOT_SCAN_CHARS = 512 * 1024;

/**
 * Formats a concise payload descriptor badge combining non-trivial container encoding,
 * syntax format, non-UTF-8 character encoding, and byte size.
 *
 * @param {!PayloadDescriptorOptions=} opts - Descriptor options (format, encoding, charset, sizeKb)
 * @returns {string}
 */
export function formatPayloadDescriptor({ format = 'TEXT', encoding = null, charset = 'UTF-8', sizeKb = null } = {}) {
  /** @type {!Array<string>} */
  const parts = [];
  if (encoding) {
    const upperEnc = String(encoding).toUpperCase().trim();
    if (upperEnc === 'BASE64' || upperEnc === 'BASE64_UTF8') {
      parts.push('BASE64');
    } else if (upperEnc === 'XML_CDATA' || upperEnc === 'CDATA') {
      parts.push('CDATA');
    } else if (upperEnc === 'XML_ENTITY_TEXT' || upperEnc === 'ENTITY') {
      parts.push('ENTITY');
    }
  }

  const normFormat = (format || 'TEXT').toUpperCase().trim();
  parts.push(normFormat);

  const normCharset = normalizeCharsetName(charset);
  if (normCharset && normCharset !== 'UTF-8') {
    parts.push(normCharset);
  }

  if (sizeKb !== undefined && sizeKb !== null && sizeKb !== '') {
    parts.push(`${sizeKb} KB`);
  }

  return parts.join(' · ');
}

/**
 * Formats a composite Casual Buffer Descriptor badge string combining transport buffer type,
 * document syntax format, optional non-UTF-8 charset, and byte size.
 *
 * @param {string} bufferType
 * @param {string} syntaxFormat
 * @param {(string|number|null)=} sizeKb
 * @param {string=} charset
 * @returns {string}
 */
export function formatCasualBufferDescriptor(bufferType, syntaxFormat, sizeKb, charset = 'UTF-8') {
  let normBuffer = (bufferType || 'JSON').toUpperCase().trim();
  if (normBuffer === 'FML' || normBuffer === 'CFIELD/' || normBuffer === '.FIELDED') normBuffer = 'FIELDED';
  else if (normBuffer === 'CSTRING/') normBuffer = 'CSTRING';
  const normFormat = (syntaxFormat || 'JSON').toUpperCase().trim();
  const normCharset = normalizeCharsetName(charset);
  const charsetPart = normCharset && normCharset !== 'UTF-8' ? ` · ${normCharset}` : '';
  const sizePart = sizeKb !== undefined && sizeKb !== null && sizeKb !== '' ? ` · ${sizeKb} KB` : '';

  if (normBuffer === normFormat) {
    return `CASUAL ${normBuffer}${charsetPart}${sizePart}`;
  }
  return `${normBuffer} · ${normFormat}${charsetPart}${sizePart}`;
}

/**
 * Escapes XML special characters for text entity content.
 *
 * @param {string} str
 * @returns {string}
 */
export function escapeXmlEntities(str) {
  if (!str || typeof str !== 'string') return '';
  return str
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;');
}

/**
 * Unescapes XML named and numeric (decimal/hex) character references back to raw characters.
 *
 * @param {string} str
 * @returns {string}
 */
export function unescapeXmlEntities(str) {
  if (!str || typeof str !== 'string') return '';
  return str.replace(
    /&(?:#[xX]([0-9a-fA-F]+)|#([0-9]+)|(lt|gt|quot|apos|amp));/g,
    /**
     * @param {string} match
     * @param {(string|undefined)} hex
     * @param {(string|undefined)} dec
     * @param {(string|undefined)} named
     * @returns {string}
     */
    (match, hex, dec, named) => {
      if (hex !== undefined) {
        const cp = parseInt(hex, 16);
        if (Number.isFinite(cp) && cp >= 0 && cp <= 0x10FFFF) {
          return String.fromCodePoint(cp);
        }
        return match;
      }
      if (dec !== undefined) {
        const cp = parseInt(dec, 10);
        if (Number.isFinite(cp) && cp >= 0 && cp <= 0x10FFFF) {
          return String.fromCodePoint(cp);
        }
        return match;
      }
      if (named === 'lt') return '<';
      if (named === 'gt') return '>';
      if (named === 'quot') return '"';
      if (named === 'apos') return "'";
      if (named === 'amp') return '&';
      return match;
    }
  );
}

/**
 * Walks JSON tokens tracking JSONPath and exact character offsets for every string value literal.
 * `tokenStart` and `tokenEnd` include the surrounding double quotes; `valueStart`/`valueEnd` exclude them.
 *
 * @param {string} jsonText
 * @returns {!Array<!JsonStringLiteral>}
 */
export function scanJsonStringLiterals(jsonText) {
  if (typeof jsonText !== 'string' || !jsonText.trim()) return [];
  /** @type {!Array<!JsonStringLiteral>} */
  const literals = [];
  const len = jsonText.length;
  let pos = 0;

  /** @returns {void} */
  function skipWs() {
    while (pos < len) {
      const c = jsonText[pos];
      if (c === ' ' || c === '\t' || c === '\n' || c === '\r') pos++;
      else break;
    }
  }

  /** @returns {{ tokenStart: number, tokenEnd: number, valueStart: number, valueEnd: number, rawValue: string }} */
  function readStringToken() {
    if (jsonText[pos] !== '"') {
      throw new Error('Expected string');
    }
    const tokenStart = pos;
    pos++;
    while (pos < len) {
      const c = jsonText[pos];
      if (c === '\\') {
        if (pos + 1 >= len) throw new Error('Unterminated escape');
        pos += 2;
      } else if (c === '"') {
        pos++;
        const tokenEnd = pos;
        const rawValue = /** @type {string} */ (JSON.parse(jsonText.slice(tokenStart, tokenEnd)));
        return {
          tokenStart,
          tokenEnd,
          valueStart: tokenStart + 1,
          valueEnd: tokenEnd - 1,
          rawValue
        };
      } else {
        pos++;
      }
    }
    throw new Error('Unterminated string');
  }

  /** @returns {void} */
  function readLiteralOrNumber() {
    if (jsonText.startsWith('true', pos)) { pos += 4; return; }
    if (jsonText.startsWith('false', pos)) { pos += 5; return; }
    if (jsonText.startsWith('null', pos)) { pos += 4; return; }
    const start = pos;
    if (jsonText[pos] === '-') pos++;
    if (pos >= len || jsonText[pos] < '0' || jsonText[pos] > '9') {
      throw new Error(`Invalid JSON value at ${start}`);
    }
    while (pos < len && jsonText[pos] >= '0' && jsonText[pos] <= '9') pos++;
    if (pos < len && jsonText[pos] === '.') {
      pos++;
      if (pos >= len || jsonText[pos] < '0' || jsonText[pos] > '9') {
        throw new Error(`Invalid decimal at ${start}`);
      }
      while (pos < len && jsonText[pos] >= '0' && jsonText[pos] <= '9') pos++;
    }
    if (pos < len && (jsonText[pos] === 'e' || jsonText[pos] === 'E')) {
      pos++;
      if (pos < len && (jsonText[pos] === '+' || jsonText[pos] === '-')) pos++;
      if (pos >= len || jsonText[pos] < '0' || jsonText[pos] > '9') {
        throw new Error(`Invalid exponent at ${start}`);
      }
      while (pos < len && jsonText[pos] >= '0' && jsonText[pos] <= '9') pos++;
    }
  }

  /**
   * @param {string} parentPath
   * @param {string} key
   * @returns {string}
   */
  function formatMemberPath(parentPath, key) {
    if (/^[a-zA-Z0-9_$-]+$/.test(key)) {
      return `${parentPath}.${key}`;
    }
    return `${parentPath}['${key.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}']`;
  }

  /**
   * @param {string} currentPath
   * @param {string} currentKey
   * @param {number} depth
   * @returns {void}
   */
  function readValue(currentPath, currentKey, depth) {
    if (depth > MAX_DEPTH) {
      throw new Error('Maximum JSON nesting depth exceeded');
    }
    skipWs();
    if (pos >= len) throw new Error('Unexpected EOF');
    const c = jsonText[pos];
    if (c === '"') {
      const tok = readStringToken();
      if (currentPath !== '$') {
        literals.push({
          tokenStart: tok.tokenStart,
          tokenEnd: tok.tokenEnd,
          valueStart: tok.valueStart,
          valueEnd: tok.valueEnd,
          rawValue: tok.rawValue,
          path: currentPath,
          key: currentKey
        });
      }
      return;
    }
    if (c === '{') {
      pos++;
      skipWs();
      if (pos < len && jsonText[pos] === '}') {
        pos++;
        return;
      }
      while (pos < len) {
        skipWs();
        const keyTok = readStringToken();
        const key = keyTok.rawValue;
        skipWs();
        if (pos >= len || jsonText[pos] !== ':') {
          throw new Error('Expected :');
        }
        pos++;
        readValue(formatMemberPath(currentPath, key), key, depth + 1);
        skipWs();
        if (pos < len && jsonText[pos] === ',') {
          pos++;
          continue;
        }
        if (pos < len && jsonText[pos] === '}') {
          pos++;
          return;
        }
        throw new Error('Expected , or }');
      }
      throw new Error('Unterminated object');
    }
    if (c === '[') {
      pos++;
      skipWs();
      if (pos < len && jsonText[pos] === ']') {
        pos++;
        return;
      }
      let idx = 0;
      while (pos < len) {
        readValue(`${currentPath}[${idx}]`, String(idx), depth + 1);
        idx++;
        skipWs();
        if (pos < len && jsonText[pos] === ',') {
          pos++;
          continue;
        }
        if (pos < len && jsonText[pos] === ']') {
          pos++;
          return;
        }
        throw new Error('Expected , or ]');
      }
      throw new Error('Unterminated array');
    }
    readLiteralOrNumber();
  }

  try {
    readValue('$', '', 0);
    skipWs();
    if (pos !== len) return [];
    return literals;
  } catch (_) {
    return [];
  }
}

/**
 * @param {string} xmlText
 * @param {number} startIdx
 * @returns {number}
 */
function findTagEndOffset(xmlText, startIdx) {
  /** @type {?string} */
  let quote = null;
  for (let i = startIdx; i < xmlText.length; i++) {
    const ch = xmlText[i];
    if (quote) {
      if (ch === quote) quote = null;
    } else if (ch === '"' || ch === "'") {
      quote = ch;
    } else if (ch === '>') {
      return i;
    } else if (ch === '<') {
      return -1;
    }
  }
  return -1;
}

/**
 * Advances past any sequence of whitespace, XML comments (`<!-- ... -->`),
 * and processing instructions (`<? ... ?>`). Returns `-1` on an unterminated comment or PI.
 *
 * @param {string} xmlText
 * @param {number} startIdx
 * @returns {number}
 */
function skipXmlWsCommentsAndPis(xmlText, startIdx) {
  const len = xmlText.length;
  let pos = startIdx;
  while (pos < len) {
    while (pos < len && /\s/.test(xmlText[pos])) pos++;
    if (xmlText.startsWith('<!--', pos)) {
      const end = xmlText.indexOf('-->', pos + 4);
      if (end < 0) return -1;
      pos = end + 3;
      continue;
    }
    if (xmlText.startsWith('<?', pos)) {
      const end = xmlText.indexOf('?>', pos + 2);
      if (end < 0) return -1;
      pos = end + 2;
      continue;
    }
    break;
  }
  return pos;
}

/**
 * Scans XML text for matching `<tag><![CDATA[...]]></tag>` and `<tag>...&lt;...&gt;...</tag>`
 * embedded payload regions, tracking exact character spans.
 *
 * @param {string} xmlText
 * @param {string=} basePath
 * @returns {!Array<!XmlEmbeddedRegion>}
 */
export function scanXmlEmbeddedRegions(xmlText, basePath = '$') {
  if (typeof xmlText !== 'string' || !xmlText.trim()) return [];
  /** @type {!Array<!XmlEmbeddedRegion>} */
  const regions = [];
  const len = xmlText.length;
  let i = 0;

  while (i < len) {
    const lt = xmlText.indexOf('<', i);
    if (lt < 0) break;

    if (xmlText.startsWith('<!--', lt)) {
      const end = xmlText.indexOf('-->', lt + 4);
      i = end >= 0 ? end + 3 : len;
      continue;
    }
    if (xmlText.startsWith('<?', lt)) {
      const end = xmlText.indexOf('?>', lt + 2);
      i = end >= 0 ? end + 2 : len;
      continue;
    }
    if (xmlText.startsWith('<![CDATA[', lt)) {
      const end = xmlText.indexOf(']]>', lt + 9);
      i = end >= 0 ? end + 3 : len;
      continue;
    }
    if (xmlText.startsWith('</', lt) || xmlText.startsWith('<!', lt)) {
      const gt = findTagEndOffset(xmlText, lt + 2);
      i = gt >= 0 ? gt + 1 : lt + 2;
      continue;
    }

    const gt = findTagEndOffset(xmlText, lt + 1);
    if (gt < 0) {
      i = lt + 1;
      continue;
    }

    const openTagInner = xmlText.slice(lt + 1, gt);
    if (openTagInner.trimEnd().endsWith('/')) {
      i = gt + 1;
      continue;
    }

    const tagNameMatch = openTagInner.match(/^([a-zA-Z0-9_.:-]+)(?:[\s]|$)/);
    if (!tagNameMatch) {
      i = gt + 1;
      continue;
    }

    const tagName = tagNameMatch[1];
    const bodyStart = gt + 1;

    // Skip whitespace, comments, and processing instructions inside element before checking CDATA
    const firstNonWs = skipXmlWsCommentsAndPis(xmlText, bodyStart);

    if (firstNonWs >= 0 && xmlText.startsWith('<![CDATA[', firstNonWs)) {
      const firstContentStart = firstNonWs + 9;
      let cursor = firstNonWs;
      let lastContentEnd = -1;
      let logicalValue = '';
      let validCdata = true;
      while (xmlText.startsWith('<![CDATA[', cursor)) {
        const segStart = cursor + 9;
        const segEnd = xmlText.indexOf(']]>', segStart);
        if (segEnd < 0) {
          validCdata = false;
          break;
        }
        logicalValue += xmlText.slice(segStart, segEnd);
        lastContentEnd = segEnd;
        cursor = segEnd + 3;
      }
      if (validCdata && lastContentEnd >= firstContentStart) {
        const afterCdata = skipXmlWsCommentsAndPis(xmlText, cursor);
        const closePrefix = `</${tagName}`;
        if (afterCdata >= 0 && xmlText.startsWith(closePrefix, afterCdata)) {
          let closePos = afterCdata + closePrefix.length;
          while (closePos < len && /\s/.test(xmlText[closePos])) closePos++;
          if (closePos < len && xmlText[closePos] === '>') {
            const rawSpanValue = xmlText.slice(firstContentStart, lastContentEnd);
            regions.push({
              tagName,
              path: `${basePath}/${tagName}[cdata()]`,
              key: tagName,
              encoding: 'XML_CDATA',
              span: { start: firstContentStart, end: lastContentEnd },
              rawValue: rawSpanValue,
              unescapedValue: logicalValue
            });
            i = closePos + 1;
            continue;
          }
        }
      }
    }

    // Check leaf element text containing entity-escaped markup (&lt;...&gt; or numeric &#60;/&#x3C;)
    const nextLt = xmlText.indexOf('<', bodyStart);
    if (nextLt > bodyStart) {
      const closePrefix = `</${tagName}`;
      if (xmlText.startsWith(closePrefix, nextLt)) {
        let closePos = nextLt + closePrefix.length;
        while (closePos < len && /\s/.test(xmlText[closePos])) closePos++;
        if (closePos < len && xmlText[closePos] === '>') {
          const inner = xmlText.slice(bodyStart, nextLt);
          const hasEscapedLt = inner.includes('&lt;') || /&#(?:0*60|[xX]0*3[cC]);/.test(inner);
          const hasEscapedGt = inner.includes('&gt;') || /&#(?:0*62|[xX]0*3[eE]);/.test(inner);
          if (hasEscapedLt && hasEscapedGt) {
            const lead = inner.length - inner.trimStart().length;
            const trail = inner.length - inner.trimEnd().length;
            const spanStart = bodyStart + lead;
            const spanEnd = nextLt - trail;
            const rawValue = xmlText.slice(spanStart, spanEnd);
            regions.push({
              tagName,
              path: `${basePath}/${tagName}[text()]`,
              key: tagName,
              encoding: 'XML_ENTITY_TEXT',
              span: { start: spanStart, end: spanEnd },
              rawValue,
              unescapedValue: unescapeXmlEntities(rawValue)
            });
            i = closePos + 1;
            continue;
          }
        }
      }
    }

    i = gt + 1;
  }

  return regions;
}

/**
 * @param {string} str
 * @returns {boolean}
 */
function isPrintableText(str) {
  if (typeof str !== 'string' || !str) return false;
  for (let i = 0; i < str.length; i++) {
    const code = str.charCodeAt(i);
    if (code < 32 && code !== 9 && code !== 10 && code !== 13) {
      return false;
    }
  }
  return true;
}

/**
 * @param {string} str
 * @returns {boolean}
 */
function isMostlyAsciiText(str) {
  if (!str) return false;
  let asciiCount = 0;
  for (let i = 0; i < str.length; i++) {
    const code = str.charCodeAt(i);
    if ((code >= 32 && code <= 126) || code === 9 || code === 10 || code === 13) {
      asciiCount++;
    }
  }
  return (asciiCount / str.length) >= 0.9;
}

/**
 * @param {string} str
 * @returns {number}
 */
function utf8ByteLength(str) {
  if (!str) return 0;
  if (typeof TextEncoder !== 'undefined') {
    return new TextEncoder().encode(str).length;
  }
  if (typeof Blob !== 'undefined') {
    return new Blob([str]).size;
  }
  return str.length;
}

/**
 * @param {number} depth
 * @param {number} idx
 * @param {number} spanStart
 * @param {string} path
 * @returns {string}
 */
function makeNodeId(depth, idx, spanStart, path) {
  const safePath = String(path || 'root').replace(/[^a-zA-Z0-9_.-]/g, '_');
  return `d${depth}_i${idx}_s${spanStart}_${safePath}`;
}

/**
 * @param {!JsonStringLiteral} lit
 * @param {number} maxDepth
 * @param {number} currentDepth
 * @param {string} basePath
 * @param {number} idx
 * @returns {?AstNode}
 */
function analyzeJsonStringLiteral(lit, maxDepth, currentDepth, basePath, idx) {
  const val = lit.rawValue;
  const trimmedVal = val.trim();
  if (trimmedVal.length < 2) return null;

  const span = { start: lit.tokenStart, end: lit.tokenEnd };

  // 1. Embedded JSON or KV pseudo-JSON string
  if ((trimmedVal.startsWith('{') && trimmedVal.endsWith('}')) || (trimmedVal.startsWith('[') && trimmedVal.endsWith(']'))) {
    try {
      const parsedInner = JSON.parse(trimmedVal);
      if (typeof parsedInner === 'object' && parsedInner !== null) {
        const children = currentDepth + 1 < maxDepth
          ? discoverEmbeddedPayloads(trimmedVal, maxDepth, currentDepth + 1, lit.path)
          : [];
        return {
          id: makeNodeId(currentDepth, idx, span.start, lit.path),
          path: lit.path,
          parentPath: basePath,
          key: lit.key,
          format: 'json',
          encoding: 'JSON_STRING',
          charset: detectCharset(trimmedVal),
          span,
          rawValue: val,
          unescapedValue: trimmedVal,
          formattedValue: JSON.stringify(parsedInner, null, 2),
          wireStyle: trimmedVal.includes('\n') ? 'multiline' : 'compact',
          byteLength: utf8ByteLength(val),
          children
        };
      }
    } catch (_) {}

    if (trimmedVal.includes('=')) {
      const kv = parsePseudoJson(trimmedVal);
      if (kv && typeof kv === 'object') {
        return {
          id: makeNodeId(currentDepth, idx, span.start, lit.path),
          path: lit.path,
          parentPath: basePath,
          key: lit.key,
          format: 'kv',
          encoding: 'JSON_STRING',
          charset: detectCharset(trimmedVal),
          span,
          rawValue: val,
          unescapedValue: trimmedVal,
          formattedValue: formatPayload(trimmedVal),
          wireStyle: trimmedVal.includes('\n') ? 'multiline' : 'compact',
          byteLength: utf8ByteLength(val),
          children: []
        };
      }
    }
  }

  // 2. Embedded XML string
  if (trimmedVal.startsWith('<') && trimmedVal.endsWith('>')) {
    if (detectFormat(trimmedVal) === 'xml') {
      const children = currentDepth + 1 < maxDepth
        ? discoverEmbeddedPayloads(trimmedVal, maxDepth, currentDepth + 1, lit.path)
        : [];
      return {
        id: makeNodeId(currentDepth, idx, span.start, lit.path),
        path: lit.path,
        parentPath: basePath,
        key: lit.key,
        format: 'xml',
        encoding: 'JSON_STRING',
        charset: detectCharset(trimmedVal),
        span,
        rawValue: val,
        unescapedValue: trimmedVal,
        formattedValue: formatXml(trimmedVal),
        wireStyle: trimmedVal.includes('\n') ? 'multiline' : 'compact',
        byteLength: utf8ByteLength(val),
        children
      };
    }
  }

  // 3. Base64-encoded JSON, XML, KV, or printable Text
  if (val.length >= 8) {
    const cleanedB64 = val.trim().replace(/[\r\n\s]+/g, '');
    const isGenuineBase64 = cleanedB64.length >= 8 && cleanedB64.length % 4 !== 1 && /^[A-Za-z0-9+/_-]{8,}={0,2}$/.test(cleanedB64);
    if (isGenuineBase64) {
      const b64Decoded = decodeBase64WithCharset(cleanedB64);
      if (b64Decoded && b64Decoded.text && b64Decoded.text.length >= 3) {
        const decodedText = b64Decoded.text;
        const innerFormat = detectFormat(decodedText);
        const isPrintable = isPrintableText(decodedText);

        const isMatch = (innerFormat === 'json' || innerFormat === 'xml' || innerFormat === 'kv') ||
          (innerFormat === 'text' && isPrintable && cleanedB64.length >= 24 && isMostlyAsciiText(decodedText));

        if (isMatch) {
          const children = (innerFormat !== 'text' && currentDepth + 1 < maxDepth)
            ? discoverEmbeddedPayloads(decodedText, maxDepth, currentDepth + 1, lit.path)
            : [];
          return {
            id: makeNodeId(currentDepth, idx, span.start, lit.path),
            path: lit.path,
            parentPath: basePath,
            key: lit.key,
            format: innerFormat,
            encoding: b64Decoded.charset === 'UTF-8' ? 'BASE64_UTF8' : 'BASE64',
            charset: b64Decoded.charset,
            span,
            rawValue: val,
            unescapedValue: decodedText,
            formattedValue: formatPayload(decodedText),
            wireStyle: decodedText.trim().includes('\n') ? 'multiline' : 'compact',
            byteLength: utf8ByteLength(val),
            children
          };
        }
      }
    }
  }

  return null;
}

/**
 * Recursively discovers embedded JSON, XML, KV, or Base64 payloads inside raw text with exact spans.
 *
 * @param {string} text
 * @param {number=} maxDepth
 * @param {number=} currentDepth
 * @param {string=} basePath
 * @returns {!Array<!AstNode>}
 */
export function discoverEmbeddedPayloads(text, maxDepth = 5, currentDepth = 0, basePath = '$') {
  if (typeof text !== 'string' || currentDepth >= maxDepth) return [];
  if (!text.trim()) return [];

  /** @type {!Array<!AstNode>} */
  const results = [];
  const outerFormat = detectFormat(text);

  if (outerFormat === 'json') {
    const literals = scanJsonStringLiterals(text);
    for (const lit of literals) {
      const node = analyzeJsonStringLiteral(lit, maxDepth, currentDepth, basePath, results.length);
      if (node) {
        results.push(node);
      }
    }
  } else if (outerFormat === 'xml') {
    const regions = scanXmlEmbeddedRegions(text, basePath);
    for (const reg of regions) {
      const innerFormat = detectFormat(reg.unescapedValue);
      if (innerFormat === 'json' || innerFormat === 'xml' || innerFormat === 'kv') {
        const children = currentDepth + 1 < maxDepth
          ? discoverEmbeddedPayloads(reg.unescapedValue, maxDepth, currentDepth + 1, reg.path)
          : [];
        results.push({
          id: makeNodeId(currentDepth, results.length, reg.span.start, reg.path),
          path: reg.path,
          parentPath: basePath,
          key: reg.key,
          format: innerFormat,
          encoding: reg.encoding,
          charset: detectCharset(reg.unescapedValue),
          span: reg.span,
          rawValue: reg.rawValue,
          unescapedValue: reg.unescapedValue,
          formattedValue: formatPayload(reg.unescapedValue),
          wireStyle: reg.unescapedValue.trim().includes('\n') ? 'multiline' : 'compact',
          byteLength: utf8ByteLength(reg.rawValue),
          children
        });
      }
    }
  }

  return results;
}

/**
 * @param {string} path
 * @returns {!Array<(string|number)>}
 */
function parseJsonPathTokens(path) {
  if (!path || path === '$') return [];
  let clean = path;
  if (clean.startsWith('$.')) clean = clean.slice(2);
  else if (clean.startsWith('$')) clean = clean.slice(1);

  /** @type {!Array<(string|number)>} */
  const tokens = [];
  let i = 0;
  while (i < clean.length) {
    if (clean[i] === '.') {
      i++;
      continue;
    }
    if (clean[i] === '[') {
      i++;
      if (clean[i] === "'" || clean[i] === '"') {
        const q = clean[i++];
        let key = '';
        while (i < clean.length && clean[i] !== q) {
          if (clean[i] === '\\' && i + 1 < clean.length) i++;
          key += clean[i++];
        }
        if (clean[i] === q) i++;
        if (clean[i] === ']') i++;
        tokens.push(key);
      } else {
        const start = i;
        while (i < clean.length && clean[i] !== ']') i++;
        const idxStr = clean.slice(start, i);
        if (clean[i] === ']') i++;
        tokens.push(/^\d+$/.test(idxStr) ? parseInt(idxStr, 10) : idxStr);
      }
      continue;
    }
    const start = i;
    while (i < clean.length && clean[i] !== '.' && clean[i] !== '[') i++;
    const seg = clean.slice(start, i);
    if (seg) tokens.push(seg);
  }
  return tokens;
}

/**
 * @param {*} root
 * @param {string} path
 * @param {*} newValue
 * @returns {*}
 */
function setJsonPathValue(root, path, newValue) {
  const tokens = parseJsonPathTokens(path);
  if (tokens.length === 0) return newValue;

  for (const t of tokens) {
    if (typeof t === 'string' && FORBIDDEN_PATH_KEYS.has(t)) {
      return root;
    }
  }

  let curr = /** @type {!Object<(string|number), *>} */ (root);
  for (let i = 0; i < tokens.length - 1; i++) {
    const t = tokens[i];
    const hasOwn = Object.prototype.hasOwnProperty.call(curr, t);
    if (!hasOwn || curr[t] === undefined || curr[t] === null || typeof curr[t] !== 'object') {
      curr[t] = typeof tokens[i + 1] === 'number' ? [] : {};
    }
    curr = /** @type {!Object<(string|number), *>} */ (curr[t]);
  }

  const lastKey = tokens[tokens.length - 1];
  curr[lastKey] = newValue;
  return root;
}

/**
 * @param {string} childPath
 * @param {string} parentPath
 * @returns {string}
 */
function getRelativeJsonPath(childPath, parentPath) {
  if (!childPath) return '';
  if (!parentPath || parentPath === '$') {
    return childPath.startsWith('$.') ? childPath.slice(2) : (childPath.startsWith('$') ? childPath.slice(1) : childPath);
  }
  if (childPath.startsWith(parentPath)) {
    let rel = childPath.slice(parentPath.length);
    while (rel.startsWith('.') || rel.startsWith('/')) {
      rel = rel.slice(1);
    }
    return rel;
  }
  return childPath.startsWith('$.') ? childPath.slice(2) : childPath;
}

/**
 * @param {string} editedUnescapedText
 * @param {string} format
 * @param {string} effectiveStyle
 * @returns {string}
 */
function resolveWireText(editedUnescapedText, format, effectiveStyle) {
  if (format === 'kv' || format === 'text') {
    return editedUnescapedText;
  }
  if (effectiveStyle === 'compact') {
    if (format === 'json') {
      try {
        return JSON.stringify(JSON.parse(editedUnescapedText));
      } catch (_) {
        return editedUnescapedText;
      }
    }
    if (format === 'xml') {
      return minifyXml(editedUnescapedText);
    }
  }
  return editedUnescapedText;
}

/**
 * @param {string} wireText
 * @param {!AstNode} node
 * @param {boolean} isParentJson
 * @returns {{ wireStringVal: string, encodedToken: string }}
 */
function encodeNodeWireToken(wireText, node, isParentJson) {
  const enc = node.encoding || 'JSON_STRING';
  if (enc === 'BASE64' || enc === 'BASE64_UTF8') {
    const prologCharset = detectCharset(wireText);
    const targetCharset = prologCharset !== 'UTF-8' ? prologCharset : (node.charset || 'UTF-8');
    const encoded = encodeToBase64(wireText, targetCharset);
    return {
      wireStringVal: encoded,
      encodedToken: isParentJson ? JSON.stringify(encoded) : encoded
    };
  }
  if (enc === 'XML_CDATA') {
    const escapedCdata = wireText.replace(/]]>/g, ']]]]><![CDATA[>');
    return { wireStringVal: escapedCdata, encodedToken: escapedCdata };
  }
  if (enc === 'XML_ENTITY_TEXT') {
    const escaped = escapeXmlEntities(wireText);
    return { wireStringVal: escaped, encodedToken: escaped };
  }
  // JSON_STRING
  return {
    wireStringVal: wireText,
    encodedToken: JSON.stringify(wireText)
  };
}

/**
 * Surgically splices an edited child payload back into its parent container text using exact character spans.
 * Falls back to strict JSONPath traversal (never top-level key lookup) only when parentText was externally reformatted.
 *
 * @param {string} parentText
 * @param {!AstNode} node
 * @param {string} editedUnescapedText
 * @param {!SpliceOptions=} options - Splice options (wireStyleOverride, parentPath)
 * @returns {string}
 */
export function spliceEmbeddedPayloadEdit(parentText, node, editedUnescapedText, { wireStyleOverride = null, parentPath = null } = {}) {
  if (!node) return editedUnescapedText;
  if (typeof parentText !== 'string') return editedUnescapedText;

  const effectiveStyle = (wireStyleOverride && wireStyleOverride !== 'auto')
    ? wireStyleOverride
    : (node.wireStyle || 'compact');

  const wireText = resolveWireText(editedUnescapedText, node.format, effectiveStyle);
  const enc = node.encoding || 'JSON_STRING';
  const trimmedParent = parentText.trimStart();
  const isParentJson = trimmedParent.startsWith('{') || trimmedParent.startsWith('[')
    || (node.span && parentText[node.span.start] === '"');

  const { wireStringVal, encodedToken } = encodeNodeWireToken(wireText, node, isParentJson);

  // 1. Primary exact-span splice
  if (node.span
    && Number.isInteger(node.span.start)
    && Number.isInteger(node.span.end)
    && node.span.start >= 0
    && node.span.end <= parentText.length
    && node.span.start <= node.span.end) {
    const slice = parentText.slice(node.span.start, node.span.end);
    if (enc === 'XML_CDATA' || enc === 'XML_ENTITY_TEXT') {
      if (node.rawValue === undefined || slice === node.rawValue) {
        return parentText.slice(0, node.span.start) + encodedToken + parentText.slice(node.span.end);
      }
    } else if (slice.startsWith('"') && slice.endsWith('"')) {
      try {
        const parsedSlice = JSON.parse(slice);
        if (node.rawValue === undefined || parsedSlice === node.rawValue) {
          return parentText.slice(0, node.span.start) + encodedToken + parentText.slice(node.span.end);
        }
      } catch (_) {}
    }
  }

  // 2. Fallback: strict JSONPath traversal (never Object.hasOwnProperty on node.key)
  if (enc !== 'XML_CDATA' && enc !== 'XML_ENTITY_TEXT') {
    try {
      const parsedParent = JSON.parse(parentText);
      const effectiveParentPath = parentPath || node.parentPath || '$';
      const relPath = getRelativeJsonPath(node.path, effectiveParentPath);
      if (relPath) {
        setJsonPathValue(parsedParent, relPath, wireStringVal);
        const isIndented = parentText.includes('\n');
        return JSON.stringify(parsedParent, null, isIndented ? 2 : undefined);
      }
    } catch (_) {}
  }

  // 3. XML fallback if parent XML was reformatted externally
  if (enc === 'XML_CDATA' || enc === 'XML_ENTITY_TEXT') {
    const regions = scanXmlEmbeddedRegions(parentText, '$');
    const matched = regions.find(r => r.encoding === enc && r.key === node.key && (node.rawValue === undefined || r.rawValue === node.rawValue));
    if (matched) {
      return parentText.slice(0, matched.span.start) + encodedToken + parentText.slice(matched.span.end);
    }
  }

  return parentText;
}

/**
 * Cascades an edit from the deepest node in `nodePathChain` ([depth0Node, depth1Node, ...])
 * up through all intermediate parents back to `rootText`.
 *
 * @param {string} rootText
 * @param {(!Array<!AstNode>|!AstNode)} nodePathChain
 * @param {string} editedLeafText
 * @param {!SpliceOptions=} options
 * @returns {string}
 */
export function applyNestedPathEdit(rootText, nodePathChain, editedLeafText, options = {}) {
  const chain = Array.isArray(nodePathChain) ? nodePathChain : (nodePathChain ? [nodePathChain] : []);
  if (chain.length === 0) return editedLeafText;

  let currentText = editedLeafText;
  for (let i = chain.length - 1; i >= 0; i--) {
    const node = chain[i];
    const parentText = i === 0 ? rootText : chain[i - 1].unescapedValue;
    const isLeaf = i === chain.length - 1;
    /** @type {!SpliceOptions} */
    const stepOpts = isLeaf
      ? options
      : { parentPath: i > 0 ? chain[i - 1].path : '$' };
    currentText = spliceEmbeddedPayloadEdit(parentText, node, currentText, stepOpts);
  }
  return currentText;
}

/**
 * Applies edited text of a single child node back into its parent container text with optional validation.
 *
 * @param {string} parentText
 * @param {!AstNode} nodeDescriptor
 * @param {string} editedChildText
 * @param {!SpliceOptions=} options
 * @param {?AstNode=} parentDescriptor
 * @returns {string}
 */
export function applyNestedPayloadEdit(parentText, nodeDescriptor, editedChildText, options = {}, parentDescriptor = null) {
  if (!nodeDescriptor) return editedChildText;

  if (!options.forceInvalid) {
    const valResult = validatePayload(editedChildText, nodeDescriptor.format);
    if (!valResult.valid) {
      throw new Error(valResult.errorMessage || 'Invalid payload syntax');
    }
  }

  let wireStyleOverride = options.wireStyleOverride || null;
  if (!wireStyleOverride && options.minifyOnSave === true) {
    wireStyleOverride = 'compact';
  }

  return spliceEmbeddedPayloadEdit(parentText, nodeDescriptor, editedChildText, {
    wireStyleOverride,
    parentPath: parentDescriptor ? parentDescriptor.path : undefined
  });
}

/**
 * Cascades edits from a legacy lens stack frame list up to root wire text.
 *
 * @param {!Array<!LensStackFrame>} stackFrames
 * @param {string} deepestEditedText
 * @param {!SpliceOptions=} options
 * @returns {string}
 */
export function cascadeLensStackToRoot(stackFrames, deepestEditedText, options = {}) {
  if (!stackFrames || stackFrames.length === 0) return deepestEditedText;
  if (stackFrames.length === 1) return deepestEditedText;

  let currentText = deepestEditedText;
  for (let i = stackFrames.length - 1; i > 0; i--) {
    const childFrame = stackFrames[i];
    const parentFrame = stackFrames[i - 1];
    const parentText = parentFrame.text !== undefined ? parentFrame.text : (parentFrame.payload || '');
    const descriptor = childFrame.descriptor || childFrame.targetNode;
    const parentDescriptor = parentFrame.descriptor || parentFrame.targetNode || null;
    if (!descriptor) continue;
    currentText = applyNestedPayloadEdit(
      parentText,
      descriptor,
      currentText,
      i === stackFrames.length - 1 ? options : { forceInvalid: Boolean(options.forceInvalid) },
      parentDescriptor
    );
    if (parentFrame.text !== undefined) parentFrame.text = currentText;
    if (parentFrame.payload !== undefined) parentFrame.payload = currentText;
  }

  return currentText;
}

/**
 * Formats input text, discovers embedded payloads directly against that formatted text,
 * filters any overlapping spans, and slices into ordered code/embedded segments with zero placeholders.
 * Payloads exceeding MAX_POLYGLOT_SCAN_CHARS return a single raw text segment safely.
 *
 * @param {string} text
 * @param {number=} maxDepth
 * @param {(!Object<string, *>|string|!Array<string>|null)=} headers
 * @returns {!PolyglotDocument}
 */
export function buildPolyglotSegments(text, maxDepth = 5, headers = null) {
  if (typeof text !== 'string' || !text) {
    return { formattedText: '', format: 'text', charset: 'UTF-8', nodes: [], segments: [] };
  }

  if (text.length > MAX_POLYGLOT_SCAN_CHARS) {
    const charset = detectCharset(text.slice(0, 512), headers);
    return {
      formattedText: text,
      format: 'text',
      charset,
      nodes: [],
      segments: [{ type: 'code', text, format: 'text' }]
    };
  }

  const formattedText = formatPayload(text);
  const format = detectFormat(formattedText);
  const charset = detectCharset(formattedText, headers);
  const rawNodes = (format === 'json' || format === 'xml')
    ? discoverEmbeddedPayloads(formattedText, maxDepth, 0, '$')
    : [];

  const sorted = [...rawNodes].sort((a, b) => a.span.start - b.span.start);
  /** @type {!Array<!AstNode>} */
  const nodes = [];
  let lastEnd = 0;
  for (const node of sorted) {
    if (!node.span || node.span.start < lastEnd || node.span.end < node.span.start) continue;
    nodes.push(node);
    lastEnd = node.span.end;
  }

  /** @type {!Array<!PolyglotSegment>} */
  const segments = [];
  let cursor = 0;
  for (const node of nodes) {
    if (node.span.start > cursor) {
      segments.push({
        type: 'code',
        text: formattedText.slice(cursor, node.span.start),
        format
      });
    }
    segments.push({
      type: 'embedded',
      node
    });
    cursor = node.span.end;
  }
  if (cursor < formattedText.length) {
    segments.push({
      type: 'code',
      text: formattedText.slice(cursor),
      format
    });
  }

  return { formattedText, format, charset, nodes, segments };
}
