/**
 * Unified Document Workspace Modal Humble Shell controller.
 * Delegates all state transitions and invariants to `core/workspace-state.js`
 * (`Closed | DocumentViewer | SectionEditor | Saving`), orchestrating the
 * Polyglot Tree Viewer and Code Editor with zero scattered domain globals.
 */
import { state, dispatch } from './state.js';
import { ModalState, modalClosed, modalDocumentWorkspace, isModalOpen } from './core/app-state.js';
import {
  WorkspaceState,
  WorkspaceMsg,
  WorkspaceTemplate,
  createClosedWorkspaceState,
  reduceWorkspaceState,
  isWorkspaceOpenState,
  isWorkspaceDirty as isWorkspaceStateDirty,
  isSectionDirty,
  isFormattableFormat,
  isSessionTokenCurrent
} from './core/workspace-state.js';
import { escapeHtml } from './dom.js';
import { confirmDialog, showToast } from './dialog.js';
import { detectCharset } from './charset-codec.js';
import {
  detectFormat,
  formatPayload,
  validatePayload
} from './highlighter.js';
import {
  AstNode,
  discoverEmbeddedPayloads,
  applyNestedPathEdit,
  formatPayloadDescriptor,
  formatCasualBufferDescriptor
} from './polyglot-ast.js';
import {
  CodeEditorController,
  mountCodeEditor,
  getEditorEngine,
  setEditorEngine
} from './code-editor.js';
import {
  PolyglotViewerController,
  mountPolyglotViewer
} from './polyglot-viewer.js';

/**
 * @typedef {{
 *   title: (string|undefined),
 *   text: (string|undefined),
 *   format: (?string|undefined),
 *   editable: (boolean|undefined),
 *   saveLabel: (string|undefined),
 *   headers: (?Object<string, *>|string|!Array<string>|undefined),
 *   bufferType: (?string|undefined),
 *   templates: (?Array<!Object<string, *>>|?Object<string, *>|undefined),
 *   defaultTemplateKey: (?string|undefined),
 *   initialSectionPath: (?string|undefined),
 *   startInEditor: (boolean|undefined),
 *   mode: (string|undefined),
 *   onCommit: (?function(string): (*)|undefined),
 *   onOpenOpenApi: (?function(): void|undefined)
 * }}
 */
export let WorkspaceOptions;

/** @const {?TextEncoder} */
const UTF8_ENCODER = typeof TextEncoder !== 'undefined' ? new TextEncoder() : null;

/** @type {!WorkspaceState} */
let wsState = createClosedWorkspaceState(0);

/** @type {boolean} */
let initialized = false;
/** @type {!ModalState} */
let previousModal = modalClosed();
/** @type {?function(string): (*)} */
let onCommitCallback = null;
/** @type {?function(): void} */
let onOpenOpenApiCallback = null;
/** @type {?PolyglotViewerController} */
let viewerController = null;
/** @type {?CodeEditorController} */
let editorController = null;
/** @type {?number} */
let descriptorTimer = null;

/**
 * @param {!WorkspaceMsg} msg
 * @returns {!WorkspaceState}
 */
function transitionWorkspace(msg) {
  wsState = reduceWorkspaceState(wsState, msg);
  return wsState;
}

/**
 * @param {string} id
 * @returns {?HTMLElement}
 */
function el(id) {
  const node = document.getElementById(id);
  return node instanceof HTMLElement ? node : null;
}

/**
 * @param {string} id
 * @returns {?HTMLButtonElement}
 */
function elButton(id) {
  const node = document.getElementById(id);
  return node instanceof HTMLButtonElement ? node : null;
}

/**
 * @param {string} id
 * @returns {?HTMLSelectElement}
 */
function elSelect(id) {
  const node = document.getElementById(id);
  return node instanceof HTMLSelectElement ? node : null;
}

/** @returns {void} */
function clearDescriptorTimer() {
  if (descriptorTimer !== null) {
    clearTimeout(descriptorTimer);
    descriptorTimer = null;
  }
}

/**
 * @param {string} str
 * @returns {number}
 */
function utf8ByteLength(str) {
  if (!str) return 0;
  if (UTF8_ENCODER) {
    return UTF8_ENCODER.encode(str).length;
  }
  if (typeof Blob !== 'undefined') {
    return new Blob([str]).size;
  }
  return str.length;
}

/**
 * @param {string} text
 * @param {?string|undefined} hint
 * @returns {string}
 */
function resolveDocumentFormat(text, hint) {
  const detected = detectFormat(text);
  if (hint === 'yaml' && detected === 'text') {
    return 'yaml';
  }
  if (detected !== 'text') {
    return detected;
  }
  return hint || 'text';
}

/**
 * @param {(?Array<!Object<string, *>>|?Object<string, *>|undefined)} templates
 * @returns {!Array<!WorkspaceTemplate>}
 */
