/**
 * Remote WireMock capability detection and graceful degradation manager.
 * Probes available extension admin endpoints and adapts UI controls accordingly.
 */
import { state } from './state.js';
import { elements, escapeHtml } from './dom.js';
import { activateTab, setRoute } from './router.js';

export const CAPABILITY_METADATA = [
  {
    key: 'core',
    module: 'wiremock',
    name: 'Core WireMock Engine',
    desc: 'Stub mappings, request journal, and scenario state machine',
    icon: '⚡',
    endpoint: '/__admin/mappings'
  },
  {
    key: 'lifecycle',
    module: 'wiremock-extension-ui',
    name: 'Stub Lifecycle & Pause',
    desc: 'Non-destructive pause/resume and bulk disable extensions',
    icon: '⏸️',
    endpoint: '/__admin/stubs/disabled'
  },
  {
    key: 'stateful',
    module: 'wiremock-extension-stateful',
    name: 'Dynamic Stateful API',
    desc: 'In-memory stateful AST simulation and multi-tenant rules',
    icon: '🧠',
    endpoint: '/__admin/stateful/models'
  },
  {
    key: 'netem',
    module: 'wiremock-extension-tcp-netem',
    name: 'TCP Network Emulation',
    desc: 'L4 latency, jitter, bandwidth throttle, and packet loss',
    icon: '🌐',
    endpoint: '/__admin/tcp-netem/proxies'
  },
  {
    key: 'metrics',
    module: 'wiremock-extension-otel',
    name: 'Prometheus & Otel Metrics',
    desc: 'In-process request count histograms and Prometheus scrape route',
    icon: '📊',
    endpoint: '/__admin/metrics/prometheus'
  }
];

const EXTRA_EXTENSION_METADATA = {
  'wiremock-extension-openapi': {
    key: 'openapi',
    name: 'OpenAPI Ingestion & Proxy',
    desc: 'OpenAPI 3.0/3.1 import, example synthesis, and proxy recording',
    icon: '📄'
  },
  'wiremock-extension-json-logging': {
    key: 'json-logging',
    name: 'JSON Traffic Logging',
    desc: 'Structured JSON logs with MDC correlation propagation',
    icon: '📝'
  },
  'wiremock-extension-casual': {
    key: 'casual',
    name: 'Casual / XATMI Gateway',
    desc: 'In-process Netty XATMI TCP gateway and XA transaction support',
    icon: '🔌'
  }
};

/**
 * Probes the upstream target WireMock server for installed extension endpoints
 * and backend build/plugin versions.
 * @param {Function} fetchFn - The configured doFetch function.
 * @returns {Promise<Object>} The resolved capability flags.
 */
export function detectCapabilities(fetchFn) {
  if (elements.targetCapabilitiesStatus && !state.capabilitiesDetected) {
    elements.targetCapabilitiesStatus.textContent = 'Probing...';
    elements.targetCapabilitiesStatus.style.color = 'var(--text-muted)';
  }

  const probePromises = CAPABILITY_METADATA.map(meta =>
    fetchFn(meta.endpoint, { method: 'GET' })
      .then(res => ({
        key: meta.key,
        active: res.status >= 200 && res.status < 300
      }))
      .catch(() => ({
        key: meta.key,
        active: false
      }))
  );

  const versionPromise = fetchFn('/__admin/ui/version', { method: 'GET' })
    .then(res => (res && res.status >= 200 && res.status < 300 ? res.json() : null))
    .catch(() => null);

  return Promise.all([Promise.all(probePromises), versionPromise])
    .then(([results, versionData]) => {
      results.forEach(r => {
        state.capabilities[r.key] = r.active;
      });
      state.backendVersionInfo = versionData && typeof versionData === 'object' ? versionData : null;
      state.capabilitiesDetected = true;
      applyCapabilityVisibility();
      renderTargetCapabilities();
      return state.capabilities;
    })
    .catch(err => {
      console.warn('Capability probing encountered error, falling back to basic defaults', err);
      state.backendVersionInfo = null;
      state.capabilitiesDetected = true;
      applyCapabilityVisibility();
      renderTargetCapabilities();
      return state.capabilities;
    });
}

/**
 * Applies visual degradation state to a button or control when an extension capability is missing.
 * Sets disabled attribute, visual style, and informative tooltip.
 */
