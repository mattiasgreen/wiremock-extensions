/**
 * Unified Code Editor engine supporting the zero-DOM-bloat CSS Custom Highlight API (`highlight-api`)
 * and the fallback Dual-Layer `<pre>` + `<textarea>` engine (`legacy-duallayer`).
 * Pure in-memory engine preference state (no localStorage).
 */
import {
  detectFormat,
  formatPayload,
  highlightPayload,
  minifyXml,
  tokenizeOffsets,
  MAX_HIGHLIGHT_PAYLOAD_CHARS
} from './highlighter.js';

/**
 * @typedef {{
 *   value: (string|undefined),
 *   format: (string|undefined),
 *   readOnly: (boolean|undefined),
 *   engine: (?string|undefined),
 *   onChange: (?function(string): void|undefined),
 *   onSaveShortcut: (?function(string): void|undefined)
 * }}
 */
export let CodeEditorOptions;

/**
 * @typedef {{
 *   getValue: function(): string,
 *   setValue: function(string): void,
 *   setFormat: function(string): void,
 *   formatCode: function(): string,
 *   compactCode: function(): string,
 *   getEngine: function(): string,
 *   setEngine: function(string): string,
 *   focus: function(): void,
 *   destroy: function(): void
 * }}
 */
export let CodeEditorController;

/**
 * @typedef {{
 *   getValue: function(): string,
 *   setValue: function(string, boolean=): void,
 *   setFormat: function(string): void,
 *   focus: function(): void,
 *   destroy: function(): void
 * }}
 */
let EditorAdapter;

/**
 * @typedef {{
 *   value: string,
 *   start: number,
 *   end: number
 * }}
 */
let HistorySnapshot;

/**
 * @typedef {{
 *   getCurrent: function(): !HistorySnapshot,
 *   record: function(string, number, number, number=, number=): void,
 *   undo: function(): ?HistorySnapshot,
 *   redo: function(): ?HistorySnapshot,
 *   reset: function(string): void
 * }}
 */
let UndoHistory;

/**
 * @typedef {{
 *   onValueChanged: function(string): void,
 *   onSaveShortcut: function(string): void
 * }}
 */
let EditorHooks;

/**
 * @typedef {{
 *   start: number,
 *   end: number,
 *   replacement: string,
 *   nextStart: number,
 *   nextEnd: number
 * }}
 */
let TextEditPatch;

/**
 * @typedef {{
 *   start: number,
 *   end: number
 * }}
 */
let SelectionOffsets;

/**
 * @typedef {{
 *   container: !Element,
 *   textNode: !Text,
 *   rangesByType: !Map<string, !Array<!StaticRange>>
 * }}
 */
let HighlightRegistryEntry;

/** @const {!Array<string>} */
const HIGHLIGHT_TOKEN_TYPES = [
  'key',
  'string',
  'number',
  'bool',
  'null',
  'punct',
  'xml-tag',
  'xml-attr',
  'xml-val',
  'comment'
];

/** @type {string} */
let defaultEngine = 'highlight-api';
/** @type {number} */
let nextInstanceId = 0;

/**
 * Registry of mounted highlight-api instances so global CSS.highlights merges cleanly across editors.
 * Detached entries are pruned automatically on sync.
 *
 * @const {!Map<number, !HighlightRegistryEntry>}
 */
const highlightRegistry = new Map();

/**
 * Checks whether the browser supports the CSS Custom Highlight API with StaticRange.
 *
 * @returns {boolean}
 */
export function isHighlightApiSupported() {
  return typeof CSS !== 'undefined'
    && Boolean(CSS['highlights'])
    && typeof Highlight !== 'undefined'
    && typeof StaticRange !== 'undefined';
}

/**
 * Returns the current in-memory default code editor engine.
 *
 * @returns {string}
 */
export function getEditorEngine() {
  return defaultEngine;
}

/**
 * Sets the in-memory default code editor engine.
 *
 * @param {string} engine
 * @returns {string}
 */
export function setEditorEngine(engine) {
  if (engine !== 'highlight-api' && engine !== 'legacy-duallayer') {
    throw new Error(`Invalid code editor engine: ${engine}`);
  }
  defaultEngine = engine;
  return defaultEngine;
}

/** @const {number} */
const MAX_UNDO_HISTORY = 100;

/**
 * Creates a lightweight bounded undo/redo history stack (max 100 snapshots)
 * storing text and selection offsets without deprecated `document.execCommand`.
 *
 * @param {string} initialValue
 * @returns {!UndoHistory}
 */
