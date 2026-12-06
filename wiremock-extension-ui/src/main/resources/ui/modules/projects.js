/**
 * Project & API grouping, inference, and filter management.
 * Invariant: Stubs without metadata are grouped via URL base segment heuristic or 'Ungrouped'.
 */
import { state } from './state.js';
import {
  getActiveStubs,
  getDisabledStubs,
  getStaticStubs,
  isStubDisabled,
  getDynamicRuleCount
} from './core/app-state.js';
import { elements } from './dom.js';
import { showToast } from './feedback.js';
import { setProjectMode, snapshotProjectRecordings } from './api.js';
import {
  extractBaseSegment,
  getStubProject,
  getStubApi
} from './core/stub-helpers.js';

export { extractBaseSegment, getStubProject, getStubApi };

export function computeProjects() {
  const all = getStaticStubs(state);
  const projectsMap = new Map();

  all.forEach(stub => {
    const proj = getStubProject(stub);
    const isDisabled = isStubDisabled(state, stub.id);
    if (!projectsMap.has(proj)) {
      projectsMap.set(proj, { name: proj, total: 0, active: 0, disabled: 0 });
    }
    const entry = projectsMap.get(proj);
    entry.total++;
    if (isDisabled) entry.disabled++;
    else entry.active++;
  });

  return Array.from(projectsMap.values()).sort((a, b) => a.name.localeCompare(b.name));
}

export function renderProjectSelector() {
  const select = document.getElementById('project-filter-select');
  if (!select) return;

  const projects = computeProjects();
  const currentVal = state.selectedProject || '';

  select.innerHTML = '<option value="">📁 All Projects (' + getStaticStubs(state).length + ')</option>';
  projects.forEach(p => {
    const opt = document.createElement('option');
    opt.value = p.name;
    opt.textContent = `📁 ${p.name} (${p.total} · ${p.active} active)`;
    if (p.name === currentVal) opt.selected = true;
    select.appendChild(opt);
  });

  updateFilterCounts();
}

export function updateFilterCounts() {
  const countAll = document.getElementById('count-filter-all');
  const countActive = document.getElementById('count-filter-active');
  const countDisabled = document.getElementById('count-filter-disabled');
  const countDynamic = document.getElementById('count-filter-dynamic');

  let activeList = getActiveStubs(state);
  let disabledList = getDisabledStubs(state);
  const dynamicRulesCount = getDynamicRuleCount(state);

  if (state.selectedProject) {
    activeList = activeList.filter(s => getStubProject(s) === state.selectedProject);
    disabledList = disabledList.filter(s => getStubProject(s) === state.selectedProject);
  }

  if (countAll) countAll.textContent = activeList.length + disabledList.length + (state.selectedProject ? 0 : dynamicRulesCount);
  if (countActive) countActive.textContent = activeList.length;
  if (countDisabled) countDisabled.textContent = disabledList.length;
  if (countDynamic) countDynamic.textContent = dynamicRulesCount;

  updateProjectLifecycleBar();
}

export function updateProjectLifecycleBar() {
  const bar = elements.projectLifecycleBar;
  if (!bar) return;

  const allStubs = getStaticStubs(state);
  const activeStubs = getActiveStubs(state);
  const projStubs = state.selectedProject
    ? allStubs.filter(s => getStubProject(s) === state.selectedProject)
    : allStubs;
  const proxyStubs = projStubs.filter(s => (s.response && !!s.response.proxyBaseUrl) || (s.metadata && s.metadata.mode === 'proxy'));

  if (proxyStubs.length === 0) {
    bar.classList.add('hidden');
    return;
  }

  bar.classList.remove('hidden');

  if (elements.projectActiveName) {
    elements.projectActiveName.textContent = state.selectedProject || 'All Projects';
  }

  const activeProxy = proxyStubs.some(s => activeStubs.some(c => c.id === s.id));

  if (elements.projectModeBadge) {
    if (activeProxy) {
      elements.projectModeBadge.textContent = 'LIVE PROXY';
      elements.projectModeBadge.className = 'project-mode-badge mode-proxy';
    } else {
      elements.projectModeBadge.textContent = 'STUBS MODE';
      elements.projectModeBadge.className = 'project-mode-badge mode-stubs';
    }
  }

  if (elements.btnProjectModeToggle) {
    elements.btnProjectModeToggle.textContent = activeProxy ? '🟣 Switch to Stubs' : '🟢 Switch to Proxy';
    elements.btnProjectModeToggle.title = activeProxy
      ? 'Disable proxy stubs and activate recorded static stubs'
      : 'Disable static stubs and activate live proxy stubs';
  }
}

export function setupProjectLifecycleBar(loadDataFn) {
  if (elements.btnProjectModeToggle) {
    elements.btnProjectModeToggle.addEventListener('click', async () => {
      const targetProject = state.selectedProject || '_all';
      const allStubs = getStaticStubs(state);
      const activeStubs = getActiveStubs(state);
      const projStubs = state.selectedProject
        ? allStubs.filter(s => getStubProject(s) === state.selectedProject)
        : allStubs;
      const proxyStubs = projStubs.filter(s => (s.response && !!s.response.proxyBaseUrl) || (s.metadata && s.metadata.mode === 'proxy'));
      const activeProxy = proxyStubs.some(s => activeStubs.some(c => c.id === s.id));
      const targetMode = activeProxy ? 'stubs' : 'proxy';

      try {
        elements.btnProjectModeToggle.disabled = true;
        await setProjectMode(targetProject, targetMode);
        if (loadDataFn) await loadDataFn();
      } catch (err) {
        showToast('Failed to switch project mode: ' + err.message, 'error');
      } finally {
        if (elements.btnProjectModeToggle) elements.btnProjectModeToggle.disabled = false;
      }
    });
  }

  if (elements.btnProjectSnapshot) {
    elements.btnProjectSnapshot.addEventListener('click', async () => {
      const targetProject = state.selectedProject || '_all';
      try {
        elements.btnProjectSnapshot.disabled = true;
        elements.btnProjectSnapshot.textContent = 'Capturing...';
        const res = await snapshotProjectRecordings(targetProject);
        if (loadDataFn) await loadDataFn();
        showToast(`Snapshot complete! Captured ${res.totalRecorded || 0} stubs in disabled state for review.`, 'success');
      } catch (err) {
        showToast('Failed to snapshot project recordings: ' + err.message, 'error');
      } finally {
        if (elements.btnProjectSnapshot) {
          elements.btnProjectSnapshot.disabled = false;
          elements.btnProjectSnapshot.textContent = '📸 Snapshot';
        }
      }
    });
  }
}
