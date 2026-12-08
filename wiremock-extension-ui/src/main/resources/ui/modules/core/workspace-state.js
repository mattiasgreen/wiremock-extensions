/**
 * @fileoverview Pure functional statechart for the Unified Document Workspace modal.
 * Models Closed | Viewer | SectionEditor | Saving as a discriminated union with
 * zero DOM, zero browser globals, and zero I/O.
 */
import { AstNode } from '../polyglot-ast.js';

/**
 * @typedef {{
 *   key: string,
 *   label: string,
 *   buildText: function(): string
 * }}
 */
export let WorkspaceTemplate;

/**
 * Discriminated union state for the Unified Document Workspace modal.
 * `phase` is one of `'CLOSED'`, `'DOCUMENT_VIEWER'`, `'SECTION_EDITOR'`, `'SAVING'`.
 *
 * @typedef {{
 *   phase: string,
 *   sessionToken: number,
 *   title: string,
 *   rootText: string,
 *   initialRootText: string,
 *   rootFormat: string,
 *   rootHeaders: (?Object<string, *>|string|!Array<string>),
 *   rootBufferType: ?string,
 *   isEditable: boolean,
 *   saveLabel: string,
 *   viewerDisplayMode: string,
 *   templates: !Array<!WorkspaceTemplate>,
 *   currentTemplateKey: string,
 *   collapsedPaths: !Array<string>,
 *   activeSectionChain: ?Array<!AstNode>,
 *   sectionInitialText: string,
 *   sectionDraft: string,
 *   sectionFormat: string
 * }}
 */
export let WorkspaceState;

/**
 * Tagged union of messages accepted by `reduceWorkspaceState`.
 *
 * @typedef {{
 *   type: string,
 *   title: (string|undefined),
 *   rootText: (string|undefined),
 *   rootFormat: (string|undefined),
 *   rootHeaders: (?Object<string, *>|string|!Array<string>|undefined),
 *   rootBufferType: (?string|undefined),
 *   isEditable: (boolean|undefined),
 *   saveLabel: (string|undefined),
 *   viewerDisplayMode: (string|undefined),
 *   templates: (!Array<!WorkspaceTemplate>|undefined),
 *   currentTemplateKey: (string|undefined),
 *   startInEditor: (boolean|undefined),
 *   activeSectionChain: (?Array<!AstNode>|undefined),
 *   sectionInitialText: (string|undefined),
 *   sectionFormat: (string|undefined),
 *   draft: (string|undefined),
 *   nextRootText: (string|undefined),
 *   mode: (string|undefined),
 *   path: (string|undefined),
 *   collapsed: (boolean|undefined),
 *   collapsedPaths: (!Array<string>|undefined),
 *   templateKey: (string|undefined),
 *   templateText: (string|undefined)
 * }}
 */
export let WorkspaceMsg;

/**
 * Creates a canonical `'CLOSED'` workspace state preserving a monotonic `sessionToken`.
 *
 * @param {number=} sessionToken
 * @returns {!WorkspaceState}
 */
export function createClosedWorkspaceState(sessionToken = 0) {
  const token = (typeof sessionToken === 'number' && Number.isFinite(sessionToken) && sessionToken >= 0)
    ? Math.floor(sessionToken)
    : 0;
  return Object.freeze({
    phase: 'CLOSED',
    sessionToken: token,
    title: 'Document Workspace',
    rootText: '',
    initialRootText: '',
    rootFormat: 'text',
    rootHeaders: null,
    rootBufferType: null,
    isEditable: false,
    saveLabel: '💾 Save',
    viewerDisplayMode: 'rich',
    templates: Object.freeze([]),
    currentTemplateKey: '',
    collapsedPaths: Object.freeze([]),
    activeSectionChain: null,
    sectionInitialText: '',
    sectionDraft: '',
    sectionFormat: 'text'
  });
}

/**
 * Shallow-clones a `WorkspaceState` with the given patch and freezes the result.
 *
 * @param {!WorkspaceState} state
 * @param {!Object<string, *>} patch
 * @returns {!WorkspaceState}
 */
function withPatch(state, patch) {
  return /** @type {!WorkspaceState} */ (Object.freeze(Object.assign({}, state, patch)));
}

/**
 * Deduplicates an array of collapsed node paths into a frozen array.
 *
 * @param {?Array<string>|undefined} paths
 * @returns {!Array<string>}
 */
function normalizeCollapsedPaths(paths) {
  if (!Array.isArray(paths) || paths.length === 0) {
    return Object.freeze([]);
  }
  /** @type {!Array<string>} */
  const unique = [];
  for (let i = 0; i < paths.length; i++) {
    const p = paths[i];
    if (typeof p === 'string' && p.length > 0 && !unique.includes(p)) {
      unique.push(p);
    }
  }
  return Object.freeze(unique);
}