function createUndoHistory(initialValue) {
  /** @type {!Array<!HistorySnapshot>} */
  let past = [];
  /** @type {!Array<!HistorySnapshot>} */
  let future = [];
  /** @type {!HistorySnapshot} */
  let current = { value: initialValue, start: 0, end: 0 };

  return {
    getCurrent: () => current,
    record: (nextValue, nextStart, nextEnd, beforeStart, beforeEnd) => {
      if (nextValue === current.value) {
        current = { value: nextValue, start: nextStart, end: nextEnd };
        return;
      }
      /** @type {!HistorySnapshot} */
      const prevSnap = {
        value: current.value,
        start: beforeStart !== undefined ? beforeStart : current.start,
        end: beforeEnd !== undefined ? beforeEnd : current.end
      };
      past.push(prevSnap);
      if (past.length > MAX_UNDO_HISTORY) {
        past.shift();
      }
      current = { value: nextValue, start: nextStart, end: nextEnd };
      future = [];
    },
    undo: () => {
      if (past.length === 0) return null;
      future.push(current);
      if (future.length > MAX_UNDO_HISTORY) {
        future.shift();
      }
      current = /** @type {!HistorySnapshot} */ (past.pop());
      return current;
    },
    redo: () => {
      if (future.length === 0) return null;
      past.push(current);
      if (past.length > MAX_UNDO_HISTORY) {
        past.shift();
      }
      current = /** @type {!HistorySnapshot} */ (future.pop());
      return current;
    },
    reset: (val) => {
      past = [];
      future = [];
      current = { value: val, start: 0, end: 0 };
    }
  };
}

/** @returns {void} */
function ensureDualLayerStylesInjected() {
  if (typeof document === 'undefined' || !document.head) return;
  if (document.getElementById('wm-dual-layer-styles')) return;

  const styleEl = document.createElement('style');
  styleEl.id = 'wm-dual-layer-styles';
  styleEl.textContent = `
    .dual-layer-editor-wrapper {
      position: relative;
      width: 100%;
      height: 100%;
      flex: 1 1 0%;
      min-height: 120px;
      display: flex;
      flex-direction: column;
      box-sizing: border-box;
      overflow: hidden;
      background: var(--bg-code, #0b1120);
      border: 1px solid var(--border-color, #334155);
      border-radius: 6px;
    }
    .dual-layer-backdrop,
    .dual-layer-input {
      position: absolute !important;
      inset: 0 !important;
      width: 100% !important;
      height: 100% !important;
      margin: 0 !important;
      padding: 12px 14px !important;
      font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, "Liberation Mono", "Courier New", monospace !important;
      font-size: 0.85rem !important;
      line-height: 1.5 !important;
      letter-spacing: normal !important;
      tab-size: 2 !important;
      white-space: pre !important;
      word-break: normal !important;
      overflow-wrap: normal !important;
      box-sizing: border-box !important;
      border: none !important;
    }
    .dual-layer-backdrop {
      pointer-events: none !important;
      overflow: hidden !important;
      background: transparent !important;
      color: var(--text-color, #e2e8f0);
      z-index: 1;
    }
    .dual-layer-backdrop code {
      font-family: inherit !important;
      font-size: inherit !important;
      line-height: inherit !important;
      letter-spacing: inherit !important;
      white-space: inherit !important;
      word-break: inherit !important;
      overflow-wrap: inherit !important;
      box-sizing: border-box !important;
      background: transparent !important;
      padding: 0 !important;
    }
    .dual-layer-input {
      z-index: 2;
      resize: none !important;
      outline: none !important;
      overflow: auto !important;
    }
    .dual-layer-editor-wrapper.mode-rich .dual-layer-input,
    .dual-layer-editor-wrapper.mode-raw .dual-layer-input {
      background: transparent !important;
      color: transparent !important;
      -webkit-text-fill-color: transparent !important;
      caret-color: var(--text-color, #f8fafc) !important;
    }
    .dual-layer-editor-wrapper.mode-rich .dual-layer-input::selection,
    .dual-layer-editor-wrapper.mode-raw .dual-layer-input::selection {
      background: rgba(56, 189, 248, 0.35) !important;
      color: transparent !important;
      -webkit-text-fill-color: transparent !important;
    }
    .dual-layer-editor-wrapper.mode-rich .dual-layer-backdrop,
    .dual-layer-editor-wrapper.mode-raw .dual-layer-backdrop {
      display: block !important;
    }
    .dual-layer-editor-wrapper.mode-plain .dual-layer-input,
    .dual-layer-editor-wrapper.mode-degraded .dual-layer-input {
      background: var(--bg-code, #0b1120) !important;
      color: var(--text-color, #f8fafc) !important;
      -webkit-text-fill-color: initial !important;
      caret-color: var(--text-color, #f8fafc) !important;
    }
    .dual-layer-editor-wrapper.mode-plain .dual-layer-backdrop,
    .dual-layer-editor-wrapper.mode-degraded .dual-layer-backdrop {
      display: none !important;
    }
  `;
  document.head.appendChild(styleEl);
}

