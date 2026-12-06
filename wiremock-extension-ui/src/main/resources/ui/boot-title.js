if (window.location.pathname.endsWith('/ui')) {
  window.location.replace(window.location.pathname + '/' + window.location.search + window.location.hash);
}
(function() {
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
  } catch (_) {}
})();
