/*
 * Transcriber page script.
 *
 * Injected into the WebView by MainActivity, repeatedly (it installs itself
 * once per page).
 *
 *  - probe() reports how the page is doing while it loads: still loading,
 *    showing a security check, showing an error, or showing messages.
 *  - start() scrolls the page from the top to the very bottom and collects the
 *    text it passes. On a Claude chat page it collects message by message
 *    (USER / CLAUDE); on any other page it collects the visible text line by
 *    line. It reports back through window.TranscriberBridge.
 *
 * Messages are tracked by their element on the page, so a page that only keeps
 * the on-screen part loaded is still copied in full, and a page that keeps
 * everything is copied from its final, complete state.
 */
(function () {
  'use strict';
  var VERSION = 5;
  if (window.__cc && window.__cc.version === VERSION) return;

  // Message containers, tried in order; the first that matches anything wins.
  var USER_SELECTORS = [
    '[data-testid="user-message"]',
    '[data-testid="human-message"]',
    '.font-user-message'
  ];
  var CLAUDE_SELECTORS = [
    '[data-testid="assistant-message"]',
    '.font-claude-response',
    '.font-claude-message',
    '[data-testid="claude-message"]'
  ];
  // Where the conversation lives (limits the search so page chrome is ignored).
  var TRANSCRIPT_SELECTOR = '[data-testid="transcript-list"]';
  // Shown while the page is still fetching the conversation.
  var LOADING_SELECTOR = '[data-page-loading], [data-testid="chat-message-skeleton"]';
  // Claude's own error screens.
  var ERROR_SELECTOR = [
    '[data-testid="share-too-large"]',
    '[data-testid="share-access-denied"]',
    '[data-testid="share-access-pending"]',
    '[data-testid="share-request-status"]',
    '[data-testid="bootstrap-connection-error"]',
    '#js-cannot-start',
    '#boot-recovery'
  ].join(', ');
  var ERROR_TEXT = /something went wrong|conversation not found|couldn.t be loaded|too large to open|can.t reach claude|temporarily unavailable|you.re offline|software is out of date|couldn.t finish loading|error while loading the conversation/i;
  var EXPAND_LABELS = ['show more', 'read more', 'see more', 'expand', 'show full message'];

  var GAP = '\u0002'; // marks a spot where the page may have skipped text

  var api = { version: VERSION, cancel: false };
  window.__cc = api;

  // ------------------------------------------------------------------ basics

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

  function firstLine(t) {
    return cleanText(t).split('\n')[0].trim();
  }

  function isShown(el) {
    return !!el && el.getClientRects().length > 0 && cleanText(el.innerText).length > 0;
  }

  function isClaudeSite() {
    return /(^|\.)claude\.ai$/i.test(location.hostname);
  }

  // ------------------------------------------------------------------ messages

  function pickSelector(list, scope) {
    for (var i = 0; i < list.length; i++) {
      if (scope.querySelector(list[i])) return list[i];
    }
    return null;
  }

  function messageScope() {
    return document.querySelector(TRANSCRIPT_SELECTOR) || document;
  }

  // All message elements currently on the page, in page order.
  function getTurnEls() {
    var scope = messageScope();
    var user = pickSelector(USER_SELECTORS, scope);
    var claude = pickSelector(CLAUDE_SELECTORS, scope);
    var sel = [user, claude].filter(Boolean).join(',');
    if (!sel) return [];
    var out = [];
    var last = null;
    var els = scope.querySelectorAll(sel); // document order
    for (var i = 0; i < els.length; i++) {
      var el = els[i];
      if (last && last.contains(el)) continue; // nested match inside a kept one
      last = el;
      out.push({ el: el, role: claude && el.matches(claude) ? 'A' : 'U' });
    }
    return out;
  }

  function countTurns() {
    return getTurnEls().length;
  }

  // Files attached to a user message sit next to it, not inside it.
  function attachmentCount(el) {
    var best = null;
    var node = el.parentElement;
    for (var depth = 0; node && depth < 6; depth++, node = node.parentElement) {
      if (node.querySelectorAll(USER_SELECTORS[0]).length > 1) break;
      if (node.querySelector(CLAUDE_SELECTORS[0])) break;
      best = node;
    }
    return best ? best.querySelectorAll('[data-testid="file-thumbnail"]').length : 0;
  }

  /*
   * Reads the text of message elements as a reader sees it. It only reads the
   * page (changing it, even briefly, makes the browser re-lay-out very long
   * chats, which is slow), then tidies the copy:
   *  - screen-reader-only headings ("Claude responded: ...") are cut out,
   *  - tool badges become one "[Searched the web]" line,
   *  - maths becomes its TeX source (the only case that touches the page).
   */
  var textCache = new WeakMap();

  function removeOnce(text, part) {
    var i = text.indexOf(part);
    if (i < 0) return text;
    var end = i + part.length;
    if (text.charAt(end) === '\n') end++;
    return text.slice(0, i) + text.slice(end);
  }

  function bracketLines(text, labels) {
    var lines = text.split('\n');
    var from = 0;
    for (var i = 0; i < labels.length; i++) {
      for (var j = from; j < lines.length; j++) {
        if (lines[j].trim() === labels[i]) {
          lines[j] = '[' + labels[i] + ']';
          from = j + 1;
          break;
        }
      }
    }
    return lines.join('\n');
  }

  // Reads one element with its maths swapped for TeX, then puts the page back.
  function innerTextWithMath(el) {
    var undo = [];
    try {
      var list = el.querySelectorAll('.katex');
      for (var j = 0; j < list.length; j++) {
        var tex = list[j].querySelector('annotation[encoding="application/x-tex"]');
        if (!tex) continue;
        var display = !!list[j].closest('.katex-display');
        var s = document.createElement(display ? 'div' : 'span');
        s.textContent = display ? '$$' + tex.textContent + '$$' : '$' + tex.textContent + '$';
        list[j].parentNode.insertBefore(s, list[j]);
        undo.push({ added: s });
        undo.push({ node: list[j], style: list[j].getAttribute('style') });
        list[j].style.setProperty('display', 'none', 'important');
      }
      return el.innerText;
    } finally {
      for (var k = undo.length - 1; k >= 0; k--) {
        var u = undo[k];
        if (u.added) {
          if (u.added.parentNode) u.added.parentNode.removeChild(u.added);
        } else if (u.style === null) {
          u.node.removeAttribute('style');
        } else {
          u.node.setAttribute('style', u.style);
        }
      }
    }
  }

  function readText(turn) {
    var el = turn.el;
    var size = (el.textContent || '').length;
    var cached = textCache.get(el);
    if (cached && cached.size === size) return cached.text;

    var text = el.querySelector('.katex') ? innerTextWithMath(el) : el.innerText;
    text = String(text || '').replace(/\r\n?/g, '\n');
    var sr = el.querySelectorAll('.sr-only');
    for (var i = 0; i < sr.length; i++) {
      var hidden = String(sr[i].innerText || '').replace(/\r\n?/g, '\n').trim();
      if (hidden) text = removeOnce(text, hidden);
    }
    var pills = el.querySelectorAll('[data-testid="tool-status-pill"]');
    if (pills.length) {
      var labels = [];
      for (var p = 0; p < pills.length; p++) {
        var label = firstLine(pills[p].innerText);
        if (label) labels.push(label);
      }
      text = bracketLines(text, labels);
    }
    text = cleanText(text).replace(/\n+(show less|show more)$/i, '');
    if (turn.role === 'U') {
      var files = attachmentCount(el);
      if (files) text = '[' + files + ' attached file' + (files > 1 ? 's' : '') + ', not included in shared links]\n\n' + text;
    }
    textCache.set(el, { size: size, text: text });
    return text;
  }

  function readTexts(turns) {
    return turns.map(readText);
  }

  // ------------------------------------------------------------------ page state

  function isLoading() {
    var marker = document.querySelector(LOADING_SELECTOR);
    if (marker && marker.getClientRects().length > 0) return true;
    if (countTurns() > 0) return false;
    var text = document.body ? cleanText(document.body.innerText) : '';
    return text.length < 60 && /loading/i.test(text);
  }

  function errorText() {
    if (countTurns() > 0) return '';
    var els = document.querySelectorAll(ERROR_SELECTOR);
    for (var i = 0; i < els.length; i++) {
      if (isShown(els[i])) return cleanText(els[i].innerText).slice(0, 200);
    }
    if (!isClaudeSite()) return '';
    var text = document.body ? cleanText(document.body.innerText) : '';
    if (text.length < 600) {
      var m = ERROR_TEXT.exec(text);
      if (m) return text.replace(/\s+/g, ' ').slice(0, 200);
    }
    return '';
  }

  function isChallenge() {
    if (countTurns() > 0) return false;
    if (window._cf_chl_opt) return true;
    if (document.querySelector('#challenge-form, #challenge-error-text, #challenge-stage, #cf-challenge-running')) return true;
    var title = document.title || '';
    if (/just a moment|attention required|un instant|einen moment|un momento|um momento|een moment|chwileczk|подождите/i.test(title)) return true;
    var body = document.body ? String(document.body.innerText || '').slice(0, 2000) : '';
    return /security verification|verify(ing)? you are (a )?human|checking your browser|checking if the site connection is secure/i.test(body);
  }

  function pageTitle() {
    var t = '';
    var header = document.querySelector('[data-testid="chat-header"]');
    if (header) t = firstLine(header.innerText);
    if (!t && isClaudeSite()) {
      // The chat name is kept in a hidden span outside the conversation.
      var spans = document.querySelectorAll('span[hidden]');
      for (var i = 0; i < spans.length && !t; i++) {
        var s = cleanText(spans[i].textContent);
        if (s && s.length <= 200 && !spans[i].closest(TRANSCRIPT_SELECTOR)) t = s;
      }
    }
    if (!t) t = cleanText(document.title).replace(/\s*[-|–—\\]\s*Claude\s*$/i, '');
    if (!t || /^claude$/i.test(t)) {
      var hs = document.querySelectorAll('h1');
      for (var j = 0; j < hs.length; j++) {
        if (hs[j].classList.contains('sr-only')) continue;
        var h = firstLine(hs[j].innerText);
        if (h && !/^claude$/i.test(h)) { t = h; break; }
      }
    }
    return t || 'Claude chat';
  }

  // Cheap status check, polled by the app while the page loads.
  api.probe = function () {
    var turns = getTurnEls();
    var chars = 0;
    for (var i = 0; i < turns.length; i++) chars += (turns[i].el.textContent || '').length;
    var visible = document.body ? cleanText(document.body.innerText) : '';
    return {
      href: String(location.href),
      host: location.hostname,
      path: location.pathname,
      title: document.title || '',
      ready: document.readyState,
      challenge: isChallenge(),
      loading: isLoading(),
      error: errorText(),
      turns: turns.length,
      turnChars: chars,
      visibleLen: visible.length,
      snippet: visible.replace(/\s+/g, ' ').slice(0, 120),
      snapshot: snapshotState()
    };
  };

  // The copy of the page's own chat data kept by hook.js, if any.
  function snapshotState() {
    var s = window.__ccSnapshot;
    if (!s) return { state: window.__ccHook ? 'waiting' : 'none', status: 0, bytes: 0 };
    return { state: s.state, status: s.status || 0, bytes: s.bytes || 0 };
  }

  // ------------------------------------------------------------------ scrolling

  function isDocScroller(el) {
    return el === document.scrollingElement || el === document.documentElement || el === document.body;
  }

  // The element that actually scrolls the content: the window on Claude share
  // pages, an inner panel on some other pages.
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

  function viewHeight(scroller) {
    return isDocScroller(scroller) ? window.innerHeight : scroller.clientHeight;
  }

  function setScroll(el, y) {
    try {
      el.scrollTo({ top: y, behavior: 'instant' });
    } catch (e) {
      el.scrollTop = y;
    }
  }

  function nearView(el, h) {
    var r = el.getBoundingClientRect();
    return r.bottom > -h && r.top < 2 * h;
  }

  // Clicks "Show more" style buttons so collapsed messages are copied in full.
  var clicked = new WeakSet();
  function expandCollapsed() {
    var n = 0;
    var buttons = document.querySelectorAll('button, [role="button"]');
    for (var i = 0; i < buttons.length; i++) {
      var b = buttons[i];
      if (clicked.has(b) || b.tagName === 'A' || b.closest('a[href]')) continue;
      var label = String(b.textContent || '').trim().toLowerCase();
      if (EXPAND_LABELS.indexOf(label) !== -1) {
        clicked.add(b);
        try { b.click(); n++; } catch (e) { /* ignore */ }
      }
    }
    return n;
  }

  // ------------------------------------------------------------------ collecting

  // Message records, in page order, keyed by their element.
  function TurnLog() {
    this.recs = [];
    this.byEl = new Map();
  }

  TurnLog.prototype.absorb = function (turns, texts) {
    var at = -1;
    for (var i = 0; i < turns.length; i++) {
      var t = turns[i];
      var r = this.byEl.get(t.el);
      if (r) {
        r.role = t.role;
        if (texts && texts[i] != null) r.text = texts[i];
        at = this.recs[at + 1] === r ? at + 1 : this.recs.indexOf(r);
      } else {
        r = { el: t.el, role: t.role, text: texts ? texts[i] : null };
        this.recs.splice(at + 1, 0, r);
        this.byEl.set(t.el, r);
        at++;
      }
    }
  };

  TurnLog.prototype.lost = function () {
    return this.recs.filter(function (r) { return !r.el.isConnected; });
  };

  // Generic pages: merge line snapshots by their longest overlap.
  function sameRun(a, ai, b, bi, len) {
    for (var k = 0; k < len; k++) {
      if (a[ai + k] !== b[bi + k]) return false;
    }
    return true;
  }

  function mergeLines(acc, snap, state) {
    var n = acc.length;
    var m = snap.length;
    if (!m) return acc;
    if (!n) return snap.slice();
    if (m >= n && sameRun(snap, 0, acc, 0, n)) return snap.slice();
    var p, q, len;
    for (p = 0; p < n; p++) {
      if (acc[p] !== snap[0]) continue;
      len = Math.min(n - p, m);
      if (sameRun(acc, p, snap, 0, len)) return n - p >= m ? acc : acc.concat(snap.slice(n - p));
    }
    for (q = 1; q < m; q++) {
      if (snap[q] !== acc[0]) continue;
      len = Math.min(m - q, n);
      if (sameRun(snap, q, acc, 0, len)) return m - q >= n ? snap.slice() : snap.slice(0, q).concat(acc);
    }
    state.gaps++;
    return acc.concat([GAP], snap);
  }

  function contentRoot(scroller) {
    var main = document.querySelector('main, [role="main"]');
    if (main && cleanText(main.innerText).length > 50) return main;
    if (scroller && !isDocScroller(scroller)) return scroller;
    return document.body;
  }

  function getLines(root) {
    var t = cleanText(root ? root.innerText : '');
    return t ? t.split('\n') : [];
  }

  // ------------------------------------------------------------------ output

  var PART_CHARS = 2000000; // about 2 MB of text per file

  function pad2(n) {
    return (n < 10 ? '0' : '') + n;
  }

  function stamp(iso) {
    if (!iso) return '';
    var d = new Date(iso);
    if (isNaN(d.getTime())) return '';
    return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' ' +
      pad2(d.getHours()) + ':' + pad2(d.getMinutes());
  }

  /*
   * Writes messages out as one or more text files ("parts"), never splitting a
   * message. blockAt(i) returns { text, num, date } for entry i (num 0 = a gap
   * marker). sink(index, total, title, text) receives each part.
   */
  function emitMessages(n, blockAt, meta, count, gaps, sink, partChars) {
    var lens = new Array(n);
    var i;
    for (i = 0; i < n; i++) lens[i] = blockAt(i).text.length + 1;
    var ranges = [];
    var from = 0;
    var size = 0;
    for (i = 0; i < n; i++) {
      if (size > 0 && size + lens[i] > partChars) {
        ranges.push([from, i]);
        from = i;
        size = 0;
      }
      size += lens[i];
    }
    if (n > 0 || !ranges.length) ranges.push([from, n]);
    for (var p = 0; p < ranges.length; p++) {
      var a = ranges[p][0];
      var b = ranges[p][1];
      var head = [meta.title, 'Source: ' + meta.url, 'Copied: ' + meta.when];
      if (ranges.length > 1) {
        var firstNum = 0, lastNum = 0, firstDate = '', lastDate = '';
        for (i = a; i < b; i++) {
          var blk = blockAt(i);
          if (!blk.num) continue;
          if (!firstNum) { firstNum = blk.num; firstDate = blk.date; }
          lastNum = blk.num;
          lastDate = blk.date;
        }
        head.push('Part ' + (p + 1) + ' of ' + ranges.length + ': messages ' + firstNum + '–' + lastNum + ' of ' + count +
          (firstDate ? ' (' + firstDate.slice(0, 10) + ' to ' + lastDate.slice(0, 10) + ')' : ''));
      } else {
        head.push('Messages: ' + count);
      }
      if (gaps && p === 0) head.push('Note: ' + gaps + ' place(s) below are marked [...] where the page may have skipped text.');
      var body = [];
      for (i = a; i < b; i++) body.push(blockAt(i).text);
      sink(p, ranges.length, meta.title, head.join('\n') + '\n\n' + body.join('\n').replace(/\n{3,}/g, '\n\n').trim() + '\n');
    }
    return ranges.length;
  }

  function messageBlock(num, role, text, date) {
    return {
      num: num,
      date: date || '',
      text: '======== ' + num + '. ' + (role === 'A' ? 'CLAUDE' : 'USER') + (date ? ' · ' + date : '') +
        ' ========\n\n' + text + '\n'
    };
  }

  function emitPage(mode, items, gaps, meta, sink, partChars) {
    if (mode === 'turns') {
      var blocks = [];
      var num = 0;
      for (var i = 0; i < items.length; i++) {
        if (items[i] === GAP) blocks.push({ num: 0, date: '', text: '[...]\n' });
        else blocks.push(messageBlock(++num, items[i].role, items[i].text, ''));
      }
      var parts = emitMessages(blocks.length, function (k) { return blocks[k]; }, meta, num, gaps, sink, partChars);
      return { count: num, parts: parts };
    }
    // Plain pages: the visible text, split between lines if it is very long.
    var lines = items.map(function (l) { return l === GAP ? '\n[...]\n' : l; });
    var chunks = [];
    var from = 0, size = 0;
    for (var j = 0; j < lines.length; j++) {
      if (size > 0 && size + lines[j].length + 1 > partChars) {
        chunks.push(lines.slice(from, j));
        from = j;
        size = 0;
      }
      size += lines[j].length + 1;
    }
    chunks.push(lines.slice(from));
    for (var c = 0; c < chunks.length; c++) {
      var head = [meta.title, 'Source: ' + meta.url, 'Copied: ' + meta.when];
      if (chunks.length > 1) head.push('Part ' + (c + 1) + ' of ' + chunks.length);
      if (gaps && c === 0) head.push('Note: ' + gaps + ' place(s) below are marked [...] where the page may have skipped text.');
      sink(c, chunks.length, meta.title, (head.join('\n') + '\n\n' + chunks[c].join('\n')).replace(/\n{3,}/g, '\n\n').trim() + '\n');
    }
    return { count: lines.filter(function (l) { return l.trim(); }).length, parts: chunks.length };
  }

  // Collects parts in memory when no sink is given (used by tests).
  function collector() {
    var parts = [];
    var sink = function (index, total, title, text) { parts[index] = text; };
    sink.parts = parts;
    return sink;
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

  function metaNow(title) {
    return { title: title || pageTitle(), url: String(location.href).split('#')[0], when: new Date().toLocaleString() };
  }

  function finishResult(token, meta, mode, source, out, gaps, virtualised, sink) {
    var r = {
      token: token,
      title: meta.title,
      url: meta.url,
      mode: mode,
      source: source,
      count: out.count,
      parts: out.parts,
      gaps: gaps,
      virtualised: virtualised
    };
    if (sink.parts) r.text = sink.parts.join('\n');
    return r;
  }

  // ------------------------------------------------------------------ route 1: the page's own chat data

  function toolLine(b) {
    var label = b.message || (b.name ? 'Used ' + b.name : 'Used a tool');
    var input = b.input || {};
    var detail = input.query || input.url || input.file_path || input.path || input.pattern || input.description || '';
    detail = String(detail).replace(/\s+/g, ' ').trim();
    if (detail.length > 160) detail = detail.slice(0, 157) + '...';
    return '[' + label + (detail ? ': ' + detail : '') + ']';
  }

  function dataMessageText(m) {
    var out = [];
    var images = 0;
    var content = m.content || [];
    for (var i = 0; i < content.length; i++) {
      var b = content[i];
      if (b.type === 'text') {
        if (b.text && b.text.trim()) out.push(b.text.trim());
      } else if (b.type === 'tool_use') {
        out.push(toolLine(b));
      } else if (b.type === 'image') {
        images++;
      }
      // Tool results and hidden reasoning are not shown on the page, so they are left out.
    }
    if (!out.length && !images && m.text && String(m.text).trim()) out.push(String(m.text).trim());
    var notes = [];
    var names = (m.attachments || []).concat(m.files || []).map(function (f) {
      return f && (f.file_name || f.name);
    }).filter(Boolean);
    var files = Math.max(m.file_count || 0, names.length);
    if (images) notes.push('[' + images + ' image' + (images > 1 ? 's' : '') + ', not included in shared links]');
    if (files) {
      notes.push('[' + files + ' attached file' + (files > 1 ? 's' : '') +
        (names.length ? ': ' + names.join(', ') : '') + ', not included in shared links]');
    }
    var text = notes.concat(out).join('\n\n');
    return text || '(no text)';
  }

  api.runData = async function (opts, sink) {
    opts = opts || {};
    var token = opts.token || 0;
    sink = sink || collector();
    var s = window.__ccSnapshot;
    if (!s || s.state !== 'done' || !s.text) throw new Error('The chat data is not available.');
    report(token, { pct: 0, items: 0, mode: 'data', phase: 'reading' });
    await sleep(0);
    var data = JSON.parse(s.text);
    s.text = null; // free the raw copy
    var msgs = data.chat_messages || [];
    if (!msgs.length) throw new Error('The chat data has no messages.');
    msgs = msgs.slice().sort(function (a, b) { return (a.index || 0) - (b.index || 0); });
    var meta = metaNow(cleanText(data.snapshot_name || ''));
    var cache = {};
    var blockAt = function (i) {
      if (cache.i === i) return cache.b;
      var m = msgs[i];
      cache.i = i;
      cache.b = messageBlock(i + 1, m.sender === 'assistant' ? 'A' : 'U', dataMessageText(m), stamp(m.created_at));
      return cache.b;
    };
    var partChars = opts.partChars || PART_CHARS;
    var written = 0;
    var parts = emitMessages(msgs.length, blockAt, meta, msgs.length, 0, function (index, total, title, text) {
      sink(index, total, title, text);
      written++;
      report(token, { pct: Math.round((written / total) * 100), items: msgs.length, mode: 'data', phase: 'writing', part: written, parts: total });
    }, partChars);
    return finishResult(token, meta, 'turns', 'data', { count: msgs.length, parts: parts }, 0, false, sink);
  };

  // ------------------------------------------------------------------ route 2: scroll the page

  api.run = async function (opts, sink) {
    opts = opts || {};
    sink = sink || collector();
    var token = opts.token || 0;
    var stepDelay = opts.stepDelay || 200;
    var fastScreens = opts.fastScreens || 2.5;
    var maxSteps = opts.maxSteps || 20000;
    var waitForTurnsMs = opts.waitForTurnsMs || 0;
    api.cancel = false;

    // A chat page may still be adding its first messages: give it a moment.
    var waited = 0;
    while (countTurns() === 0 && waited < waitForTurnsMs) {
      if (api.cancel) throw new Error('Stopped');
      await sleep(250);
      waited += 250;
    }

    var mode = countTurns() > 0 ? 'turns' : 'text';
    var log = new TurnLog();
    var lines = [];
    var state = { gaps: 0 };
    var scroller = findScroller();
    var virtualised = false;

    setScroll(scroller, 0);
    await sleep(500);
    if (expandCollapsed()) await sleep(400);

    var bottomChecks = 0;
    var noMove = 0;
    for (var step = 0; step < maxSteps; step++) {
      if (api.cancel) throw new Error('Stopped');
      if (expandCollapsed()) await sleep(250);

      var h = viewHeight(scroller);
      if (mode === 'text' && countTurns() > 0) {
        // Messages appeared after all: start over, message by message.
        mode = 'turns';
        lines = [];
        state.gaps = 0;
        scroller = findScroller();
        setScroll(scroller, 0);
        await sleep(300);
        continue;
      }

      if (mode === 'turns') {
        var turns = getTurnEls();
        var near = turns.filter(function (t) { return nearView(t.el, h); });
        var nearTexts = readTexts(near);
        var textOf = new Map();
        for (var i = 0; i < near.length; i++) textOf.set(near[i].el, nearTexts[i]);
        log.absorb(turns, turns.map(function (t) { return textOf.has(t.el) ? textOf.get(t.el) : null; }));
        if (!virtualised && log.lost().length) virtualised = true;
      } else {
        lines = mergeLines(lines, getLines(contentRoot(scroller)), state);
      }

      var max = Math.max(0, scroller.scrollHeight - scroller.clientHeight);
      var pos = scroller.scrollTop;
      report(token, {
        pct: max > 0 ? Math.min(100, Math.round((pos / max) * 100)) : 100,
        items: mode === 'turns' ? log.recs.length : lines.length,
        mode: mode
      });

      if (pos >= max - 4) {
        // At the bottom: wait in case the page is still adding messages.
        bottomChecks++;
        if (bottomChecks >= 4) break;
        await sleep(800);
        continue;
      }
      bottomChecks = 0;

      // Pages that keep everything loaded can be scrolled in bigger jumps.
      var jump = mode === 'turns' && !virtualised ? h * fastScreens : h * 0.75;
      setScroll(scroller, pos + Math.max(200, Math.floor(jump)));
      await sleep(stepDelay);

      if (scroller.scrollTop <= pos + 1) {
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

    var items;
    if (mode === 'turns') {
      var finalTurns = getTurnEls();
      var finalTexts = readTexts(finalTurns);
      log.absorb(finalTurns, finalTexts);
      var lost = log.lost();
      var finalSet = new Set(finalTexts);
      var unexplained = lost.filter(function (r) { return r.text !== null && !finalSet.has(r.text); });
      if (!unexplained.length) {
        // Everything is still on the page: use the final, complete version.
        items = finalTurns.map(function (t, k) { return { role: t.role, text: finalTexts[k] }; })
          .filter(function (it) { return it.text; });
        virtualised = false;
      } else {
        items = [];
        for (var r = 0; r < log.recs.length; r++) {
          var rec = log.recs[r];
          if (rec.text) items.push({ role: rec.role, text: rec.text });
          else if (!rec.el.isConnected) { state.gaps++; items.push(GAP); }
        }
      }
    } else {
      var finalLines = getLines(contentRoot(scroller));
      lines = mergeLines(lines, finalLines, state);
      var inFinal = new Set(finalLines);
      var missing = lines.filter(function (l) { return l !== GAP && !inFinal.has(l); }).length;
      if (missing <= Math.max(2, lines.length * 0.02)) {
        items = finalLines;
        state.gaps = 0;
      } else {
        items = lines;
        virtualised = true;
      }
    }

    var meta = metaNow('');
    var out = emitPage(mode, items, state.gaps, meta, sink, opts.partChars || PART_CHARS);
    return finishResult(token, meta, mode, 'page', out, state.gaps, virtualised, sink);
  };

  // Entry point used by the app: runs one route and reports back through the bridge.
  api.start = function (opts) {
    opts = opts || {};
    var token = opts.token || 0;
    var b = bridge();
    var sink = b && typeof b.part === 'function' ? function (index, total, title, text) {
      if (!b.part(token, index, total, title, text)) throw new Error('Saving file ' + (index + 1) + ' of ' + total + ' failed.');
    } : null;
    var route = opts.route === 'data' ? api.runData : api.run;
    route(opts, sink).then(function (r) {
      if (b) b.done(JSON.stringify(r));
    }, function (e) {
      if (b) {
        b.fail(JSON.stringify({ token: token, route: opts.route || 'page', message: String((e && e.message) || e) }));
      }
    });
    return true;
  };
})();
