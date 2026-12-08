/**
 * Zero-DOM Java Map.toString() / Key-Value pseudo-JSON parser and formatter.
 * Preserves {key = value} KV notation without converting structures into JSON.
 */

/** @type {number} */
const MAX_DEPTH = 64;

/** @type {!Set<string>} */
const FORBIDDEN_KEYS = new Set(['__proto__', 'constructor', 'prototype']);

/**
 * Strict recursive-descent parser for Java Map.toString() and key-value pseudo-JSON.
 * Handles {key=val, nested={a=1, arr=[x, y]}} and {messages=null; deviations=[]}.
 * Returns null on empty, unbalanced, overly nested, or invalid input.
 *
 * @param {string} input
 * @returns {(!Object<string, *>|!Array<*>|null)}
 */
export function parsePseudoJson(input) {
  if (typeof input !== 'string') return null;
  const str = input.trim();
  if (!str) return null;
  if (!((str.startsWith('{') && str.endsWith('}')) || (str.startsWith('[') && str.endsWith(']')))) {
    return null;
  }

  let pos = 0;
  const len = str.length;

  /** @returns {void} */
  function skipWhitespace() {
    while (pos < len && /\s/.test(str[pos])) pos++;
  }

  /**
   * @param {string} quote
   * @returns {string}
   */
  function parseQuoted(quote) {
    pos++; // skip opening quote
    let res = '';
    while (pos < len) {
      const c = str[pos++];
      if (c === '\\') {
        if (pos >= len) {
          throw new Error('Unterminated escape in quoted string');
        }
        const esc = str[pos++];
        switch (esc) {
          case 'n': res += '\n'; break;
          case 'r': res += '\r'; break;
          case 't': res += '\t'; break;
          case 'b': res += '\b'; break;
          case 'f': res += '\f'; break;
          case '\\': res += '\\'; break;
          case '"': res += '"'; break;
          case "'": res += "'"; break;
          case 'u': {
            const hex = str.slice(pos, pos + 4);
            if (/^[0-9a-fA-F]{4}$/.test(hex)) {
              res += String.fromCharCode(parseInt(hex, 16));
              pos += 4;
            } else {
              res += 'u';
            }
            break;
          }
          default: res += esc; break;
        }
      } else if (c === quote) {
        return res;
      } else {
        res += c;
      }
    }
    throw new Error('Unterminated quoted string');
  }

  /** @returns {{ key: string, quoted: boolean }} */
  function parseKey() {
    skipWhitespace();
    if (pos >= len) {
      throw new Error('Unexpected end of input while reading key');
    }
    if (str[pos] === '"' || str[pos] === "'") {
      return { key: parseQuoted(str[pos]), quoted: true };
    }
    const start = pos;
    while (pos < len) {
      const c = str[pos];
      if (c === '=' || c === ':' || c === '}' || c === ']' || c === '{' || c === '[' || c === ',' || c === ';' || /\s/.test(c)) {
        break;
      }
      pos++;
    }
    const key = str.slice(start, pos).trim();
    if (!key) {
      throw new Error('Empty unquoted key');
    }
    return { key, quoted: false };
  }

  /**
   * @param {string} raw
   * @returns {(string|number|boolean|null)}
   */
  function coerceScalar(raw) {
    if (raw === 'null') return null;
    if (raw === 'true') return true;
    if (raw === 'false') return false;
    if (/^-?(?:0|[1-9]\d*)$/.test(raw)) {
      const num = Number(raw);
      if (Number.isSafeInteger(num)) return num;
    } else if (/^-?(?:0|[1-9]\d*)\.\d+(?:[eE][+-]?\d+)?$/.test(raw)) {
      const num = Number(raw);
      if (Number.isFinite(num)) return num;
    }
    return raw;
  }

  /**
   * @param {boolean} allowEmpty
   * @returns {(string|number|boolean|null)}
   */
  function parseLiteral(allowEmpty) {
    const start = pos;
    while (pos < len) {
      const c = str[pos];
      if (c === ',' || c === ';' || c === '}' || c === ']' || c === '{' || c === '[') {
        break;
      }
      if (c === '"' || c === "'") {
        throw new Error('Unexpected quote inside unquoted literal');
      }
      pos++;
    }
    const raw = str.slice(start, pos).trim();
    if (!raw && !allowEmpty) {
      throw new Error('Expected value');
    }
    return coerceScalar(raw);
  }

  /**
   * @param {boolean=} allowEmptyLiteral
   * @param {number=} depth
   * @returns {*}
   */
  function parseValue(allowEmptyLiteral = false, depth = 0) {
    if (depth > MAX_DEPTH) {
      throw new Error('Maximum nesting depth exceeded');
    }
    skipWhitespace();
    if (pos >= len) {
      throw new Error('Unexpected end of input while reading value');
    }
    const c = str[pos];
    if (c === '{') return parseObject(depth);
    if (c === '[') return parseArray(depth);
    if (c === '"' || c === "'") return parseQuoted(c);
    return parseLiteral(allowEmptyLiteral);
  }

  /**
   * @param {number} depth
   * @returns {!Object<string, *>}
   */
  function parseObject(depth) {
    pos++; // skip '{'
    /** @type {!Object<string, *>} */
    const obj = {};
    skipWhitespace();
    if (pos < len && str[pos] === '}') {
      pos++;
      return obj;
    }
    while (pos < len) {
      const { key } = parseKey();
      skipWhitespace();
      if (pos >= len || (str[pos] !== '=' && str[pos] !== ':')) {
        throw new Error('Expected = or : after key');
      }
      pos++; // skip '=' or ':'
      const val = parseValue(true, depth + 1);
      if (!FORBIDDEN_KEYS.has(key)) {
        Object.defineProperty(obj, key, {
          value: val,
          enumerable: true,
          writable: true,
          configurable: true
        });
      }
      skipWhitespace();
      if (pos >= len) {
        throw new Error('Unterminated object');
      }
      if (str[pos] === '}') {
        pos++;
        return obj;
      }
      if (str[pos] === ',' || str[pos] === ';') {
        pos++;
        skipWhitespace();
        if (pos >= len) {
          throw new Error('Trailing separator at end of input');
        }
        continue;
      }
      throw new Error(`Unexpected character '${str[pos]}' in object`);
    }
    throw new Error('Unterminated object');
  }

  /**
   * @param {number} depth
   * @returns {!Array<*>}
   */
  function parseArray(depth) {
    pos++; // skip '['
    /** @type {!Array<*>} */
    const arr = [];
    skipWhitespace();
    if (pos < len && str[pos] === ']') {
      pos++;
      return arr;
    }
    while (pos < len) {
      const item = parseValue(false, depth + 1);
      arr.push(item);
      skipWhitespace();
      if (pos >= len) {
        throw new Error('Unterminated array');
      }
      if (str[pos] === ']') {
        pos++;
        return arr;
      }
      if (str[pos] === ',' || str[pos] === ';') {
        pos++;
        skipWhitespace();
        if (pos >= len) {
          throw new Error('Trailing separator at end of input');
        }
        continue;
      }
      throw new Error(`Unexpected character '${str[pos]}' in array`);
    }
    throw new Error('Unterminated array');
  }

  try {
    const parsed = parseValue(false, 0);
    skipWhitespace();
    if (pos !== len) {
      return null;
    }
    return (parsed && typeof parsed === 'object')
      ? /** @type {(!Object<string, *>|!Array<*>)} */ (parsed)
      : null;
  } catch (_) {
    return null;
  }
}

