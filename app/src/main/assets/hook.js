/*
 * Transcriber document-start hook (claude.ai only).
 *
 * Installed by MainActivity so it runs before the page's own scripts. When the
 * share page downloads its own chat data (/api/chat_snapshots/...), this keeps
 * a copy of that same response for extract.js to read. It makes no requests of
 * its own and passes the page's response through untouched.
 *
 * window.__ccSnapshot = { url, state: 'pending'|'done'|'error', status, bytes, text }
 */
(function () {
  'use strict';
  if (window.__ccHook) return;
  window.__ccHook = true;
  var SNAPSHOT = /\/api\/(organizations\/[^/]+\/)?chat_snapshots\/[0-9a-fA-F-]{36}/;
  var original = window.fetch;
  if (typeof original !== 'function') return;

  function keepCopy(url, promise) {
    var s = { url: url, state: 'pending', status: 0, bytes: 0, text: null };
    window.__ccSnapshot = s;
    promise.then(function (response) {
      s.status = response.status;
      if (!response.ok || !response.body || !/json/i.test(response.headers.get('content-type') || '')) {
        s.state = 'error';
        return;
      }
      var reader = response.clone().body.getReader();
      var decoder = new TextDecoder();
      var pieces = [];
      function pump() {
        return reader.read().then(function (r) {
          if (r.done) {
            pieces.push(decoder.decode());
            s.text = pieces.join('');
            pieces = null;
            s.state = 'done';
            return;
          }
          s.bytes += r.value.length;
          pieces.push(decoder.decode(r.value, { stream: true }));
          return pump();
        });
      }
      return pump();
    }).catch(function (e) {
      s.state = 'error';
      s.error = String(e);
    });
  }

  window.fetch = function (input, init) {
    var p = original.apply(this, arguments);
    try {
      var url = typeof input === 'string' ? input : (input && input.url) || String(input);
      if (SNAPSHOT.test(url)) {
        var old = window.__ccSnapshot;
        // Keep the first good copy; a later re-fetch only replaces a failed one.
        if (!old || old.state === 'error') keepCopy(url, p);
      }
    } catch (e) { /* never break the page */ }
    return p;
  };
})();