/** @returns {void} */
function ensureHighlightStylesInjected() {
  if (typeof document === 'undefined' || !document.head) return;
  if (document.getElementById('wm-highlight-api-styles')) return;

  const styleEl = document.createElement('style');
  styleEl.id = 'wm-highlight-api-styles';
  styleEl.textContent = `
    .code-editor-surface.engine-highlight-api {
      display: flex;
      flex: 1 1 0%;
      width: 100%;
      min-height: 120px;
      background: var(--bg-code, #0b1120);
      border: 1px solid var(--border-color, #334155);
      border-radius: 6px;
      overflow: hidden;
      font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, "Liberation Mono", "Courier New", monospace;
      font-size: 0.85rem;
      line-height: 1.5;
    }
    .code-editor-gutter {
      flex: 0 0 auto;
      min-width: 36px;
      padding: 12px 8px;
      text-align: right;
      color: var(--text-muted, #64748b);
      background: rgba(15, 23, 42, 0.55);
      border-right: 1px solid var(--border-color, #334155);
      user-select: none;
      overflow: hidden;
      white-space: pre;
      font-family: inherit;
      font-size: inherit;
      line-height: inherit;
    }
    .code-editor-pre {
      flex: 1 1 0%;
      margin: 0;
      padding: 12px 14px;
      overflow: auto;
      outline: none;
      white-space: pre;
      tab-size: 2;
      color: var(--text-color, #e2e8f0);
      background: transparent;
      font-family: inherit;
      font-size: inherit;
      line-height: inherit;
    }
    ::highlight(wm-hl-key) { color: #7dd3fc; }
    ::highlight(wm-hl-string) { color: #86efac; }
    ::highlight(wm-hl-number) { color: #fbbf24; }
    ::highlight(wm-hl-bool) { color: #f472b6; }
    ::highlight(wm-hl-null) { color: #94a3b8; }
    ::highlight(wm-hl-punct) { color: #94a3b8; }
    ::highlight(wm-hl-xml-tag) { color: #38bdf8; }
    ::highlight(wm-hl-xml-attr) { color: #fbbf24; }
    ::highlight(wm-hl-xml-val) { color: #34d399; }
    ::highlight(wm-hl-comment) { color: #94a3b8; font-style: italic; }
  `;
  document.head.appendChild(styleEl);
}

/**
 * Prunes any highlight registry entries whose DOM container or text node is detached
 * before rebuilding global `CSS.highlights`.
 *
 * @returns {void}
 */
function syncGlobalCssHighlights() {
  if (!isHighlightApiSupported()) return;

  /** @type {!Array<number>} */
  const staleIds = [];
  highlightRegistry.forEach((entry, id) => {
    if (!entry.container.isConnected || !entry.textNode.isConnected) {
      staleIds.push(id);
    }
  });
  for (let i = 0; i < staleIds.length; i++) {
    highlightRegistry.delete(staleIds[i]);
  }

  for (const type of HIGHLIGHT_TOKEN_TYPES) {
    /** @type {!Array<!StaticRange>} */
    const merged = [];
    for (const entry of highlightRegistry.values()) {
      const list = entry.rangesByType.get(type);
      if (list && list.length > 0) {
        for (let i = 0; i < list.length; i++) {
          const range = list[i];
          if (range.startContainer && range.startContainer.isConnected) {
            merged.push(range);
          }
        }
      }
    }
    const key = `wm-hl-${type}`;
    if (merged.length > 0) {
      CSS['highlights'].set(key, new Highlight(...merged));
    } else {
      CSS['highlights'].delete(key);
    }
  }
}

/**
 * Computes a line-aligned indentation or outdentation edit patch for Tab / Shift+Tab.
 *
 * @param {string} text
 * @param {number} selStart
 * @param {number} selEnd
 * @param {boolean} isShift
 * @returns {!TextEditPatch}
 */
export function computeIndentEdit(text, selStart, selEnd, isShift) {
  const blockStart = selStart === 0 ? 0 : text.lastIndexOf('\n', selStart - 1) + 1;
  const rawBlockEnd = text.indexOf('\n', selEnd);
  const blockEnd = rawBlockEnd < 0 ? text.length : rawBlockEnd;
  const block = text.slice(blockStart, blockEnd);
  const lines = block.split('\n');

  let removedFirst = 0;
  let totalDelta = 0;
  const updatedLines = lines.map((line, idx) => {
    if (!isShift) {
      totalDelta += 2;
      if (idx === 0) removedFirst = 2;
      return '  ' + line;
    }
    let removeCount = 0;
    if (line.startsWith('  ')) removeCount = 2;
    else if (line.startsWith(' ') || line.startsWith('\t')) removeCount = 1;
    if (idx === 0) removedFirst = -removeCount;
    totalDelta -= removeCount;
    return line.slice(removeCount);
  });

  const replacement = updatedLines.join('\n');
  const nextStart = Math.max(blockStart, selStart + removedFirst);
  const nextEnd = Math.max(nextStart, selEnd + totalDelta);
  return { start: blockStart, end: blockEnd, replacement, nextStart, nextEnd };
}

/**
 * @param {string} text
 * @param {number} selStart
 * @param {number} selEnd
 * @returns {!TextEditPatch}
 */
function computeEnterEdit(text, selStart, selEnd) {
  const lineStart = selStart === 0 ? 0 : text.lastIndexOf('\n', selStart - 1) + 1;
  const linePrefix = text.slice(lineStart, selStart);
  const indentMatch = linePrefix.match(/^[ ]*/);
  const baseIndent = indentMatch ? indentMatch[0] : '';
  const trimmedBefore = linePrefix.trimEnd();
  const extra = (trimmedBefore.endsWith('{') || trimmedBefore.endsWith('[')) ? '  ' : '';
  const insertion = '\n' + baseIndent + extra;
  const caret = selStart + insertion.length;
  return { start: selStart, end: selEnd, replacement: insertion, nextStart: caret, nextEnd: caret };
}

/**
 * @param {!HTMLElement} containerEl
 * @param {string} initialValue
 * @param {string} initialFormat
 * @param {boolean} readOnly
 * @param {!EditorHooks} hooks
 * @returns {!EditorAdapter}
 */