function normalizeTemplateList(templates) {
  if (!templates) return [];
  if (Array.isArray(templates)) {
    /** @type {!Array<!WorkspaceTemplate>} */
    const list = [];
    for (let i = 0; i < templates.length; i++) {
      const t = templates[i];
      if (!t || !t['key']) continue;
      const key = String(t['key']);
      const label = typeof t['label'] === 'string' && t['label'] ? t['label'] : key;
      const buildText = typeof t['buildText'] === 'function'
        ? /** @type {function(): string} */ (t['buildText'])
        : () => (typeof t['text'] === 'string' ? t['text'] : JSON.stringify(t['payload'] || t, null, 2));
      list.push({ key, label, buildText });
    }
    return list;
  }
  if (typeof templates === 'object') {
    /** @type {!Array<!WorkspaceTemplate>} */
    const list = [];
    const entries = Object.entries(templates);
    for (let i = 0; i < entries.length; i++) {
      const key = String(entries[i][0]);
      const tpl = entries[i][1];
      const obj = (tpl && typeof tpl === 'object') ? /** @type {!Object<string, *>} */ (tpl) : null;
      const rawLabel = (obj && typeof obj['label'] === 'string' && obj['label'])
        ? obj['label']
        : ((obj && typeof obj['name'] === 'string' && obj['name']) ? obj['name'] : key);
      const label = String(rawLabel);
      /** @type {function(): string} */
      const buildText = (obj && typeof obj['buildText'] === 'function')
        ? /** @type {function(): string} */ (obj['buildText'])
        : () => (typeof tpl === 'string' ? tpl : JSON.stringify(tpl, null, 2));
      list.push({ key, label, buildText });
    }
    return list;
  }
  return [];
}

/** @returns {void} */
function syncDirtyBadge() {
  const badge = el('workspace-dirty-badge');
  if (!badge) return;
  badge.classList.toggle('hidden', !isWorkspaceStateDirty(wsState));
}

/** @returns {void} */
function updateDescriptorPill() {
  const pill = el('workspace-desc-pill');
  if (!pill) return;

  const isEditor = wsState.phase === 'SECTION_EDITOR';
  const textForDesc = isEditor ? wsState.sectionDraft : wsState.rootText;
  const hintFmt = isEditor ? wsState.sectionFormat : wsState.rootFormat;
  const fmt = resolveDocumentFormat(textForDesc, hintFmt);
  const charset = detectCharset(textForDesc, wsState.rootHeaders);
  const sizeKb = (utf8ByteLength(textForDesc) / 1024).toFixed(1);

  if (wsState.rootBufferType && !isEditor) {
    pill.textContent = formatCasualBufferDescriptor(wsState.rootBufferType, fmt, sizeKb, charset);
  } else {
    pill.textContent = formatPayloadDescriptor({ format: fmt, charset, sizeKb });
  }
}

/** @returns {void} */
function scheduleDescriptorUpdate() {
  clearDescriptorTimer();
  const capturedToken = wsState.sessionToken;
  descriptorTimer = setTimeout(() => {
    descriptorTimer = null;
    if (isSessionTokenCurrent(wsState, capturedToken)) {
      updateDescriptorPill();
    }
  }, 40);
}

/** @returns {void} */
function syncEngineToggleButtons() {
  const current = editorController ? editorController.getEngine() : getEditorEngine();
  const betaBtn = el('btn-editor-engine-beta');
  const legacyBtn = el('btn-editor-engine-legacy');
  if (betaBtn) betaBtn.classList.toggle('active', current === 'highlight-api');
  if (legacyBtn) legacyBtn.classList.toggle('active', current === 'legacy-duallayer');
}

/** @returns {void} */
function syncViewModeButtons() {
  const toggle = el('workspace-view-mode-toggle');
  if (!toggle) return;
  const richBtn = toggle.querySelector('.btn-mode-rich');
  const rawBtn = toggle.querySelector('.btn-mode-raw');
  if (richBtn) richBtn.classList.toggle('active', wsState.viewerDisplayMode === 'rich');
  if (rawBtn) rawBtn.classList.toggle('active', wsState.viewerDisplayMode === 'raw');
}

/**
 * @param {string} value
 * @returns {{ valid: boolean, errorMessage: (string|undefined) }}
 */
