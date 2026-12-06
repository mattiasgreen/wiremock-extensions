/**
 * Thin shell adapter over pure core application state (`modules/core/app-state.js`).
 * Bridges browser `window.location` / `window.history` with pure state & URL helpers.
 */

import {
  parseTargetUrl,
  resolveTargetFromParams,
  resolveStrategyFromParams,
  computeWireMockUri,
  createInitialAppState
} from './core/app-state.js';

export { parseTargetUrl };

export function getInitialTargetUrl() {
  if (typeof window === 'undefined') return '';
  return resolveTargetFromParams(window.location.search || '', window.location.hash || '');
}

export function getInitialConnectionStrategy() {
  if (typeof window === 'undefined') return 'proxy';
  return resolveStrategyFromParams(window.location.search || '', window.location.hash || '');
}

export function setTargetUrlInLocation(newTarget, strategy = 'proxy') {
  if (typeof window === 'undefined') return;
  const clean = (newTarget || '').trim().replace(/\/+$/, '');
  state.apiBaseUrl = clean;
  state.targetConfig = parseTargetUrl(clean);
  state.connectionStrategy = strategy === 'direct' ? 'direct' : 'proxy';

  const url = new URL(window.location.href);
  if (clean) {
    url.searchParams.set('wiremock', clean);
    if (state.connectionStrategy === 'direct') {
      url.searchParams.set('strategy', 'direct');
    } else {
      url.searchParams.delete('strategy');
    }
  } else {
    url.searchParams.delete('wiremock');
    url.searchParams.delete('target');
    url.searchParams.delete('strategy');
  }
  if (url.hash && url.hash.includes('?')) {
    const parts = url.hash.split('?');
    const hashParams = new URLSearchParams(parts[1]);
    hashParams.delete('wiremock');
    hashParams.delete('target');
    hashParams.delete('strategy');
    const newHashQ = hashParams.toString();
    url.hash = parts[0] + (newHashQ ? '?' + newHashQ : '');
  }

  if (window.history && window.history.replaceState) {
    window.history.replaceState(null, '', url.pathname + url.search + url.hash);
  } else {
    window.location.search = url.search;
  }
}

export function getWireMockUri() {
  const hasLocation = typeof window !== 'undefined' && window.location;
  const origin = hasLocation ? (window.location.origin || '') : '';
  const pathname = hasLocation ? (window.location.pathname || '') : '';
  return computeWireMockUri(
    state ? state.targetConfig : null,
    origin,
    pathname,
    state ? state.apiBaseUrl : ''
  );
}

const initialTarget = getInitialTargetUrl();
const initialStrategy = getInitialConnectionStrategy();

export const state = createInitialAppState(initialTarget, initialStrategy);