/**
 * Pure statechart reducer: `(WorkspaceState, WorkspaceMsg) -> WorkspaceState`.
 * Enforces:
 * - `isEditable: false` can NEVER transition to `'SECTION_EDITOR'` or `'SAVING'`.
 * - `collapsedPaths` are preserved across `Viewer <-> SectionEditor` round-trips.
 * - `sessionToken` increments monotonically on open, close, and mode/render transitions.
 *
 * @param {!WorkspaceState} state
 * @param {?WorkspaceMsg|undefined} msg
 * @returns {!WorkspaceState}
 */
export function reduceWorkspaceState(state, msg) {
  if (!msg || typeof msg.type !== 'string') {
    return state;
  }

  switch (msg.type) {
    case 'OPEN': {
      const editable = Boolean(msg.isEditable);
      const nextRootText = typeof msg.rootText === 'string' ? msg.rootText : '';
      const nextRootFormat = typeof msg.rootFormat === 'string' && msg.rootFormat ? msg.rootFormat : 'text';
      const startEditing = editable && Boolean(msg.startInEditor);
      const chain = (startEditing && Array.isArray(msg.activeSectionChain) && msg.activeSectionChain.length > 0)
        ? msg.activeSectionChain.slice()
        : null;
      const sectionInit = startEditing
        ? (typeof msg.sectionInitialText === 'string' ? msg.sectionInitialText : nextRootText)
        : '';
      const sectionFmt = startEditing
        ? (typeof msg.sectionFormat === 'string' && msg.sectionFormat ? msg.sectionFormat : nextRootFormat)
        : nextRootFormat;
      const templates = Array.isArray(msg.templates) ? Object.freeze(msg.templates.slice()) : Object.freeze([]);

      return Object.freeze({
        phase: startEditing ? 'SECTION_EDITOR' : 'DOCUMENT_VIEWER',
        sessionToken: state.sessionToken + 1,
        title: (typeof msg.title === 'string' && msg.title) ? msg.title : 'Document Workspace',
        rootText: nextRootText,
        initialRootText: nextRootText,
        rootFormat: nextRootFormat,
        rootHeaders: msg.rootHeaders !== undefined ? msg.rootHeaders : null,
        rootBufferType: typeof msg.rootBufferType === 'string' && msg.rootBufferType ? msg.rootBufferType : null,
        isEditable: editable,
        saveLabel: (typeof msg.saveLabel === 'string' && msg.saveLabel) ? msg.saveLabel : '💾 Save',
        viewerDisplayMode: msg.viewerDisplayMode === 'raw' ? 'raw' : 'rich',
        templates,
        currentTemplateKey: typeof msg.currentTemplateKey === 'string' ? msg.currentTemplateKey : '',
        collapsedPaths: Object.freeze([]),
        activeSectionChain: chain,
        sectionInitialText: sectionInit,
        sectionDraft: sectionInit,
        sectionFormat: sectionFmt
      });
    }

    case 'ENTER_VIEWER': {
      if (state.phase === 'CLOSED' || state.phase === 'SAVING') {
        return state;
      }
      return withPatch(state, {
        phase: 'DOCUMENT_VIEWER',
        sessionToken: state.sessionToken + 1,
        activeSectionChain: null,
        sectionInitialText: '',
        sectionDraft: '',
        sectionFormat: state.rootFormat
      });
    }

    case 'ENTER_SECTION_EDITOR': {
      if (state.phase === 'CLOSED' || state.phase === 'SAVING' || !state.isEditable) {
        return state;
      }
      const chain = (Array.isArray(msg.activeSectionChain) && msg.activeSectionChain.length > 0)
        ? msg.activeSectionChain.slice()
        : null;
      const sectionInit = typeof msg.sectionInitialText === 'string' ? msg.sectionInitialText : state.rootText;
      const sectionFmt = (typeof msg.sectionFormat === 'string' && msg.sectionFormat)
        ? msg.sectionFormat
        : state.rootFormat;
      return withPatch(state, {
        phase: 'SECTION_EDITOR',
        sessionToken: state.sessionToken + 1,
        activeSectionChain: chain,
        sectionInitialText: sectionInit,
        sectionDraft: sectionInit,
        sectionFormat: sectionFmt
      });
    }

    case 'UPDATE_SECTION_DRAFT': {
      if (state.phase !== 'SECTION_EDITOR') {
        return state;
      }
      const nextDraft = typeof msg.draft === 'string' ? msg.draft : '';
      if (nextDraft === state.sectionDraft) {
        return state;
      }
      return withPatch(state, { sectionDraft: nextDraft });
    }

    case 'APPLY_SECTION': {
      if (state.phase !== 'SECTION_EDITOR') {
        return state;
      }
      const nextRoot = typeof msg.nextRootText === 'string' ? msg.nextRootText : state.rootText;
      return withPatch(state, {
        phase: 'DOCUMENT_VIEWER',
        sessionToken: state.sessionToken + 1,
        rootText: nextRoot,
        activeSectionChain: null,
        sectionInitialText: '',
        sectionDraft: '',
        sectionFormat: state.rootFormat
      });
    }

    case 'SET_VIEWER_MODE': {
      if (state.phase === 'CLOSED') {
        return state;
      }
      const nextMode = msg.mode === 'raw' ? 'raw' : 'rich';
      if (nextMode === state.viewerDisplayMode) {
        return state;
      }
      return withPatch(state, {
        viewerDisplayMode: nextMode,
        sessionToken: state.sessionToken + 1
      });
    }

    case 'TOGGLE_COLLAPSED_PATH': {
      if (state.phase === 'CLOSED' || typeof msg.path !== 'string' || !msg.path) {
        return state;
      }
      const exists = state.collapsedPaths.includes(msg.path);
      const shouldCollapse = typeof msg.collapsed === 'boolean' ? msg.collapsed : !exists;
      if (shouldCollapse === exists) {
        return state;
      }
      const nextPaths = shouldCollapse
        ? state.collapsedPaths.concat([msg.path])
        : state.collapsedPaths.filter((p) => p !== msg.path);
      return withPatch(state, { collapsedPaths: Object.freeze(nextPaths) });
    }

    case 'SET_COLLAPSED_PATHS': {
      if (state.phase === 'CLOSED') {
        return state;
      }
      return withPatch(state, { collapsedPaths: normalizeCollapsedPaths(msg.collapsedPaths) });
    }

    case 'APPLY_TEMPLATE': {
      if (state.phase === 'CLOSED' || state.phase === 'SAVING' || !state.isEditable) {
        return state;
      }
      const nextText = typeof msg.templateText === 'string' ? msg.templateText : '';
      const nextFmt = (typeof msg.rootFormat === 'string' && msg.rootFormat) ? msg.rootFormat : state.rootFormat;
      return withPatch(state, {
        phase: 'DOCUMENT_VIEWER',
        sessionToken: state.sessionToken + 1,
        currentTemplateKey: typeof msg.templateKey === 'string' ? msg.templateKey : state.currentTemplateKey,
        rootText: nextText,
        initialRootText: nextText,
        rootFormat: nextFmt,
        collapsedPaths: Object.freeze([]),
        activeSectionChain: null,
        sectionInitialText: '',
        sectionDraft: '',
        sectionFormat: nextFmt
      });
    }

    case 'START_SAVING': {
      if (state.phase === 'CLOSED' || state.phase === 'SAVING' || !state.isEditable) {
        return state;
      }
      return withPatch(state, {
        phase: 'SAVING',
        sessionToken: state.sessionToken + 1
      });
    }

    case 'SAVE_SUCCEEDED': {
      if (state.phase !== 'SAVING') {
        return state;
      }
      return createClosedWorkspaceState(state.sessionToken + 1);
    }

    case 'SAVE_FAILED': {
      if (state.phase !== 'SAVING') {
        return state;
      }
      return withPatch(state, {
        phase: 'DOCUMENT_VIEWER',
        sessionToken: state.sessionToken + 1
      });
    }

    case 'CLOSE': {
      if (state.phase === 'CLOSED') {
        return state;
      }
      return createClosedWorkspaceState(state.sessionToken + 1);
    }

    default:
      return state;
  }
}