function updateValidationUi(value) {
  const lintPill = el('workspace-lint-pill');
  const banner = el('workspace-validation-banner');
  const forceBtn = elButton('btn-workspace-force-apply');
  const applyBtn = elButton('btn-workspace-apply-section');

  const fmt = wsState.sectionFormat;
  const shouldCheck = fmt === 'json' || fmt === 'xml' || fmt === 'kv';
  const result = shouldCheck ? validatePayload(value, fmt) : { valid: true };

  if (!result.valid) {
    const msg = result.errorMessage || `Invalid ${fmt.toUpperCase()} syntax`;
    if (lintPill) {
      lintPill.textContent = `⚠️ Invalid ${fmt.toUpperCase()}`;
      lintPill.title = msg;
      lintPill.classList.remove('hidden');
    }
    if (banner) {
      banner.textContent = msg;
      banner.classList.remove('hidden');
    }
    const isStrictSyntax = fmt === 'json' || fmt === 'xml';
    if (forceBtn) forceBtn.classList.toggle('hidden', !isStrictSyntax);
    if (applyBtn) applyBtn.disabled = isStrictSyntax;
  } else {
    if (lintPill) {
      lintPill.textContent = '';
      lintPill.title = '';
      lintPill.classList.add('hidden');
    }
    if (banner) {
      banner.textContent = '';
      banner.classList.add('hidden');
    }
    if (forceBtn) forceBtn.classList.add('hidden');
    if (applyBtn) applyBtn.disabled = false;
  }

  return result;
}

/** @returns {void} */
function renderBreadcrumbs() {
  const bcEl = el('workspace-breadcrumbs');
  if (!bcEl) return;

  /** @type {!Array<string>} */
  const parts = ['<span class="breadcrumb-item" data-bc-root="true">Root Document</span>'];
  const chain = wsState.activeSectionChain;
  if (Array.isArray(chain) && chain.length > 0) {
    for (const node of chain) {
      const label = node.key || node.path || 'Section';
      parts.push('<span class="breadcrumb-sep">▸</span>');
      parts.push(`<span class="breadcrumb-item">${escapeHtml(label)}</span>`);
    }
  }
  const lastIdx = parts.length - 1;
  if (lastIdx >= 0) {
    parts[lastIdx] = parts[lastIdx].replace('class="breadcrumb-item"', 'class="breadcrumb-item active"');
  }
  bcEl.innerHTML = parts.join('');
}

/** @returns {void} */
function destroyEditor() {
  clearDescriptorTimer();
  if (editorController) {
    editorController.destroy();
    editorController = null;
  }
  const host = el('workspace-code-editor-host');
  if (host) host.innerHTML = '';
}

/** @returns {void} */
function destroyViewer() {
  if (viewerController) {
    viewerController.destroy();
    viewerController = null;
  }
  const pane = el('workspace-viewer-pane');
  if (pane) pane.innerHTML = '';
}

/**
 * @param {string} sectionPath
 * @returns {void}
 */
function highlightInitialSection(sectionPath) {
  if (!sectionPath) return;
  const pane = el('workspace-viewer-pane');
  if (!pane) return;
  const capturedToken = wsState.sessionToken;
  const blocks = pane.querySelectorAll('.nested-payload-block');
  for (const block of blocks) {
    if (block.getAttribute('data-node-path') === sectionPath) {
      block.scrollIntoView({ block: 'center', behavior: 'smooth' });
      block.classList.add('workspace-node-highlight');
      setTimeout(() => {
        if (isSessionTokenCurrent(wsState, capturedToken) && block.isConnected) {
          block.classList.remove('workspace-node-highlight');
        }
      }, 1800);
      break;
    }
  }
}

/**
 * Projects `DOCUMENT_VIEWER` phase into the DOM and mounts `PolyglotViewer`.
 *
 * @param {?string=} initialSectionPath
 * @returns {void}
 */
function renderDocumentViewer(initialSectionPath = null) {
  destroyEditor();
  if (isModalOpen(state.modal, 'document-workspace')) {
    dispatch({
      type: 'SET_MODAL',
      modal: modalDocumentWorkspace(wsState.title, wsState.isEditable, 'DOCUMENT_VIEWER')
    });
  }

  const viewerPane = el('workspace-viewer-pane');
  const editorPane = el('workspace-editor-pane');
  const subheader = el('workspace-editor-subheader');
  const viewToggle = el('workspace-view-mode-toggle');
  const editRootBtn = el('btn-workspace-edit-root');
  const tplGroup = el('workspace-template-group');

  const cancelBtn = el('btn-workspace-cancel');
  const saveBtn = elButton('btn-workspace-save');
  const cancelSectionBtn = el('btn-workspace-cancel-section');
  const forceApplyBtn = el('btn-workspace-force-apply');
  const applySectionBtn = el('btn-workspace-apply-section');

  if (viewerPane) viewerPane.classList.remove('hidden');
  if (editorPane) editorPane.classList.add('hidden');
  if (subheader) subheader.classList.add('hidden');
  if (viewToggle) viewToggle.classList.remove('hidden');
  if (editRootBtn) editRootBtn.classList.toggle('hidden', !wsState.isEditable);
  if (tplGroup) tplGroup.classList.toggle('hidden', !(wsState.isEditable && wsState.templates.length > 0));

  if (cancelBtn) cancelBtn.classList.remove('hidden');
  if (saveBtn) {
    saveBtn.textContent = wsState.saveLabel;
    saveBtn.disabled = false;
    saveBtn.classList.toggle('hidden', !wsState.isEditable);
  }
  if (cancelSectionBtn) cancelSectionBtn.classList.add('hidden');
  if (forceApplyBtn) forceApplyBtn.classList.add('hidden');
  if (applySectionBtn) applySectionBtn.classList.add('hidden');

  destroyViewer();
  if (viewerPane) {
    viewerController = mountPolyglotViewer(viewerPane, {
      text: wsState.rootText,
      mode: wsState.viewerDisplayMode,
      editable: wsState.isEditable,
      showOpenWorkspace: false,
      headers: wsState.rootHeaders,
      collapsedPaths: wsState.collapsedPaths,
      onToggleCollapse: (path, collapsed) => {
        transitionWorkspace({ type: 'TOGGLE_COLLAPSED_PATH', path, collapsed });
      },
      onEditSection: (chain) => {
        if (wsState.isEditable) {
          enterSectionEditor(chain);
        }
      }
    });
  }

  syncViewModeButtons();
  syncDirtyBadge();
  updateDescriptorPill();

  if (initialSectionPath) {
    highlightInitialSection(initialSectionPath);
  }
}