function createHighlightApiAdapter(containerEl, initialValue, initialFormat, readOnly, hooks) {
  ensureHighlightStylesInjected();

  const instanceId = ++nextInstanceId;
  const surfaceEl = document.createElement('div');
  surfaceEl.className = 'code-editor-surface engine-highlight-api';
  surfaceEl.setAttribute('data-engine', 'highlight-api');

  const gutterEl = document.createElement('div');
  gutterEl.className = 'code-editor-gutter';
  gutterEl.setAttribute('aria-hidden', 'true');

  const preEl = document.createElement('pre');
  preEl.className = 'code-editor-pre';
  preEl.spellcheck = false;
  preEl.setAttribute('data-testid', 'code-editor-input');
  preEl.setAttribute('role', 'textbox');
  preEl.setAttribute('aria-multiline', 'true');
  preEl.setAttribute('aria-label', 'Payload editor');
  preEl.tabIndex = 0;

  let needsPlainTextPolyfill = false;
  if (readOnly) {
    preEl.contentEditable = 'false';
  } else {
    preEl.contentEditable = 'plaintext-only';
    if (preEl.contentEditable !== 'plaintext-only') {
      preEl.contentEditable = 'true';
      needsPlainTextPolyfill = true;
    }
  }

  /** @type {!Text} */
  let textNode = document.createTextNode(initialValue);
  preEl.appendChild(textNode);

  surfaceEl.appendChild(gutterEl);
  surfaceEl.appendChild(preEl);
  containerEl.replaceChildren(surfaceEl);

  let format = initialFormat;
  let lastLineCount = -1;
  let lastGutterScrollbarPad = -1;
  let isComposing = false;
  /** @type {!UndoHistory} */
  const history = createUndoHistory(initialValue);

  /** @returns {void} */
  function syncGutterScrollbarPadding() {
    const hScrollbar = Math.max(0, preEl.offsetHeight - preEl.clientHeight);
    if (hScrollbar !== lastGutterScrollbarPad) {
      lastGutterScrollbarPad = hScrollbar;
      gutterEl.style.paddingBottom = `${12 + hScrollbar}px`;
    }
  }

  /**
   * @param {string} val
   * @returns {void}
   */
  function updateGutter(val) {
    const lineCount = Math.max(1, val.split('\n').length);
    if (lineCount !== lastLineCount) {
      lastLineCount = lineCount;
      /** @type {!Array<string>} */
      const nums = new Array(lineCount);
      for (let i = 0; i < lineCount; i++) {
        nums[i] = String(i + 1);
      }
      gutterEl.textContent = nums.join('\n');
    }
    syncGutterScrollbarPadding();
  }

  /**
   * @param {string} val
   * @returns {void}
   */
  function updateHighlights(val) {
    if (!isHighlightApiSupported()) return;
    /** @type {!Map<string, !Array<!StaticRange>>} */
    const rangesByType = new Map();
    const resolvedFmt = (format === 'json' || format === 'xml' || format === 'kv') ? format : detectFormat(val);
    if (val.length <= MAX_HIGHLIGHT_PAYLOAD_CHARS && (resolvedFmt === 'json' || resolvedFmt === 'xml' || resolvedFmt === 'kv')) {
      const tokens = tokenizeOffsets(val, resolvedFmt);
      const textLen = textNode.length;
      for (let i = 0; i < tokens.length; i++) {
        const tok = tokens[i];
        if (tok.start >= 0 && tok.end <= textLen && tok.start < tok.end) {
          let list = rangesByType.get(tok.type);
          if (!list) {
            list = [];
            rangesByType.set(tok.type, list);
          }
          const StaticRangeCtor = /** @type {function(new:StaticRange, !Object)} */ (StaticRange);
          list.push(new StaticRangeCtor({
            startContainer: textNode,
            startOffset: tok.start,
            endContainer: textNode,
            endOffset: tok.end
          }));
        }
      }
    }
    highlightRegistry.set(instanceId, {
      container: preEl,
      textNode,
      rangesByType
    });
    syncGlobalCssHighlights();
  }

  /**
   * @param {!Node} node
   * @returns {string}
   */
  function extractPlainText(node) {
    if (node.nodeType === 3) return /** @type {!Text} */ (node).data;
    let out = '';
    for (let i = 0; i < node.childNodes.length; i++) {
      const child = node.childNodes[i];
      if (child.nodeType === 3) {
        out += /** @type {!Text} */ (child).data;
      } else if (child.nodeName === 'BR') {
        out += '\n';
      } else {
        if (child.nodeName === 'DIV' && out.length > 0 && !out.endsWith('\n')) {
          out += '\n';
        }
        out += extractPlainText(child);
      }
    }
    return out;
  }

  /**
   * Computes the plain-text character offset of a DOM boundary `(targetNode, targetOffset)`
   * inside `preEl`, matching `extractPlainText` newline rules so normalization preserves caret position.
   *
   * @param {?Node} targetNode
   * @param {number} targetOffset
   * @returns {number}
   */
  function resolveOffsetFromDom(targetNode, targetOffset) {
    if (targetNode === textNode && preEl.childNodes.length === 1 && preEl.firstChild === textNode) {
      return Math.min(textNode.length, Math.max(0, targetOffset));
    }
    let acc = '';
    let found = false;

    /**
     * @param {!Node} node
     * @returns {void}
     */
    function walk(node) {
      if (found) return;
      if (node === targetNode) {
        if (node.nodeType === 3) {
          const data = /** @type {!Text} */ (node).data;
          acc += data.slice(0, Math.min(data.length, Math.max(0, targetOffset)));
          found = true;
          return;
        }
        const limit = Math.min(node.childNodes.length, Math.max(0, targetOffset));
        for (let i = 0; i < limit; i++) {
          const child = node.childNodes[i];
          if (child.nodeName === 'DIV' && acc.length > 0 && !acc.endsWith('\n')) {
            acc += '\n';
          }
          acc += extractPlainText(child);
        }
        found = true;
        return;
      }

      if (node.nodeType === 3) {
        acc += /** @type {!Text} */ (node).data;
        return;
      }
      if (node.nodeName === 'BR') {
        acc += '\n';
        return;
      }
      for (let i = 0; i < node.childNodes.length; i++) {
        if (found) return;
        const child = node.childNodes[i];
        if (child.nodeName === 'DIV' && acc.length > 0 && !acc.endsWith('\n')) {
          acc += '\n';
        }
        walk(child);
      }
    }

    walk(preEl);
    return found ? acc.length : textNode.length;
  }

  /** @returns {?SelectionOffsets} */
  function getActiveSelectionOffsets() {
    const sel = typeof window !== 'undefined' && window.getSelection ? window.getSelection() : null;
    if (!sel || sel.rangeCount === 0) {
      return null;
    }
    const range = sel.getRangeAt(0);
    if (!preEl.contains(range.startContainer) || !preEl.contains(range.endContainer)) {
      return null;
    }
    const start = resolveOffsetFromDom(range.startContainer, range.startOffset);
    const end = resolveOffsetFromDom(range.endContainer, range.endOffset);
    return start <= end ? { start, end } : { start: end, end: start };
  }

  /** @returns {!SelectionOffsets} */
  function getSelectionOffsets() {
    const active = getActiveSelectionOffsets();
    return active || { start: textNode.length, end: textNode.length };
  }

  /**
   * @param {number} start
   * @param {number} end
   * @returns {void}
   */
  function setSelectionOffsets(start, end) {
    const sel = typeof window !== 'undefined' && window.getSelection ? window.getSelection() : null;
    if (!sel) return;
    const len = textNode.length;
    const s = Math.max(0, Math.min(len, start));
    const e = Math.max(s, Math.min(len, end));
    const range = document.createRange();
    range.setStart(textNode, s);
    range.setEnd(textNode, e);
    sel.removeAllRanges();
    sel.addRange(range);
  }

  /** @returns {void} */
  function normalizeTextNode() {
    if (isComposing) return;
    if (preEl.childNodes.length === 1 && preEl.firstChild && preEl.firstChild.nodeType === 3) {
      textNode = /** @type {!Text} */ (preEl.firstChild);
      return;
    }
    const savedOffsets = getActiveSelectionOffsets();
    const plain = extractPlainText(preEl);
    textNode = document.createTextNode(plain);
    preEl.replaceChildren(textNode);
    if (savedOffsets) {
      setSelectionOffsets(savedOffsets.start, savedOffsets.end);
    }
  }

  /**
   * @param {!HistorySnapshot} snap
   * @returns {void}
   */
  function applyHistorySnapshot(snap) {
    textNode.data = snap.value;
    if (preEl.childNodes.length !== 1 || preEl.firstChild !== textNode) {
      preEl.replaceChildren(textNode);
    }
    setSelectionOffsets(snap.start, snap.end);
    updateGutter(snap.value);
    updateHighlights(snap.value);
    hooks.onValueChanged(snap.value);
  }

  /**
   * @param {number} start
   * @param {number} end
   * @param {string} replacement
   * @param {number} nextStart
   * @param {number} nextEnd
   * @param {number=} beforeStart
   * @param {number=} beforeEnd
   * @returns {void}
   */
  function spliceEdit(start, end, replacement, nextStart, nextEnd, beforeStart, beforeEnd) {
    const prev = textNode.data;
    const next = prev.slice(0, start) + replacement + prev.slice(end);
    history.record(next, nextStart, nextEnd, beforeStart !== undefined ? beforeStart : start, beforeEnd !== undefined ? beforeEnd : end);
    textNode.data = next;
    setSelectionOffsets(nextStart, nextEnd);
    updateGutter(next);
    updateHighlights(next);
    hooks.onValueChanged(next);
  }

  /** @returns {void} */
  const onScroll = () => {
    syncGutterScrollbarPadding();
    gutterEl.scrollTop = preEl.scrollTop;
  };

  /** @returns {void} */
  const onCompositionStart = () => {
    isComposing = true;
  };

  /** @returns {void} */
  const onCompositionEnd = () => {
    isComposing = false;
    normalizeTextNode();
    const val = textNode.data;
    const sel = getSelectionOffsets();
    history.record(val, sel.start, sel.end);
    updateGutter(val);
    updateHighlights(val);
    hooks.onValueChanged(val);
  };

  /** @returns {void} */
  const onInput = () => {
    if (isComposing) return;
    normalizeTextNode();
    const val = textNode.data;
    const sel = getSelectionOffsets();
    history.record(val, sel.start, sel.end);
    updateGutter(val);
    updateHighlights(val);
    hooks.onValueChanged(val);
  };

  /** @param {!Event} evt */
  const onKeyDown = (evt) => {
    const e = /** @type {!KeyboardEvent} */ (evt);
    const keyLower = e.key.toLowerCase();
    if ((e.ctrlKey || e.metaKey) && !e.altKey && keyLower === 's') {
      e.preventDefault();
      hooks.onSaveShortcut(textNode.data);
      return;
    }
    if (readOnly) return;

    if ((e.ctrlKey || e.metaKey) && !e.altKey && keyLower === 'z' && !e.shiftKey) {
      e.preventDefault();
      const snap = history.undo();
      if (snap) applyHistorySnapshot(snap);
      return;
    }

    if ((e.ctrlKey || e.metaKey) && !e.altKey && ((keyLower === 'z' && e.shiftKey) || (keyLower === 'y' && !e.shiftKey))) {
      e.preventDefault();
      const snap = history.redo();
      if (snap) applyHistorySnapshot(snap);
      return;
    }

    if (e.key === 'Tab') {
      e.preventDefault();
      const { start, end } = getSelectionOffsets();
      if (!e.shiftKey && start === end) {
        spliceEdit(start, end, '  ', start + 2, start + 2, start, end);
      } else {
        const edit = computeIndentEdit(textNode.data, start, end, e.shiftKey);
        spliceEdit(edit.start, edit.end, edit.replacement, edit.nextStart, edit.nextEnd, start, end);
      }
      return;
    }

    if (e.key === 'Enter') {
      e.preventDefault();
      const { start, end } = getSelectionOffsets();
      const edit = computeEnterEdit(textNode.data, start, end);
      spliceEdit(edit.start, edit.end, edit.replacement, edit.nextStart, edit.nextEnd, start, end);
    }
  };

  /** @param {!Event} evt */
  const onPaste = (evt) => {
    if (readOnly || !needsPlainTextPolyfill) return;
    const e = /** @type {!ClipboardEvent} */ (evt);
    e.preventDefault();
    const pasteText = e.clipboardData ? e.clipboardData.getData('text/plain') : '';
    const { start, end } = getSelectionOffsets();
    spliceEdit(start, end, pasteText, start + pasteText.length, start + pasteText.length);
  };

  /** @param {!Event} evt */
  const onBeforeInput = (evt) => {
    if (readOnly || !needsPlainTextPolyfill) return;
    const e = /** @type {!InputEvent} */ (evt);
    if (e.inputType === 'insertFromPaste' || e.inputType === 'formatBold' || e.inputType === 'formatItalic') {
      e.preventDefault();
      if (e.inputType === 'insertFromPaste' && e.dataTransfer) {
        const pasteText = e.dataTransfer.getData('text/plain') || '';
        const { start, end } = getSelectionOffsets();
        spliceEdit(start, end, pasteText, start + pasteText.length, start + pasteText.length);
      }
    }
  };

  preEl.addEventListener('scroll', onScroll);
  preEl.addEventListener('compositionstart', onCompositionStart);
  preEl.addEventListener('compositionend', onCompositionEnd);
  preEl.addEventListener('input', onInput);
  preEl.addEventListener('keydown', onKeyDown);
  preEl.addEventListener('paste', onPaste);
  preEl.addEventListener('beforeinput', onBeforeInput);

  updateGutter(initialValue);
  updateHighlights(initialValue);

  return {
    getValue: () => textNode.data,
    setValue: (val, recordHistory = false) => {
      if (recordHistory) {
        const sel = getSelectionOffsets();
        history.record(val, val.length, val.length, sel.start, sel.end);
      } else {
        history.reset(val);
      }
      textNode.data = val;
      if (preEl.childNodes.length !== 1 || preEl.firstChild !== textNode) {
        preEl.replaceChildren(textNode);
      }
      updateGutter(val);
      updateHighlights(val);
    },
    setFormat: (fmt) => {
      format = fmt;
      updateHighlights(textNode.data);
    },
    focus: () => {
      if (typeof requestAnimationFrame === 'function') {
        requestAnimationFrame(() => preEl.focus({ preventScroll: true }));
      } else {
        preEl.focus({ preventScroll: true });
      }
    },
    destroy: () => {
      preEl.removeEventListener('scroll', onScroll);
      preEl.removeEventListener('compositionstart', onCompositionStart);
      preEl.removeEventListener('compositionend', onCompositionEnd);
      preEl.removeEventListener('input', onInput);
      preEl.removeEventListener('keydown', onKeyDown);
      preEl.removeEventListener('paste', onPaste);
      preEl.removeEventListener('beforeinput', onBeforeInput);
      highlightRegistry.delete(instanceId);
      syncGlobalCssHighlights();
    }
  };
}

