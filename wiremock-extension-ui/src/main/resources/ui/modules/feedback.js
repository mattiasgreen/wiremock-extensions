/**
 * Non-blocking toast notifications and accessible <dialog> confirmation helper.
 * Replaces blocking window.alert() and window.confirm() across the UI.
 */

/**
 * Displays a non-blocking toast notification in #toast-container.
 * @param {string} message
 * @param {string=} type One of 'info', 'success', 'error'
 * @param {number=} durationMs Auto-dismiss duration in milliseconds
 */
export function showToast(message, type = 'info', durationMs = 5000) {
  const container = document.getElementById('toast-container');
  if (!container) return;

  const toast = document.createElement('div');
  const variant = (type === 'error' || type === 'success') ? type : 'info';
  toast.className = `toast toast-${variant}`;
  toast.setAttribute('data-testid', 'toast-message');
  toast.setAttribute('role', variant === 'error' ? 'alert' : 'status');

  const textSpan = document.createElement('span');
  textSpan.className = 'toast-text';
  textSpan.textContent = String(message || '');

  const closeBtn = document.createElement('button');
  closeBtn.type = 'button';
  closeBtn.className = 'toast-close';
  closeBtn.setAttribute('aria-label', 'Dismiss notification');
  closeBtn.textContent = '×';

  let dismissed = false;
  const dismiss = () => {
    if (dismissed) return;
    dismissed = true;
    toast.remove();
  };

  closeBtn.addEventListener('click', dismiss);
  toast.appendChild(textSpan);
  toast.appendChild(closeBtn);
  container.appendChild(toast);

  if (durationMs > 0) {
    setTimeout(dismiss, durationMs);
  }
}

/**
 * Opens the accessible <dialog id="confirm-dialog"> and resolves to true if confirmed.
 * @param {string} message
 * @param {{ title: (string|undefined), confirmLabel: (string|undefined) }=} options
 * @return {!Promise<boolean>}
 */
export function confirmAction(message, options = {}) {
  const dialogEl = document.getElementById('confirm-dialog');
  if (!(dialogEl instanceof HTMLDialogElement)) {
    return Promise.resolve(false);
  }

  const titleEl = document.getElementById('confirm-dialog-title');
  const msgEl = document.getElementById('confirm-dialog-message');
  const okBtn = document.getElementById('btn-confirm-ok');
  const cancelBtn = document.getElementById('btn-confirm-cancel');
  const closeBtn = document.getElementById('btn-confirm-close');

  if (titleEl) {
    titleEl.textContent = (options && options.title) ? options.title : 'Confirm Action';
  }
  if (msgEl) {
    msgEl.textContent = String(message || '');
  }
  if (okBtn) {
    okBtn.textContent = (options && options.confirmLabel) ? options.confirmLabel : 'Confirm';
  }

  return new Promise((resolve) => {
    let settled = false;

    /** @param {boolean} result */
    const finish = (result) => {
      if (settled) return;
      settled = true;
      if (okBtn) okBtn.removeEventListener('click', onOk);
      if (cancelBtn) cancelBtn.removeEventListener('click', onCancel);
      if (closeBtn) closeBtn.removeEventListener('click', onCancel);
      dialogEl.removeEventListener('cancel', onNativeCancel);
      dialogEl.removeEventListener('click', onBackdropClick);
      if (dialogEl.open) {
        dialogEl.close();
      }
      resolve(result);
    };

    const onOk = () => finish(true);
    const onCancel = () => finish(false);
    /** @param {!Event} e */
    const onNativeCancel = (e) => {
      e.preventDefault();
      finish(false);
    };
    /** @param {!Event} e */
    const onBackdropClick = (e) => {
      if (e.target === dialogEl) {
        finish(false);
      }
    };

    if (okBtn) okBtn.addEventListener('click', onOk);
    if (cancelBtn) cancelBtn.addEventListener('click', onCancel);
    if (closeBtn) closeBtn.addEventListener('click', onCancel);
    dialogEl.addEventListener('cancel', onNativeCancel);
    dialogEl.addEventListener('click', onBackdropClick);

    if (typeof dialogEl.showModal === 'function') {
      if (!dialogEl.open) {
        dialogEl.showModal();
      }
    } else {
      dialogEl.setAttribute('open', '');
    }
    if (okBtn instanceof HTMLElement) {
      okBtn.focus();
    }
  });
}
