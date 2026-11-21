/*
 * Transcriber page script.
 *
 * Injected into the WebView by MainActivity. It finds the part of the page that
 * scrolls, scrolls it from the very top to the very bottom one screen at a
 * time, and collects the text it passes. On a Claude share page it collects the
 * conversation message by message (USER / CLAUDE); on any other page it
 * collects the page's visible text line by line.
 *
 * Each snapshot is merged into what was already collected, so pages that only
 * keep the on-screen part in memory ("virtualised" lists) are still copied in
 * full. If the page keeps everything in memory, the final full copy is used.
 *
 * Safe to inject repeatedly: it only installs itself once per page.
 */
(function () {
  'use strict';
  var VERSION = 3;
  if (window.__cc && window.__cc.version === VERSION) return;

  // Selectors for message containers, tried in order. The first one that
  // matches anything on the page is used for that role.
  var USER_SELECTORS = [
    '[data-testid="user-message"]',
    '[data-testid="human-message"]',
    '.font-user-message'
  ];
  var CLAUDE_SELECTORS = [
    '.font-claude-response',
    '.font-claude-message',
    '[data-testid="assistant-message"]',
    '[data-testid="claude-message"]'
  ];
  var EXPAND_LABELS = ['show more', 'read more', 'see more', 'expand', 'show full message'];

  var SEP = '\u0001'; // between role and text inside one collected turn
  var GAP = '\u0002'; // marks a spot where two snapshots did not overlap

  var api = { version: VERSION, cancel: false };
  window.__cc = api;

  function sleep(ms) {
    return new Promise(function (resolve) { setTimeout(resolve, ms); });
  }

  function cleanText(t) {
    return String(t || '')
      .replace(/\r\n?/g, '\n')
      .replace(/ /g, ' ')
      .replace(/[ \t]+\n/g, '\n')
      .replace(/\n{3,}/g, '\n\n')
      .trim();
  }

  function pickSelector(list) {
    for (var i = 0; i < list.length; i++) {
      if (document.querySelector(list[i])) return list[i];
    }
    return null;
  }

  function turnSelectors() {
    return { user: pickSelector(USER_SELECTORS), claude: pickSelector(CLAUDE_SELECTORS) };
  }

  function countTurns() {
    var s = turnSelectors();
    var sel = [s.user, s.claude].filter(Boolean).join(',');
    return sel ? document.querySelectorAll(sel).length : 0;
  }

  // All message turns currently in the page, in page order, as "U\u0001text"
  // or "A\u0001text" strings.
  function getTurns() {
    var s = turnSelectors();
    var sel = [s.user, s.claude].filter(Boolean).join(',');
    if (!sel) return [];
    var out = [];
    var last = null;
    var els = document.querySelectorAll(sel); // document order
    for (var i = 0; i < els.length; i++) {
      var el = els[i];
      if (last && last.contains(el)) continue; // nested match inside a kept one
      last = el;
      var role = s.claude && el.matches(s.claude) ? 'A' : 'U';
      var text = cleanText(el.innerText).replace(/\n+(show less|show more)$/i, '');
      if (text) out.push(role + SEP + text);
    }
    return out;
  }

  function isDocScroller(el) {
    return el === document.scrollingElement || el === document.documentElement || el === document.body;
  }

  // The element that actually scrolls the page content. Claude pages scroll an
  // inner panel rather than the window, so look for the biggest scrollable box.
  function findScroller() {
    var docEl = document.scrollingElement || document.documentElement;
    var best = docEl;
    var bestRange = docEl.scrollHeight - docEl.clientHeight;
    if (!document.body) return best;
    var all = document.body.getElementsByTagName('*');
    for (var i = 0; i < all.length; i++) {
      var el = all[i];
      if (el.clientHeight < 100) continue;
      var range = el.scrollHeight - el.clientHeight;
      if (range <= bestRange + 20) continue;
      var oy = getComputedStyle(el).overflowY;
      if (oy === 'auto' || oy === 'scroll' || oy === 'overlay') {
        best = el;
        bestRange = range;
      }
    }
    return best;
  }

  function contentRoot(scroller) {
    var main = document.querySelector('main');
    if (main && cleanText(main.innerText).length > 50) return main;
    if (scroller && !isDocScroller(scroller)) return scroller;
    return document.body;
  }

  function getLines(root) {
    var t = cleanText(root ? root.innerText : '');
    return t ? t.split('\n') : [];
  }

  function setScroll(el, y) {
    try {
      el.scrollTo({ top: y, behavior: 'instant' });
    } catch (e) {
      el.scrollTop = y;
    }
  }

  // Clicks "Show more" style buttons so collapsed messages are copied in full.
  var clicked = new WeakSet();
  function expandCollapsed() {
    var n = 0;
    var buttons = document.querySelectorAll('button, [role="button"]');
    for (var i = 0; i < buttons.length; i++) {
      var b = buttons[i];
      if (clicked.has(b)) continue;
      var label = String(b.innerText || b.textContent || '').trim().toLowerCase();
      if (EXPAND_LABELS.indexOf(label) !== -1) {
        clicked.add(b);
        try { b.click(); n++; } catch (e) { /* ignore */ }
      }
    }
    return n;
  }

  function sameRun(a, ai, b, bi, len) {
    for (var k = 0; k < len; k++) {
      if (a[ai + k] !== b[bi + k]) return false;
    }
    return true;
  }

  // Merges a new snapshot into the collected list using the longest overlap.
  function merge(acc, snap, state) {
    var n = acc.length;
    var m = snap.length;
    if (!m) return acc;
    if (!n) return snap.slice();
    if (m >= n && sameRun(snap, 0, acc, 0, n)) return snap.slice();
    var p, q, len;
    // Snapshot starts somewhere inside what we already have.
    for (p = 0; p < n; p++) {
      if (acc[p] !== snap[0]) continue;
      len = Math.min(n - p, m);
      if (sameRun(acc, p, snap, 0, len)) {
        return n - p >= m ? acc : acc.concat(snap.slice(n - p));
      }
    }
    // What we already have starts somewhere inside the snapshot.
    for (q = 1; q < m; q++) {
      if (snap[q] !== acc[0]) continue;
      len = Math.min(m - q, n);
      if (sameRun(snap, q, acc, 0, len)) {
        return m - q >= n ? snap.slice() : snap.slice(0, q).concat(acc);
      }
    }
    state.gaps++;
    return acc.concat([GAP], snap);
  }

  function cleanTitle() {
    var t = cleanText(document.title).replace(/\s*[-|–—\\]\s*Claude\s*$/i, '');
    if (!t || /^claude$/i.test(t)) {
      var h = document.querySelector('h1');
      if (h) t = cleanText(h.innerText);
    }
    return t || 'Claude page';
  }

  function format(items, mode, state, meta) {
    var out = [];
    out.push(meta.title);
    out.push('Source: ' + meta.url);
    out.push('Copied: ' + meta.when);
    var count = 0;
    for (var i = 0; i < items.length; i++) if (items[i] !== GAP) count++;
    if (mode === 'turns') out.push('Messages: ' + count);
    if (state.gaps) {
      out.push('Note: ' + state.gaps + ' place(s) below are marked [...] where the page may have skipped text.');
    }
    out.push('');
    if (mode === 'turns') {
      var num = 0;
      for (var j = 0; j < items.length; j++) {
        if (items[j] === GAP) {
          out.push('[...]');
          out.push('');
          continue;
        }
        num++;
        var cut = items[j].indexOf(SEP);
        var role = items[j].slice(0, cut) === 'A' ? 'CLAUDE' : 'USER';
        out.push('======== ' + num + '. ' + role + ' ========');
        out.push('');
        out.push(items[j].slice(cut + 1));
        out.push('');
      }
    } else {
      for (var k = 0; k < items.length; k++) out.push(items[k] === GAP ? '\n[...]\n' : items[k]);
    }
    return { text: out.join('\n').replace(/\n{3,}/g, '\n\n').trim() + '\n', count: count };
  }

  function bridge() {
    return window.TranscriberBridge || null;
  }

  function report(token, obj) {
    obj.token = token;
    var b = bridge();
    if (b) {
      try { b.progress(JSON.stringify(obj)); } catch (e) { /* ignore */ }
    }
    if (typeof api.onProgress === 'function') api.onProgress(obj);
  }

  function isChallenge() {
    var title = document.title || '';
    if (/just a moment|attention required/i.test(title)) return true;
    if (countTurns() > 0) return false;
    var body = document.body ? String(document.body.innerText || '').slice(0, 2000) : '';
    return /performing security verification|verify you are human|checking your browser|checking if the site connection is secure/i.test(body);
  }

  // Cheap status check, polled by the app while the page loads.
  api.probe = function () {
    return {
      href: String(location.href),
      title: document.title || '',
      ready: document.readyState,
      challenge: isChallenge(),
      turns: countTurns(),
      textLen: document.body ? (document.body.textContent || '').length : 0
    };
  };

  api.run = async function (opts) {
    opts = opts || {};
    var token = opts.token || 0;
    var stepDelay = opts.stepDelay || 300;
    var maxSteps = opts.maxSteps || 6000;
    api.cancel = false;

    var state = { gaps: 0 };
    var mode = countTurns() > 0 ? 'turns' : 'text';
    var scroller = findScroller();
    var snapshot = function () {
      return mode === 'turns' ? getTurns() : getLines(contentRoot(scroller));
    };

    setScroll(scroller, 0);
    await sleep(600);
    if (expandCollapsed()) await sleep(400);

    var acc = [];
    var bottomChecks = 0;
    var noMove = 0;

    for (var step = 0; step < maxSteps; step++) {
      if (api.cancel) throw new Error('Stopped');
      if (expandCollapsed()) await sleep(250);

      acc = merge(acc, snapshot(), state);

      var max = Math.max(0, scroller.scrollHeight - scroller.clientHeight);
      var pos = scroller.scrollTop;
      report(token, {
        pct: max > 0 ? Math.min(100, Math.round((pos / max) * 100)) : 100,
        items: acc.length,
        mode: mode
      });

      if (pos >= max - 4) {
        // At the bottom: give the page a moment in case it loads more.
        bottomChecks++;
        if (bottomChecks >= 3) break;
        await sleep(700);
        continue;
      }
      bottomChecks = 0;

      setScroll(scroller, pos + Math.max(200, Math.floor(scroller.clientHeight * 0.75)));
      await sleep(stepDelay);

      if (scroller.scrollTop <= pos + 1) {
        // Scrolling did not move. The page may have swapped its scroll panel.
        var again = findScroller();
        if (again !== scroller) {
          scroller = again;
          noMove = 0;
        } else if (++noMove >= 3) {
          break;
        }
      } else {
        noMove = 0;
      }
    }

    if (expandCollapsed()) await sleep(400);
    var finalSnap = snapshot();
    acc = merge(acc, finalSnap, state);
    // If the page kept everything loaded, the final full copy already holds
    // all that was seen while scrolling, and is the cleanest version to save.
    var inFinal = new Set(finalSnap);
    var seen = 0;
    var missing = 0;
    for (var i = 0; i < acc.length; i++) {
      if (acc[i] === GAP) continue;
      seen++;
      if (!inFinal.has(acc[i])) missing++;
    }
    var virtualised = missing > Math.max(2, seen * 0.02);
    var items = acc;
    if (!virtualised) {
      items = finalSnap;
      state.gaps = 0;
    }

    var meta = {
      title: cleanTitle(),
      url: String(location.href),
      when: new Date().toLocaleString()
    };
    var result = format(items, mode, state, meta);
    return {
      token: token,
      title: meta.title,
      url: meta.url,
      mode: mode,
      count: result.count,
      gaps: state.gaps,
      virtualised: virtualised,
      text: result.text
    };
  };

  // Entry point used by the app: runs and reports back through the bridge.
  api.start = function (opts) {
    var token = (opts && opts.token) || 0;
    api.run(opts).then(function (r) {
      var b = bridge();
      if (b) b.done(JSON.stringify(r));
    }, function (e) {
      var b = bridge();
      if (b) b.fail(JSON.stringify({ token: token, message: String((e && e.message) || e) }));
    });
    return true;
  };
})();