/**
 * @param {!HTMLElement} containerEl
 * @param {string} initialValue
 * @param {string} initialFormat
 * @param {boolean} readOnly
 * @param {!EditorHooks} hooks
 * @returns {!EditorAdapter}
 */
function createLegacyDualLayerAdapter(containerEl, initialValue, initialFormat, readOnly, hooks) {
  ensureDualLayerStylesInjected();
  const wrapper = document.createElement('div');
  wrapper.className = 'dual-layer-editor-wrapper mode-rich';

  const backdrop = document.createElement('pre');
  backdrop.className = 'dual-layer-backdrop';
  backdrop.setAttribute('aria-hidden', 'true');

  const code = document.createElement('code');
  code.className = 'dual-layer-code';
  backdrop.appendChild(code);

  const textarea = document.createElement('textarea');
  textarea.className = 'dual-layer-input code-input';
  textarea.setAttribute('data-testid', 'code-editor-input');
  textarea.setAttribute('aria-label', 'Payload editor');
  textarea.spellcheck = false;
  textarea.readOnly = Boolean(readOnly);
  textarea.value = initialValue;

  wrapper.appendChild(backdrop);
  wrapper.appendChild(textarea);
  containerEl.replaceChildren(wrapper);

  let format = initialFormat;
  /** @type {!UndoHistory} */
  const history = createUndoHistory(initialValue);

  /** @returns {void} */
  function syncScroll() {
    backdrop.scrollTop = textarea.scrollTop;
    backdrop.scrollLeft = textarea.scrollLeft;
  }

  /** @returns {void} */
  function updateBackdrop() {
    const val = textarea.value;
    if (val.length > MAX_HIGHLIGHT_PAYLOAD_CHARS) {
      wrapper.classList.remove('mode-rich');
      wrapper.classList.add('mode-raw', 'mode-degraded');
      code.textContent = '';
    } else {
      wrapper.classList.remove('mode-raw', 'mode-degraded');
      wrapper.classList.add('mode-rich');
      const resolvedFmt = (format === 'json' || format === 'xml' || format === 'kv') ? format : null;
      code.innerHTML = highlightPayload(val, resolvedFmt) + (val.endsWith('\n') ? ' ' : '');
    }
    syncScroll();
  }

  /**
   * @param {!HistorySnapshot} snap
   * @returns {void}
   */
  function applyHistorySnapshot(snap) {
    textarea.value = snap.value;
    textarea.setSelectionRange(snap.start, snap.end);
    updateBackdrop();
    hooks.onValueChanged(snap.value);
  }

  /**
   * @param {number} start
   * @param {number} end
   * @param {string} replacement
   * @param {number} nextStart
   * @param {number} nextEnd
   * @param {number=} beforeStart
   * @param {number=} beforeEnd
   * @returns {void}
   */
  function applyTextareaEdit(start, end, replacement, nextStart, nextEnd, beforeStart, beforeEnd) {
    const prev = textarea.value;
    const next = prev.slice(0, start) + replacement + prev.slice(end);
    history.record(next, nextStart, nextEnd, beforeStart !== undefined ? beforeStart : start, beforeEnd !== undefined ? beforeEnd : end);
    textarea.value = next;
    textarea.setSelectionRange(nextStart, nextEnd);
    updateBackdrop();
    hooks.onValueChanged(next);
  }

  /** @returns {void} */
  const onInput = () => {
    const val = textarea.value;
    const start = textarea.selectionStart ?? val.length;
    const end = textarea.selectionEnd ?? val.length;
    history.record(val, start, end);
    updateBackdrop();
    hooks.onValueChanged(val);
  };

  /** @param {!Event} evt */
  const onKeyDown = (evt) => {
    const e = /** @type {!KeyboardEvent} */ (evt);
    const keyLower = e.key.toLowerCase();
    if ((e.ctrlKey || e.metaKey) && !e.altKey && keyLower === 's') {
      e.preventDefault();
      hooks.onSaveShortcut(textarea.value);
      return;
    }
    if (readOnly) return;

    if ((e.ctrlKey || e.metaKey) && !e.altKey && keyLower === 'z' && !e.shiftKey) {
      e.preventDefault();
      const snap = history.undo();
      if (snap) applyHistorySnapshot(snap);
      return;
    }

    if ((e.ctrlKey || e.metaKey) && !e.altKey && ((keyLower === 'z' && e.shiftKey) || (keyLower === 'y' && !e.shiftKey))) {
      e.preventDefault();
      const snap = history.redo();
      if (snap) applyHistorySnapshot(snap);
      return;
    }

    if (e.key === 'Tab') {
      e.preventDefault();
      const start = textarea.selectionStart ?? textarea.value.length;
      const end = textarea.selectionEnd ?? textarea.value.length;
      if (!e.shiftKey && start === end) {
        applyTextareaEdit(start, end, '  ', start + 2, start + 2, start, end);
      } else {
        const edit = computeIndentEdit(textarea.value, start, end, e.shiftKey);
        applyTextareaEdit(edit.start, edit.end, edit.replacement, edit.nextStart, edit.nextEnd, start, end);
      }
      return;
    }

    if (e.key === 'Enter') {
      e.preventDefault();
      const start = textarea.selectionStart ?? textarea.value.length;
      const end = textarea.selectionEnd ?? textarea.value.length;
      const edit = computeEnterEdit(textarea.value, start, end);
      applyTextareaEdit(edit.start, edit.end, edit.replacement, edit.nextStart, edit.nextEnd, start, end);
    }
  };

  textarea.addEventListener('scroll', syncScroll);
  textarea.addEventListener('input', onInput);
  textarea.addEventListener('keydown', onKeyDown);

  updateBackdrop();

  return {
    getValue: () => textarea.value,
    setValue: (val, recordHistory = false) => {
      if (recordHistory) {
        const s = textarea.selectionStart ?? textarea.value.length;
        const e = textarea.selectionEnd ?? textarea.value.length;
        history.record(val, val.length, val.length, s, e);
      } else {
        history.reset(val);
      }
      textarea.value = val;
      updateBackdrop();
    },
    setFormat: (fmt) => {
      format = fmt;
      updateBackdrop();
    },
    focus: () => textarea.focus(),
    destroy: () => {
      textarea.removeEventListener('scroll', syncScroll);
      textarea.removeEventListener('input', onInput);
      textarea.removeEventListener('keydown', onKeyDown);
    }
  };
}