export function applyControlState(element, isAvailable, missingTooltip) {
  if (!element) return;
  if (isAvailable) {
    element.removeAttribute('disabled');
    element.classList.remove('cap-disabled');
    if (element.hasAttribute('data-orig-title')) {
      element.setAttribute('title', element.getAttribute('data-orig-title'));
    } else {
      element.removeAttribute('title');
    }
  } else {
    if (!element.hasAttribute('data-orig-title') && element.getAttribute('title')) {
      element.setAttribute('data-orig-title', element.getAttribute('title'));
    }
    element.setAttribute('disabled', 'true');
    element.classList.add('cap-disabled');
    element.setAttribute('title', missingTooltip);
  }
}

/**
 * Toggles UI visual degradation state and informative tooltips depending on detected capabilities.
 */
export function applyCapabilityVisibility() {
  const caps = state.capabilities;

  // 1. TCP NetEm Tab & Container Banner
  if (elements.navTabNetem) {
    applyControlState(
      elements.navTabNetem,
      caps.netem,
      'TCP Network Emulation requires wiremock-extension-tcp-netem (/__admin/tcp-netem/proxies)'
    );
  }
  const tabNetem = document.getElementById('tab-netem');
  if (tabNetem) {
    let missingBanner = document.getElementById('netem-cap-missing-banner');
    if (!caps.netem) {
      if (!missingBanner) {
        missingBanner = document.createElement('div');
        missingBanner.id = 'netem-cap-missing-banner';
        missingBanner.className = 'cap-missing-banner';
        missingBanner.innerHTML = '<span>🌐 <strong>Extension Not Installed:</strong> <code>wiremock-extension-tcp-netem</code> is not active on this WireMock instance. Install the extension to enable L4 TCP latency, jitter, bandwidth throttling, and packet loss emulation.</span>';
        tabNetem.prepend(missingBanner);
      }
      missingBanner.classList.remove('hidden');
    } else if (missingBanner) {
      missingBanner.classList.add('hidden');
    }
  }

  // 2. Prometheus / Otel Metrics Link
  if (elements.linkMetrics) {
    applyControlState(
      elements.linkMetrics,
      caps.metrics,
      'Prometheus scrape route requires wiremock-extension-otel (/__admin/metrics/prometheus)'
    );
  }

  // 3. Stateful / Dynamic Stubs Controls
  if (elements.btnCreateDynamicStub) {
    applyControlState(
      elements.btnCreateDynamicStub,
      caps.stateful,
      'Stateful entity generator requires wiremock-extension-stateful'
    );
  }
  if (elements.btnFilterDynamic) {
    applyControlState(
      elements.btnFilterDynamic,
      caps.stateful,
      'Dynamic stateful simulation requires wiremock-extension-stateful'
    );
    if (!caps.stateful && state.activeFilter === 'dynamic') {
      state.activeFilter = 'all';
      if (elements.btnFilterAll) {
        document.querySelectorAll('.filter-pill').forEach(p => p.classList.remove('active'));
        elements.btnFilterAll.classList.add('active');
      }
    }
  }

  // 4. Lifecycle / Pause / Disable / Snapshot Controls
  if (elements.btnFilterDisabled) {
    applyControlState(
      elements.btnFilterDisabled,
      caps.lifecycle,
      'Disabled stub store requires wiremock-extension-ui lifecycle endpoint (/__admin/stubs/disabled)'
    );
    if (!caps.lifecycle && state.activeFilter === 'disabled') {
      state.activeFilter = 'all';
      if (elements.btnFilterAll) {
        document.querySelectorAll('.filter-pill').forEach(p => p.classList.remove('active'));
        elements.btnFilterAll.classList.add('active');
      }
    }
  }
  if (elements.btnBulkDisable) {
    applyControlState(
      elements.btnBulkDisable,
      caps.lifecycle,
      'Bulk pause requires wiremock-extension-ui lifecycle endpoint'
    );
  }
  if (elements.btnBulkEnable) {
    applyControlState(
      elements.btnBulkEnable,
      caps.lifecycle,
      'Bulk resume requires wiremock-extension-ui lifecycle endpoint'
    );
  }
  if (elements.btnToggleStub) {
    applyControlState(
      elements.btnToggleStub,
      caps.lifecycle,
      'Pausing/resuming stubs requires wiremock-extension-ui lifecycle endpoint'
    );
  }
  if (elements.btnProjectSnapshot) {
    applyControlState(
      elements.btnProjectSnapshot,
      caps.lifecycle,
      'Traffic snapshotting requires wiremock-extension-ui lifecycle endpoint'
    );
  }
}