/**
 * @param {?string=} initialSectionPath
 * @returns {void}
 */
function enterDocumentViewer(initialSectionPath = null) {
  transitionWorkspace({ type: 'ENTER_VIEWER' });
  renderDocumentViewer(initialSectionPath);
}

/**
 * Resolves initial editor text and syntax format for either the root document or a nested section chain.
 *
 * @param {string} currentRootText
 * @param {string} currentRootFormat
 * @param {?Array<!AstNode>} nodeChain
 * @returns {{ initialText: string, sectionFmt: string }}
 */
function resolveSectionEditorSeed(currentRootText, currentRootFormat, nodeChain) {
  if (!Array.isArray(nodeChain) || nodeChain.length === 0) {
    return {
      initialText: currentRootText,
      sectionFmt: resolveDocumentFormat(currentRootText, currentRootFormat)
    };
  }
  const leaf = nodeChain[nodeChain.length - 1];
  const sectionFmt = leaf.format || detectFormat(leaf.unescapedValue || '');
  const initialText = (sectionFmt === 'kv' || sectionFmt === 'text')
    ? (leaf.unescapedValue ?? leaf.formattedValue ?? '')
    : (leaf.formattedValue || formatPayload(leaf.unescapedValue ?? ''));
  return { initialText, sectionFmt };
}

/**
 * Returns true when either the declared section format or the live-detected draft format is formattable.
 *
 * @param {string} draftText
 * @returns {boolean}
 */
function isEffectiveFormatFormattable(draftText) {
  const effectiveFmt = isFormattableFormat(wsState.sectionFormat)
    ? wsState.sectionFormat
    : detectFormat(draftText);
  return isFormattableFormat(effectiveFmt);
}

/**
 * Enables Prettify/Compact whenever the section's declared or live-detected format is formattable.
 *
 * @param {string} draftText
 * @returns {void}
 */
function syncFormatButtons(draftText) {
  const formatBtn = elButton('btn-workspace-format');
  const minifyBtn = elButton('btn-workspace-minify');
  const canFormat = isEffectiveFormatFormattable(draftText);
  if (formatBtn) formatBtn.disabled = !canFormat;
  if (minifyBtn) minifyBtn.disabled = !canFormat;
}

/**
 * Projects `SECTION_EDITOR` phase into the DOM and mounts `CodeEditor`.
 *
 * @returns {void}
 */
function renderSectionEditor() {
  if (wsState.phase !== 'SECTION_EDITOR' || !wsState.isEditable) return;
  destroyViewer();
  if (isModalOpen(state.modal, 'document-workspace')) {
    dispatch({
      type: 'SET_MODAL',
      modal: modalDocumentWorkspace(wsState.title, wsState.isEditable, 'SECTION_EDITOR')
    });
  }

  const viewerPane = el('workspace-viewer-pane');
  const editorPane = el('workspace-editor-pane');
  const subheader = el('workspace-editor-subheader');
  const viewToggle = el('workspace-view-mode-toggle');
  const editRootBtn = el('btn-workspace-edit-root');
  const tplGroup = el('workspace-template-group');
  const wireStyleSelect = elSelect('workspace-wire-style-select');

  const cancelBtn = el('btn-workspace-cancel');
  const saveBtn = el('btn-workspace-save');
  const cancelSectionBtn = el('btn-workspace-cancel-section');
  const applySectionBtn = el('btn-workspace-apply-section');

  if (viewerPane) viewerPane.classList.add('hidden');
  if (editorPane) editorPane.classList.remove('hidden');
  if (subheader) subheader.classList.remove('hidden');
  if (viewToggle) viewToggle.classList.add('hidden');
  if (editRootBtn) editRootBtn.classList.add('hidden');
  if (tplGroup) tplGroup.classList.add('hidden');

  syncFormatButtons(wsState.sectionInitialText);

  if (wireStyleSelect) {
    wireStyleSelect.value = 'auto';
    wireStyleSelect.classList.toggle('hidden', !wsState.activeSectionChain);
  }

  if (cancelBtn) cancelBtn.classList.add('hidden');
  if (saveBtn) saveBtn.classList.add('hidden');
  if (cancelSectionBtn) cancelSectionBtn.classList.remove('hidden');
  if (applySectionBtn) applySectionBtn.classList.remove('hidden');

  renderBreadcrumbs();
  syncEngineToggleButtons();

  const host = el('workspace-code-editor-host');
  if (host) {
    editorController = mountCodeEditor(host, {
      value: wsState.sectionInitialText,
      format: wsState.sectionFormat,
      readOnly: false,
      engine: getEditorEngine(),
      onChange: (nextVal) => {
        transitionWorkspace({ type: 'UPDATE_SECTION_DRAFT', draft: nextVal });
        syncFormatButtons(nextVal);
        updateValidationUi(nextVal);
        syncDirtyBadge();
        scheduleDescriptorUpdate();
      },
      onSaveShortcut: () => {
        handleApplySection(false);
      }
    });
    if (editorController) {
      editorController.focus();
    }
  }

  updateValidationUi(wsState.sectionInitialText);
  syncDirtyBadge();
  updateDescriptorPill();
}