/**
 * Mounts a unified syntax-highlighted code editor inside `containerEl`.
 * Supports hot-swapping between `'highlight-api'` and `'legacy-duallayer'` adapters while preserving buffer state.
 *
 * @param {?HTMLElement} containerEl
 * @param {!CodeEditorOptions=} options
 * @returns {?CodeEditorController}
 */
export function mountCodeEditor(containerEl, options = {}) {
  if (!containerEl) return null;
  const hostEl = /** @type {!HTMLElement} */ (containerEl);

  const opts = /** @type {!CodeEditorOptions} */ (options || {});
  const value = opts.value !== undefined ? opts.value : '';
  const format = opts.format !== undefined ? opts.format : 'json';
  const readOnly = Boolean(opts.readOnly);
  const engine = opts.engine !== undefined ? opts.engine : null;
  const onChange = opts.onChange !== undefined ? opts.onChange : null;
  const onSaveShortcut = opts.onSaveShortcut !== undefined ? opts.onSaveShortcut : null;

  let currentValue = typeof value === 'string' ? value : String(value ?? '');
  let currentFormat = format || detectFormat(currentValue);
  let destroyed = false;

  /**
   * @param {string} requested
   * @returns {string}
   */
  function resolveEngine(requested) {
    const target = requested === 'legacy-duallayer' ? 'legacy-duallayer' : 'highlight-api';
    if (target === 'highlight-api' && !isHighlightApiSupported()) {
      return 'legacy-duallayer';
    }
    return target;
  }

  let activeEngine = resolveEngine(engine || defaultEngine);
  /** @type {?EditorAdapter} */
  let adapter = null;

  /** @type {!EditorHooks} */
  const hooks = {
    onValueChanged: (nextVal) => {
      currentValue = nextVal;
      if (typeof onChange === 'function') {
        onChange(nextVal);
      }
    },
    onSaveShortcut: (val) => {
      if (typeof onSaveShortcut === 'function') {
        onSaveShortcut(val);
      }
    }
  };

  /**
   * @param {string} targetEngine
   * @returns {void}
   */
  function mountAdapter(targetEngine) {
    activeEngine = resolveEngine(targetEngine);
    adapter = activeEngine === 'highlight-api'
      ? createHighlightApiAdapter(hostEl, currentValue, currentFormat, readOnly, hooks)
      : createLegacyDualLayerAdapter(hostEl, currentValue, currentFormat, readOnly, hooks);
  }

  mountAdapter(activeEngine);

  return {
    getValue: () => (adapter && !destroyed ? adapter.getValue() : currentValue),
    setValue: (text) => {
      if (destroyed || !adapter) return;
      currentValue = typeof text === 'string' ? text : String(text ?? '');
      adapter.setValue(currentValue);
    },
    setFormat: (fmt) => {
      if (destroyed || !adapter) return;
      currentFormat = fmt;
      adapter.setFormat(fmt);
    },
    formatCode: () => {
      if (destroyed || !adapter) return currentValue;
      const latest = adapter.getValue();
      const formatted = formatPayload(latest);
      currentValue = formatted;
      adapter.setValue(formatted, true);
      if (formatted !== latest && typeof onChange === 'function') {
        onChange(formatted);
      }
      return formatted;
    },
    compactCode: () => {
      if (destroyed || !adapter) return currentValue;
      const latest = adapter.getValue();
      const fmt = (currentFormat && currentFormat !== 'text') ? currentFormat : detectFormat(latest);
      let compacted = latest;
      if (fmt === 'json') {
        try {
          compacted = JSON.stringify(JSON.parse(latest));
        } catch (_) {}
      } else if (fmt === 'xml') {
        compacted = minifyXml(latest);
      }
      currentValue = compacted;
      adapter.setValue(compacted, true);
      if (compacted !== latest && typeof onChange === 'function') {
        onChange(compacted);
      }
      return compacted;
    },
    getEngine: () => activeEngine,
    setEngine: (nextEngine) => {
      if (destroyed || !adapter) return activeEngine;
      if (nextEngine !== 'highlight-api' && nextEngine !== 'legacy-duallayer') {
        throw new Error(`Invalid code editor engine: ${nextEngine}`);
      }
      currentValue = adapter.getValue();
      adapter.destroy();
      mountAdapter(nextEngine);
      return activeEngine;
    },
    focus: () => {
      if (!destroyed && adapter) adapter.focus();
    },
    destroy: () => {
      if (destroyed) return;
      destroyed = true;
      if (adapter) {
        adapter.destroy();
        adapter = null;
      }
      containerEl.innerHTML = '';
    }
  };
}