function formatBuildVersionBadge(key, info) {
  if (!info) return '';
  if (typeof info === 'string') {
    const safe = escapeHtml(info);
    return `<span class="cap-version" data-testid="cap-version-${escapeHtml(key)}" title="${safe}">${safe}</span>`;
  }
  const commit = info.commit || '';
  const ts = info.buildTimestamp || '';
  if (!commit && !ts) return '';
  const label = ts ? `${commit} · ${ts}` : commit;
  const title = ts ? `Commit: ${commit} | Built: ${ts}` : `Commit: ${commit}`;
  return `<span class="cap-version" data-testid="cap-version-${escapeHtml(key)}" title="${escapeHtml(title)}">${escapeHtml(label)}</span>`;
}

/**
 * Renders the capability rows inside the Target Host modal, including detected plugin versions.
 */
export function renderTargetCapabilities() {
  if (!elements.targetCapabilitiesList) return;

  const caps = state.capabilities;
  const isDetected = state.capabilitiesDetected;
  const versionInfo = state.backendVersionInfo;
  const extVersions = (versionInfo && versionInfo.extensions) || {};

  if (elements.targetCapabilitiesStatus) {
    if (!isDetected) {
      elements.targetCapabilitiesStatus.textContent = 'Probing...';
      elements.targetCapabilitiesStatus.style.color = 'var(--text-muted)';
    } else {
      const activeCount = CAPABILITY_METADATA.filter(m => !!caps[m.key]).length;
      const totalCount = CAPABILITY_METADATA.length;
      if (activeCount === totalCount) {
        elements.targetCapabilitiesStatus.textContent = `All ${totalCount} extensions active`;
        elements.targetCapabilitiesStatus.style.color = '#34d399';
      } else {
        elements.targetCapabilitiesStatus.textContent = `${activeCount}/${totalCount} active (Degraded)`;
        elements.targetCapabilitiesStatus.style.color = '#f59e0b';
      }
    }
  }

  const coreRows = CAPABILITY_METADATA.map(meta => {
    const isActive = isDetected ? !!caps[meta.key] : true;
    const rowClass = isActive ? 'capability-row cap-active' : 'capability-row cap-missing';
    const badgeClass = isActive ? 'cap-badge cap-badge-active' : 'cap-badge cap-badge-missing';
    const badgeText = isActive ? 'Active' : 'Not Installed';

    let versionHtml = '';
    if (isDetected && isActive && versionInfo) {
      if (meta.key === 'core' && versionInfo.wiremockVersion) {
        versionHtml = formatBuildVersionBadge(meta.key, `v${versionInfo.wiremockVersion}`);
      } else if (meta.module && extVersions[meta.module]) {
        versionHtml = formatBuildVersionBadge(meta.key, extVersions[meta.module]);
      } else if (meta.key === 'lifecycle' && versionInfo.commit) {
        versionHtml = formatBuildVersionBadge(meta.key, versionInfo);
      }
    }

    return `
      <div class="${rowClass}" data-testid="cap-row-${meta.key}">
        <div class="cap-info">
          <span class="cap-icon">${meta.icon}</span>
          <div class="cap-text">
            <span class="cap-name">${meta.name}</span>
            <span class="cap-desc">${meta.desc}</span>
          </div>
        </div>
        <div class="cap-right">
          ${versionHtml}
          <span class="${badgeClass}" data-testid="cap-badge-${meta.key}">${badgeText}</span>
        </div>
      </div>
    `;
  });

  const extraRows = isDetected
    ? Object.entries(EXTRA_EXTENSION_METADATA)
        .filter(([moduleName]) => !!extVersions[moduleName])
        .map(([moduleName, meta]) => `
          <div class="capability-row cap-active" data-testid="cap-row-${meta.key}">
            <div class="cap-info">
              <span class="cap-icon">${meta.icon}</span>
              <div class="cap-text">
                <span class="cap-name">${meta.name}</span>
                <span class="cap-desc">${meta.desc}</span>
              </div>
            </div>
            <div class="cap-right">
              ${formatBuildVersionBadge(meta.key, extVersions[moduleName])}
              <span class="cap-badge cap-badge-active" data-testid="cap-badge-${meta.key}">Active</span>
            </div>
          </div>
        `)
    : [];

  elements.targetCapabilitiesList.innerHTML = [...coreRows, ...extraRows].join('');
}