/**
 * @param {?Array<!AstNode>=} nodeChain
 * @returns {void}
 */
function enterSectionEditor(nodeChain = null) {
  if (!wsState.isEditable) return;
  const chain = Array.isArray(nodeChain) && nodeChain.length > 0 ? nodeChain : null;
  const seed = resolveSectionEditorSeed(wsState.rootText, wsState.rootFormat, chain);
  const next = transitionWorkspace({
    type: 'ENTER_SECTION_EDITOR',
    activeSectionChain: chain,
    sectionInitialText: seed.initialText,
    sectionFormat: seed.sectionFmt
  });
  if (next.phase !== 'SECTION_EDITOR') return;
  renderSectionEditor();
}

/**
 * @param {boolean=} forceApply
 * @returns {boolean}
 */
function handleApplySection(forceApply = false) {
  if (!editorController || wsState.phase !== 'SECTION_EDITOR') return false;
  const editedText = editorController.getValue();
  transitionWorkspace({ type: 'UPDATE_SECTION_DRAFT', draft: editedText });

  const fmt = wsState.sectionFormat;
  if (!forceApply && (fmt === 'json' || fmt === 'xml')) {
    const valRes = updateValidationUi(editedText);
    if (!valRes.valid) {
      showToast(valRes.errorMessage || 'Invalid syntax', { type: 'error' });
      return false;
    }
  }

  /** @type {string} */
  let nextRootText;
  if (!wsState.activeSectionChain) {
    nextRootText = editedText;
    if (!forceApply && (fmt === 'json' || fmt === 'xml') && editedText.trim()) {
      nextRootText = formatPayload(editedText);
    }
  } else {
    const wireSelect = elSelect('workspace-wire-style-select');
    const wireStyleOverride = wireSelect ? wireSelect.value : 'auto';
    nextRootText = applyNestedPathEdit(wsState.rootText, wsState.activeSectionChain, editedText, { wireStyleOverride });
  }

  transitionWorkspace({ type: 'APPLY_SECTION', nextRootText });
  renderDocumentViewer();
  return true;
}

/** @returns {!Promise<boolean>} */
async function requestCancelSection() {
  if (wsState.phase !== 'SECTION_EDITOR') return true;
  const currentVal = editorController ? editorController.getValue() : wsState.sectionDraft;
  transitionWorkspace({ type: 'UPDATE_SECTION_DRAFT', draft: currentVal });
  if (isSectionDirty(wsState)) {
    const outcome = await confirmDialog({
      title: 'Discard Section Changes',
      message: 'Discard unsaved edits in this section and return to the document viewer?',
      confirmLabel: 'Discard Changes',
      cancelLabel: 'Keep Editing',
      danger: true
    });
    if (outcome !== 'confirm') {
      return false;
    }
  }
  enterDocumentViewer();
  return true;
}

/** @returns {!Promise<boolean>} */
async function handleCommitSave() {
  if (!wsState.isEditable || wsState.phase === 'SAVING' || wsState.phase === 'CLOSED') return false;
  if (wsState.phase === 'SECTION_EDITOR') {
    const applied = handleApplySection(false);
    if (!applied) return false;
  }

  if (!onCommitCallback) {
    closeDocumentWorkspace(true);
    return true;
  }

  const saveBtn = elButton('btn-workspace-save');
  const savedLabel = wsState.saveLabel;
  transitionWorkspace({ type: 'START_SAVING' });
  const saveToken = wsState.sessionToken;
  if (saveBtn) {
    saveBtn.disabled = true;
    saveBtn.textContent = '⏳ Saving...';
  }
  try {
    const result = await onCommitCallback(wsState.rootText);
    if (result === false) {
      if (isSessionTokenCurrent(wsState, saveToken)) {
        transitionWorkspace({ type: 'SAVE_FAILED' });
      }
      return false;
    }
    if (isSessionTokenCurrent(wsState, saveToken)) {
      transitionWorkspace({ type: 'SAVE_SUCCEEDED' });
      finalizeWorkspaceDomClose();
    }
    return true;
  } catch (err) {
    if (isSessionTokenCurrent(wsState, saveToken)) {
      transitionWorkspace({ type: 'SAVE_FAILED' });
    }
    const errMsg = (err && typeof err === 'object' && typeof err.message === 'string')
      ? err.message
      : 'Failed to save changes';
    showToast(errMsg, { type: 'error' });
    return false;
  } finally {
    if (saveBtn) {
      saveBtn.disabled = false;
      saveBtn.textContent = savedLabel;
    }
  }
}