/**
 * @param {string} key
 * @returns {string}
 */
function formatPseudoKey(key) {
  if (/^[a-zA-Z0-9_.-]+$/.test(key)) {
    return key;
  }
  return JSON.stringify(key);
}

/**
 * @param {string} val
 * @returns {string}
 */
function formatPseudoString(val) {
  if (val === '' || val === 'null' || val === 'true' || val === 'false') {
    return JSON.stringify(val);
  }
  if (/^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$/.test(val)) {
    return JSON.stringify(val);
  }
  if (/^\s|\s$/.test(val) || /[,;{}[\]="\'\n\r\t]/.test(val)) {
    return JSON.stringify(val);
  }
  return val;
}

/**
 * @param {*} val
 * @param {string} indentUnit
 * @param {number} depth
 * @returns {string}
 */
function formatPseudoValue(val, indentUnit, depth) {
  if (val === null || val === undefined) return 'null';
  if (typeof val === 'boolean' || typeof val === 'number') return String(val);
  if (typeof val === 'string') return formatPseudoString(val);
  if (depth >= MAX_DEPTH) {
    return Array.isArray(val) ? '[...]' : '{...}';
  }

  if (Array.isArray(val)) {
    if (val.length === 0) return '[]';
    const childIndent = indentUnit.repeat(depth + 1);
    const closeIndent = indentUnit.repeat(depth);
    const items = val.map(item => `${childIndent}${formatPseudoValue(item, indentUnit, depth + 1)}`);
    return `[\n${items.join(',\n')}\n${closeIndent}]`;
  }

  const objVal = /** @type {!Object<string, *>} */ (val);
  const keys = Object.keys(objVal);
  if (keys.length === 0) return '{}';
  const childIndent = indentUnit.repeat(depth + 1);
  const closeIndent = indentUnit.repeat(depth);
  const lines = keys.map(
    k => `${childIndent}${formatPseudoKey(k)} = ${formatPseudoValue(objVal[k], indentUnit, depth + 1)}`
  );
  return `{\n${lines.join(',\n')}\n${closeIndent}}`;
}

/**
 * Formats a Java Map.toString() / KV pseudo-JSON structure for readable multi-line {key = value} display
 * without converting it into JSON.
 *
 * @param {(string|!Object<string, *>|!Array<*>|null)} input
 * @param {(number|string)=} indent
 * @returns {string}
 */
export function formatPseudoJson(input, indent = 2) {
  if (input === null || input === undefined) return '';
  let parsed;
  if (typeof input === 'string') {
    parsed = parsePseudoJson(input);
    if (parsed === null) return input;
  } else if (typeof input === 'object') {
    parsed = input;
  } else {
    return String(input);
  }

  const indentUnit = typeof indent === 'number'
    ? ' '.repeat(Math.max(0, indent))
    : (typeof indent === 'string' ? indent : '  ');
  return formatPseudoValue(parsed, indentUnit, 0);
}
