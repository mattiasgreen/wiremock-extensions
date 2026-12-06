(function() {
  if (window.location.pathname.endsWith('/ui')) {
    window.location.replace(window.location.pathname + '/' + window.location.search + window.location.hash);
  }
  try {
    const params = new URLSearchParams(window.location.search || '');
    let target = params.get('wiremock') || params.get('target');
    if (!target && window.location.hash && window.location.hash.includes('?')) {
      const hashParams = new URLSearchParams(window.location.hash.split('?')[1]);
      target = hashParams.get('wiremock') || hashParams.get('target');
    }
    let uri = target ? target.trim().replace(/\/+$/, '') : '';
    if (!uri && window.location && window.location.origin && window.location.origin !== 'null') {
      const prefix = window.location.pathname.includes('/__admin/ui')
        ? window.location.pathname.substring(0, window.location.pathname.indexOf('/__admin/ui'))
        : '';
      uri = (window.location.origin + prefix).replace(/\/+$/, '');
    }
    if (uri) {
      document.title = 'WMC - ' + uri;
    }
  } catch (e) {
    // Ignore malformed URL parameters during early boot
  }

  const applyInitialTab = function() {
    const h = (window.location.hash || '').replace(/^#/, '').split('?')[0].toLowerCase();
    /** @type {!Object<string, string>} */
    const map = {
      'journal': 'tab-journal',
      'tester': 'tab-tester',
      'scenarios': 'tab-scenarios',
      'netem': 'tab-netem',
      'queues': 'tab-queues',
    };
    const main = document.querySelector('main.main-container');
    if (map[h] && main) {
      main.setAttribute('data-active-tab', map[h]);
    }
  };

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', applyInitialTab, { once: true });
  } else {
    applyInitialTab();
  }
})();