/** @returns {!Promise<boolean>} */
async function requestCloseWorkspace() {
  if (!isModalOpen(state.modal, 'document-workspace')) return true;

  if (wsState.phase === 'SECTION_EDITOR') {
    return requestCancelSection();
  }

  if (isWorkspaceStateDirty(wsState)) {
    const outcome = await confirmDialog({
      title: 'Unsaved Changes',
      message: 'Save changes before closing?',
      confirmLabel: wsState.saveLabel,
      secondaryLabel: 'Discard Changes',
      cancelLabel: 'Cancel'
    });
    if (outcome === 'confirm') {
      return handleCommitSave();
    }
    if (outcome === 'secondary') {
      closeDocumentWorkspace(true);
      return true;
    }
    return false;
  }

  closeDocumentWorkspace(true);
  return true;
}

/**
 * Recursively searches `nodes` for the first node whose `path === targetPath`,
 * returning its ancestor chain `[depth0, ..., target]` with exact spans matching raw text.
 *
 * @param {!Array<!AstNode>} nodes
 * @param {string} targetPath
 * @param {!Array<!AstNode>} prefix
 * @returns {?Array<!AstNode>}
 */
function searchNodeChainByPath(nodes, targetPath, prefix) {
  for (let i = 0; i < nodes.length; i++) {
    const node = nodes[i];
    const chain = [...prefix, node];
    if (node.path === targetPath) {
      return chain;
    }
    if (Array.isArray(node.children) && node.children.length > 0) {
      const found = searchNodeChainByPath(node.children, targetPath, chain);
      if (found) return found;
    }
  }
  return null;
}

/**
 * Discovers embedded payloads directly against raw `text` so returned `AstNode.span`
 * offsets align verbatim with `text` (including unformatted/compact roots).
 *
 * @param {string} text
 * @param {string} targetPath
 * @returns {?Array<!AstNode>}
 */
function findNodeChainByPath(text, targetPath) {
  if (!targetPath || !text) return null;
  const nodes = discoverEmbeddedPayloads(text, 5);
  return searchNodeChainByPath(nodes, targetPath, []);
}

/** @returns {void} */
function finalizeWorkspaceDomClose() {
  destroyEditor();
  destroyViewer();
  dispatch({
    type: 'SET_MODAL',
    modal: (previousModal && previousModal.kind !== 'document-workspace')
      ? previousModal
      : modalClosed()
  });
  previousModal = modalClosed();
  onCommitCallback = null;
  onOpenOpenApiCallback = null;

  const modal = el('modal-document-workspace');
  if (modal) modal.classList.add('hidden');
}

/**
 * Initializes event listeners for `#modal-document-workspace`.
 * Idempotent: safe to call multiple times.
 *
 * @returns {void}
 */