// ---------------------------------------------------------------------------
// Pure Derived Selectors
// ---------------------------------------------------------------------------

/**
 * Returns `true` if the workspace is open (not in `'CLOSED'` phase).
 *
 * @param {?WorkspaceState|undefined} state
 * @returns {boolean}
 */
export function isWorkspaceOpenState(state) {
  return Boolean(state && state.phase !== 'CLOSED');
}

/**
 * Purely derives whether the workspace has unsaved edits without any mutable `dirty` flag.
 *
 * @param {?WorkspaceState|undefined} state
 * @returns {boolean}
 */
export function isWorkspaceDirty(state) {
  if (!state || state.phase === 'CLOSED') {
    return false;
  }
  if (state.rootText !== state.initialRootText) {
    return true;
  }
  return state.phase === 'SECTION_EDITOR' && state.sectionDraft !== state.sectionInitialText;
}

/**
 * Returns `true` if the active section editor has unsaved edits relative to `sectionInitialText`.
 *
 * @param {?WorkspaceState|undefined} state
 * @returns {boolean}
 */
export function isSectionDirty(state) {
  return Boolean(state && state.phase === 'SECTION_EDITOR' && state.sectionDraft !== state.sectionInitialText);
}

/**
 * Returns `true` ONLY for formats that support Prettify / Compact (`'json'` and `'xml'`).
 *
 * @param {?string|undefined} format
 * @returns {boolean}
 */
export function isFormattableFormat(format) {
  return format === 'json' || format === 'xml';
}

/**
 * Returns `true` if a delayed callback's captured `sessionToken` still matches the active open workspace.
 *
 * @param {?WorkspaceState|undefined} state
 * @param {number} token
 * @returns {boolean}
 */
export function isSessionTokenCurrent(state, token) {
  return Boolean(state && state.phase !== 'CLOSED' && state.sessionToken === token);
}