export function initDocumentWorkspace() {
  if (initialized) return;
  const modal = el('modal-document-workspace');
  if (!modal) return;
  initialized = true;

  const closeBtn = el('btn-close-workspace');
  const cancelBtn = el('btn-workspace-cancel');
  const saveBtn = el('btn-workspace-save');
  const editRootBtn = el('btn-workspace-edit-root');
  const copyDocBtn = el('btn-workspace-copy-doc');
  const openApiBtn = el('btn-workspace-open-openapi');
  const templateSelect = elSelect('workspace-template-select');
  const viewModeToggle = el('workspace-view-mode-toggle');
  const cancelSectionBtn = el('btn-workspace-cancel-section');
  const forceApplyBtn = el('btn-workspace-force-apply');
  const applySectionBtn = el('btn-workspace-apply-section');
  const formatBtn = el('btn-workspace-format');
  const minifyBtn = el('btn-workspace-minify');
  const betaEngineBtn = el('btn-editor-engine-beta');
  const legacyEngineBtn = el('btn-editor-engine-legacy');

  if (closeBtn) closeBtn.addEventListener('click', () => { requestCloseWorkspace(); });
  if (cancelBtn) cancelBtn.addEventListener('click', () => { requestCloseWorkspace(); });
  if (saveBtn) saveBtn.addEventListener('click', () => { handleCommitSave(); });
  if (editRootBtn) editRootBtn.addEventListener('click', () => enterSectionEditor(null));
  if (cancelSectionBtn) cancelSectionBtn.addEventListener('click', () => { requestCancelSection(); });
  if (applySectionBtn) applySectionBtn.addEventListener('click', () => handleApplySection(false));
  if (forceApplyBtn) forceApplyBtn.addEventListener('click', () => handleApplySection(true));

  if (openApiBtn) {
    openApiBtn.addEventListener('click', () => {
      if (onOpenOpenApiCallback) onOpenOpenApiCallback();
    });
  }

  if (copyDocBtn) {
    copyDocBtn.addEventListener('click', () => {
      const textToCopy = wsState.phase === 'SECTION_EDITOR' && editorController
        ? editorController.getValue()
        : wsState.rootText;
      if (navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(textToCopy).catch(() => {});
      }
      const capturedToken = wsState.sessionToken;
      copyDocBtn.textContent = '✅ Copied!';
      setTimeout(() => {
        if (isSessionTokenCurrent(wsState, capturedToken) && copyDocBtn.isConnected) {
          copyDocBtn.textContent = '📋 Copy';
        }
      }, 1500);
    });
  }

  if (viewModeToggle) {
    viewModeToggle.addEventListener('click', (e) => {
      if (!(e.target instanceof Element)) return;
      const btn = e.target.closest('[data-mode]');
      if (!btn) return;
      const nextMode = btn.getAttribute('data-mode') === 'raw' ? 'raw' : 'rich';
      transitionWorkspace({ type: 'SET_VIEWER_MODE', mode: nextMode });
      syncViewModeButtons();
      if (viewerController) {
        viewerController.setMode(nextMode);
      }
    });
  }

  if (templateSelect) {
    templateSelect.addEventListener('change', async () => {
      const nextKey = templateSelect.value;
      const tpl = wsState.templates.find((t) => t.key === nextKey);
      if (!tpl) return;

      if (isWorkspaceStateDirty(wsState)) {
        const outcome = await confirmDialog({
          title: 'Apply Template',
          message: 'Replace your current edits with the selected template?',
          confirmLabel: 'Apply Template',
          cancelLabel: 'Cancel',
          danger: true
        });
        if (outcome !== 'confirm') {
          templateSelect.value = wsState.currentTemplateKey;
          return;
        }
      }

      const nextText = tpl.buildText();
      const nextFmt = resolveDocumentFormat(nextText, wsState.rootFormat);
      transitionWorkspace({
        type: 'APPLY_TEMPLATE',
        templateKey: nextKey,
        templateText: nextText,
        rootFormat: nextFmt
      });
      renderDocumentViewer();
    });
  }

  if (formatBtn) {
    formatBtn.addEventListener('click', () => {
      if (!editorController || !isEffectiveFormatFormattable(editorController.getValue())) return;
      const nextVal = editorController.formatCode();
      transitionWorkspace({ type: 'UPDATE_SECTION_DRAFT', draft: nextVal });
      syncFormatButtons(nextVal);
      updateValidationUi(nextVal);
      syncDirtyBadge();
      updateDescriptorPill();
    });
  }

  if (minifyBtn) {
    minifyBtn.addEventListener('click', () => {
      if (!editorController || !isEffectiveFormatFormattable(editorController.getValue())) return;
      const nextVal = editorController.compactCode();
      transitionWorkspace({ type: 'UPDATE_SECTION_DRAFT', draft: nextVal });
      syncFormatButtons(nextVal);
      updateValidationUi(nextVal);
      syncDirtyBadge();
      updateDescriptorPill();
    });
  }

  /** @param {string} engineName */
  const switchEngine = (engineName) => {
    setEditorEngine(engineName);
    if (editorController) {
      editorController.setEngine(engineName);
      editorController.focus();
    }
    syncEngineToggleButtons();
  };
  if (betaEngineBtn) betaEngineBtn.addEventListener('click', () => switchEngine('highlight-api'));
  if (legacyEngineBtn) legacyEngineBtn.addEventListener('click', () => switchEngine('legacy-duallayer'));

  const breadcrumbsEl = el('workspace-breadcrumbs');
  if (breadcrumbsEl) {
    breadcrumbsEl.addEventListener('click', (e) => {
      if (!(e.target instanceof Element)) return;
      const rootCrumb = e.target.closest('[data-bc-root="true"]');
      if (rootCrumb && wsState.phase === 'SECTION_EDITOR') {
        requestCancelSection();
      }
    });
  }

  document.addEventListener('keydown', (e) => {
    if (!isModalOpen(state.modal, 'document-workspace') || e.key !== 'Escape') return;
    const confirmModal = el('modal-confirm');
    if (confirmModal && !confirmModal.classList.contains('hidden')) {
      return;
    }
    e.preventDefault();
    requestCloseWorkspace();
  });
}

/**
 * Opens the unified Document Workspace modal.
 *
 * @param {!WorkspaceOptions=} opts
 * @returns {void}
 */
export function openDocumentWorkspace(opts = {}) {
  initDocumentWorkspace();
  const modal = el('modal-document-workspace');
  if (!modal) return;

  const title = opts.title || 'Document Workspace';
  const nextRootText = opts.text != null ? String(opts.text) : '';
  const nextRootFormat = resolveDocumentFormat(nextRootText, opts.format || null);
  const nextHeaders = opts.headers !== undefined ? opts.headers : null;
  const nextBufferType = opts.bufferType || null;
  const editable = Boolean(opts.editable);
  const saveLabel = opts.saveLabel || '💾 Save';
  const viewerMode = opts.mode === 'raw' ? 'raw' : 'rich';
  const templates = normalizeTemplateList(opts.templates);
  const defaultTemplateKey = (opts.defaultTemplateKey && templates.some((t) => t.key === opts.defaultTemplateKey))
    ? opts.defaultTemplateKey
    : (templates.length > 0 ? templates[0].key : '');

  onCommitCallback = typeof opts.onCommit === 'function' ? opts.onCommit : null;
  onOpenOpenApiCallback = typeof opts.onOpenOpenApi === 'function' ? opts.onOpenOpenApi : null;

  const startInEditor = Boolean(opts.startInEditor) && editable;
  const initialChain = (startInEditor && opts.initialSectionPath)
    ? findNodeChainByPath(nextRootText, opts.initialSectionPath)
    : null;
  const seed = startInEditor
    ? resolveSectionEditorSeed(nextRootText, nextRootFormat, initialChain)
    : { initialText: '', sectionFmt: nextRootFormat };

  transitionWorkspace({
    type: 'OPEN',
    title,
    rootText: nextRootText,
    rootFormat: nextRootFormat,
    rootHeaders: nextHeaders,
    rootBufferType: nextBufferType,
    isEditable: editable,
    saveLabel,
    viewerDisplayMode: viewerMode,
    templates,
    currentTemplateKey: defaultTemplateKey,
    startInEditor,
    activeSectionChain: initialChain,
    sectionInitialText: seed.initialText,
    sectionFormat: seed.sectionFmt
  });

  const tplSelect = elSelect('workspace-template-select');
  const openApiBtn = el('btn-workspace-open-openapi');
  if (tplSelect) {
    tplSelect.innerHTML = wsState.templates
      .map((t) => `<option value="${escapeHtml(t.key)}">${escapeHtml(t.label)}</option>`)
      .join('');
    if (wsState.currentTemplateKey) {
      tplSelect.value = wsState.currentTemplateKey;
    }
  }
  if (openApiBtn) {
    openApiBtn.classList.toggle('hidden', !onOpenOpenApiCallback);
  }

  const titleEl = el('workspace-title');
  if (titleEl) {
    titleEl.textContent = wsState.title;
  }

  if (!isModalOpen(state.modal, 'document-workspace')) {
    previousModal = state.modal;
  }
  dispatch({
    type: 'SET_MODAL',
    modal: modalDocumentWorkspace(
      wsState.title,
      wsState.isEditable,
      wsState.phase === 'SECTION_EDITOR' ? 'SECTION_EDITOR' : 'DOCUMENT_VIEWER'
    )
  });
  modal.classList.remove('hidden');

  if (wsState.phase === 'SECTION_EDITOR') {
    renderSectionEditor();
  } else {
    renderDocumentViewer(opts.initialSectionPath || null);
  }
}

/**
 * Closes the Document Workspace modal.
 * If `force` is false and unsaved changes exist, prompts via confirmation dialog.
 *
 * @param {boolean=} force
 * @returns {boolean} True if closed synchronously
 */
export function closeDocumentWorkspace(force = false) {
  if (!isModalOpen(state.modal, 'document-workspace')) return true;
  if (!force) {
    requestCloseWorkspace();
    return false;
  }

  transitionWorkspace({ type: 'CLOSE' });
  finalizeWorkspaceDomClose();
  return true;
}

/** @returns {boolean} */
export function isWorkspaceOpen() {
  return isModalOpen(state.modal, 'document-workspace') && isWorkspaceOpenState(wsState);
}

/** @returns {boolean} */
export function isDocumentWorkspaceOpen() {
  return isWorkspaceOpen();
}

/** @returns {boolean} */
export function isWorkspaceDirty() {
  if (!isModalOpen(state.modal, 'document-workspace')) return false;
  if (wsState.phase === 'SECTION_EDITOR' && editorController) {
    const latest = editorController.getValue();
    if (latest !== wsState.sectionDraft) {
      transitionWorkspace({ type: 'UPDATE_SECTION_DRAFT', draft: latest });
    }
  }
  return isWorkspaceStateDirty(wsState);
}

/** @returns {string} */
export function getWorkspaceRootText() {
  return wsState.rootText;
}
