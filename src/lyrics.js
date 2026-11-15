// Synced lyrics panel for the YouTube Music page.
//
// LRCLIB (https://lrclib.net) is a free, keyless lyrics database that returns LRC
// timestamps. The panel lives in a shadow root so YouTube Music's stylesheet can't
// leak into it (or out of it), and it reads the playing <video> directly for sync.
//
// Loaded right after inject.js, so `window.__pearLite` already exists.
(() => {
  if (window.__pearLiteLyrics || location.hostname !== 'music.youtube.com') return;

  const CFG = window.__pearLiteCfg || window.__PEAR_LITE_CFG__ || {};
  const API = 'https://lrclib.net/api';
  const post = (msg) => {
    try { window.ipc.postMessage(JSON.stringify(msg)); } catch (_) {}
  };

  // ------------------------------------------------------------------ state
  let visible = false;
  let host = null;
  let root = null;
  let panel = null;
  let body = null;
  let statusEl = null;
  let offsetEl = null;
  let offset = 0;              // seconds, user sync tweak
  let lines = [];              // [{ t, text, el }]
  let active = -1;
  let current = null;          // { key, title, artist, album }
  let loadedKey = '';          // track+duration whose fetch completed
  let pendingKey = '';         // fetch currently in flight
  let loading = false;
  let userScrollUntil = 0;
  let timer = 0;
  let token = 0;               // invalidates stale fetches
  const cache = new Map();     // query key -> LRCLIB record

  const video = () => document.querySelector('video');
  const dur = () => {
    const v = video();
    return v && Number.isFinite(v.duration) ? Math.round(v.duration) : 0;
  };
  const clamp01 = (n) => Math.min(1, Math.max(0, n));

  // --------------------------------------------------------------- matching
  // Streaming titles carry a lot of noise ("(Official Video)", "[Remastered 2011]",
  // " - Lyric Video"). Strip only well-known decorations, never arbitrary parentheses.
  function cleanTitle(s) {
    return (s || '')
      .replace(/\s*[\(\[](?:official\s*(?:music\s*)?(?:video|audio)|lyrics?|audio|video|visuali[sz]er|hd|hq|explicit|remaster(?:ed)?(?:\s*\d{4})?|mono|stereo)[^)\]]*[\)\]]/gi, '')
      .replace(/\s*[\(\[](?:feat|ft)\.?[^)\]]*[\)\]]/gi, '')
      .replace(/\s*-\s*(?:official\s*(?:music\s*)?(?:video|audio)|lyrics?|audio|video|visuali[sz]er|remaster(?:ed)?(?:\s*\d{4})?)\s*$/gi, '')
      .replace(/\s{2,}/g, ' ')
      .trim();
  }

  function cleanAlbum(s) {
    return (s || '').replace(/\s*-\s*(?:single|ep)\s*$/i, '').trim();
  }

  function firstArtist(s) {
    return (s || '').split(/\s*(?:,|feat\.?|ft\.?)\s*/i)[0].trim();
  }

  const norm = (s) => (s || '').toLowerCase().replace(/[^a-z0-9]+/g, ' ').trim();

  // ------------------------------------------------------------- networking
  async function getJson(url) {
    const ctrl = new AbortController();
    const t = setTimeout(() => ctrl.abort(), 9000);
    try {
      const r = await fetch(url, { signal: ctrl.signal, credentials: 'omit' });
      if (r.status === 404) return null;
      if (!r.ok) throw new Error('HTTP ' + r.status);
      return await r.json();
    } finally {
      clearTimeout(t);
    }
  }

  function queryUrls(q) {
    const enc = encodeURIComponent;
    const get = [`${API}/get?track_name=${enc(q.title)}`];
    if (q.artist) get[0] += `&artist_name=${enc(q.artist)}`;
    if (q.album) get[0] += `&album_name=${enc(q.album)}`;
    if (q.duration) get[0] += `&duration=${q.duration}`;
    const search = [];
    if (q.title) {
      search.push(`${API}/search?track_name=${enc(q.title)}${q.artist ? `&artist_name=${enc(q.artist)}` : ''}`);
      if (q.artist) search.push(`${API}/search?q=${enc(q.artist + ' ' + q.title)}`);
    }
    return { get: get[0], search };
  }

  function best(candidates, q) {
    if (!Array.isArray(candidates) || !candidates.length) return null;
    let top = null;
    let topScore = -1;
    for (const c of candidates) {
      if (!c || (!c.syncedLyrics && !c.plainLyrics && !c.instrumental)) continue;
      let score = 0;
      if (c.syncedLyrics) score += 6;
      if (c.plainLyrics) score += 1;
      if (q.duration && c.duration) score += Math.max(0, 4 - Math.abs(c.duration - q.duration) / 2);
      if (norm(c.trackName) === norm(q.title)) score += 3;
      if (q.artist && norm(c.artistName) && norm(q.artist).includes(norm(c.artistName).split(' ')[0])) score += 1;
      if (c.instrumental) score += 1;
      if (score > topScore) { topScore = score; top = c; }
    }
    return top;
  }

  async function lookup(q) {
    // Duet / collaboration metadata ("A, B", "A feat. B") rarely matches LRCLIB
    // exactly, so try the full credit first and then the lead artist alone.
    const artists = q.artists && q.artists.length ? q.artists : [''];
    for (const artist of artists) {
      const urls = queryUrls({ ...q, artist });
      try {
        const one = await getJson(urls.get);
        if (one && (one.syncedLyrics || one.plainLyrics || one.instrumental)) return one;
      } catch (_) { /* fall through to search */ }
      for (const url of urls.search) {
        try {
          const found = best(await getJson(url), { ...q, artist });
          if (found) return found;
        } catch (_) { /* try the next query */ }
      }
    }
    return null;
  }

  // ------------------------------------------------------------------- LRC
  function parseLrc(text) {
    const out = [];
    let offsetSec = 0;
    for (const raw of String(text).split(/\r?\n/)) {
      const off = raw.match(/^\s*\[offset:\s*([+-]?\d+)\s*\]/i);
      if (off) { offsetSec = Number(off[1]) / 1000 || 0; continue; }
      const stamps = [...raw.matchAll(/\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]/g)];
      if (!stamps.length) continue;
      const label = raw.replace(/\[[^\]]*\]/g, '').trim();
      for (const m of stamps) {
        const frac = m[3] ? Number(m[3]) / 10 ** m[3].length : 0;
        out.push({ t: Number(m[1]) * 60 + Number(m[2]) + frac + offsetSec, text: label });
      }
    }
    out.sort((a, b) => a.t - b.t);
    // Two timestamps on one line are intentional; identical duplicates are not.
    return out.filter((l, i) => i === 0 || l.t - out[i - 1].t > 0.001 || l.text !== out[i - 1].text);
  }

  // ------------------------------------------------------------------- DOM
  const CSS = `
    :host { all: initial; }
    * { box-sizing: border-box; }
    .panel {
      display: flex; flex-direction: column; height: 100%; min-height: 0;
      color: #f1f1f1; font: 13px/1.45 "Segoe UI Variable Text", "Segoe UI", sans-serif;
      background: rgba(18, 18, 18, .86);
      border: 1px solid rgba(255, 255, 255, .09);
      border-radius: 14px; overflow: hidden;
      box-shadow: 0 18px 44px rgba(0, 0, 0, .5);
      backdrop-filter: blur(22px); -webkit-backdrop-filter: blur(22px);
      opacity: 0; transform: translateX(14px) scale(.985);
      transition: opacity .17s ease, transform .22s cubic-bezier(.22,.9,.28,1);
      pointer-events: none;
    }
    .panel.in { opacity: 1; transform: none; pointer-events: auto; }
    header {
      display: flex; align-items: center; gap: 8px; padding: 11px 12px 9px 16px;
      border-bottom: 1px solid rgba(255, 255, 255, .07); flex: none;
      -webkit-user-select: none; user-select: none;
    }
    .titles { flex: 1; min-width: 0; }
    .titles b { display: block; font-size: 13px; font-weight: 600; letter-spacing: .01em; }
    .titles span { display: block; color: #9a9a9a; font-size: 11px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
    .icon {
      flex: none; width: 28px; height: 28px; border: 0; border-radius: 50%; padding: 0;
      display: grid; place-items: center; color: #b9b9b9; background: transparent; cursor: pointer;
      transition: background .15s, color .15s;
    }
    .icon:hover { background: rgba(255, 255, 255, .1); color: #fff; }
    .icon:focus-visible { outline: 2px solid #fff; outline-offset: -2px; }
    .icon svg { width: 17px; height: 17px; fill: currentColor; }
    .body {
      flex: 1; min-height: 0; overflow-y: auto; overflow-x: hidden; padding: 10px 6px 18px;
      scrollbar-width: thin; scrollbar-color: rgba(255,255,255,.22) transparent;
      overscroll-behavior: contain;
    }
    .body::-webkit-scrollbar { width: 8px; }
    .body::-webkit-scrollbar-thumb { background: rgba(255,255,255,.18); border-radius: 4px; }
    .line {
      position: relative;
      padding: 7px 12px; border-radius: 8px; color: #a8a8a8; cursor: pointer;
      transition: color .18s, background .15s, transform .18s;
      transform-origin: left center;
    }
    .line:hover { background: rgba(255, 255, 255, .06); color: #e8e8e8; }
    .line.active { color: #fff; font-weight: 600; transform: scale(1.035); background: rgba(255, 255, 255, .04); }
    .line.active::before {
      content: '';
      position: absolute; left: 2px; top: 50%; transform: translateY(-50%);
      width: 3px; height: 1.05em; border-radius: 2px; background: #f03;
    }
    .line.gap { color: #666; cursor: default; }
    .line.gap:hover { background: none; }
    .plain { white-space: pre-wrap; padding: 6px 12px 20px; color: #d0d0d0; }
    .note { padding: 32px 20px; text-align: center; color: #9a9a9a; }
    .note b { display: block; color: #ddd; font-weight: 600; margin-bottom: 4px; }
    .note button {
      margin-top: 12px; padding: 6px 14px; border-radius: 16px; border: 1px solid rgba(255,255,255,.2);
      background: transparent; color: #eee; cursor: pointer; font: inherit;
    }
    .note button:hover { background: rgba(255,255,255,.08); }
    .skel { padding: 4px 12px; }
    .skel i {
      display: block; height: 10px; margin: 13px 0; border-radius: 5px;
      background: linear-gradient(90deg, rgba(255,255,255,.06), rgba(255,255,255,.13), rgba(255,255,255,.06));
      background-size: 220% 100%; animation: shimmer 1.25s linear infinite;
    }
    @keyframes shimmer { from { background-position: 140% 0; } to { background-position: -40% 0; } }
    footer {
      flex: none; display: flex; align-items: center; gap: 8px;
      padding: 6px 12px 8px 16px; border-top: 1px solid rgba(255,255,255,.07);
      color: #8c8c8c; font-size: 10.5px; -webkit-user-select: none; user-select: none;
    }
    footer .grow { flex: 1; }
    footer a { color: #8c8c8c; text-decoration: none; }
    footer a:hover { color: #ddd; }
    .sync { display: flex; align-items: center; gap: 2px; }
    .sync button {
      width: 20px; height: 20px; border: 0; border-radius: 50%; padding: 0;
      color: #9a9a9a; background: transparent; cursor: pointer; font: 13px/1 "Segoe UI", sans-serif;
    }
    .sync button:hover { background: rgba(255,255,255,.1); color: #fff; }
    .sync span { min-width: 34px; text-align: center; font-variant-numeric: tabular-nums; }
    @media (max-width: 820px) {
      .panel { border-radius: 12px; }
    }
  `;

  const ICON_CLOSE = 'M18.3 5.71 12 12l6.3 6.29-1.41 1.42L10.59 13.4 4.3 19.7 2.89 18.29 9.17 12 2.89 5.71 4.3 4.29l6.29 6.3 6.3-6.3z';
  const ICON_REFRESH = 'M17.65 6.35A7.96 7.96 0 0 0 12 4a8 8 0 1 0 7.73 10h-2.08A6 6 0 1 1 12 6c1.66 0 3.14.69 4.22 1.78L13 11h7V4z';

  // YouTube enforces Trusted Types on innerHTML, so the panel is assembled with DOM
  // APIs. Nothing below assigns HTML strings.
  function el(tag, cls, text) {
    const node = document.createElement(tag);
    if (cls) node.className = cls;
    if (text != null) node.textContent = text;
    return node;
  }

  function svgIcon(d) {
    const ns = 'http://www.w3.org/2000/svg';
    const svg = document.createElementNS(ns, 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    const path = document.createElementNS(ns, 'path');
    path.setAttribute('d', d);
    svg.appendChild(path);
    return svg;
  }

  function iconButton(id, title, aria, d) {
    const b = el('button', 'icon');
    b.id = id;
    b.title = title;
    b.setAttribute('aria-label', aria);
    b.appendChild(svgIcon(d));
    return b;
  }

  function build() {
    if (host) return true;
    if (!document.documentElement) return false;
    host = document.createElement('div');
    host.id = 'pear-lyrics-host';
    host.style.cssText = [
      'position:fixed', 'top:64px', 'right:12px', 'bottom:96px', 'width:340px',
      'max-width:calc(100vw - 24px)', 'z-index:2147483000', 'display:none',
      'color-scheme:dark',
    ].join(';');
    root = host.attachShadow({ mode: 'open' });

    const style = el('style');
    style.textContent = CSS;

    panel = el('div', 'panel');
    panel.setAttribute('role', 'complementary');
    panel.setAttribute('aria-label', 'Lyrics');

    const header = el('header');
    const titles = el('div', 'titles');
    titles.appendChild(el('b', null, 'Lyrics'));
    statusEl = el('span', null, 'Syncs with the song');
    statusEl.id = 'sub';
    titles.appendChild(statusEl);
    const refresh = iconButton('refresh', 'Reload lyrics', 'Reload lyrics', ICON_REFRESH);
    const close = iconButton('close', 'Hide lyrics (Ctrl+Alt+L)', 'Hide lyrics', ICON_CLOSE);
    header.append(titles, refresh, close);

    body = el('div', 'body');
    body.id = 'body';

    const footer = el('footer');
    const source = el('a', null, 'LRCLIB');
    source.href = 'https://lrclib.net';
    source.target = '_blank';
    source.rel = 'noreferrer';
    const sync = el('span', 'sync');
    sync.title = 'Shift lyrics if they run early or late';
    const minus = el('button', null, '\u2212');
    minus.id = 'minus';
    minus.setAttribute('aria-label', 'Lyrics 0.5 seconds earlier');
    offsetEl = el('span', null, '0.0s');
    offsetEl.id = 'off';
    const plus = el('button', null, '+');
    plus.id = 'plus';
    plus.setAttribute('aria-label', 'Lyrics 0.5 seconds later');
    sync.append(minus, offsetEl, plus);
    footer.append(source, el('span', 'grow'), sync);

    panel.append(header, body, footer);
    root.append(style, panel);
    document.documentElement.appendChild(host);

    close.onclick = () => setVisible(false);
    refresh.onclick = () => {
      for (const k of [...cache.keys()]) cache.delete(k);
      loadedKey = '';
      load(true);
    };
    minus.onclick = () => nudge(-0.5);
    plus.onclick = () => nudge(0.5);
    body.addEventListener('wheel', holdScroll, { passive: true });
    body.addEventListener('touchstart', holdScroll, { passive: true });
    return true;
  }

  function holdScroll() {
    userScrollUntil = Date.now() + 4000;
  }

  function nudge(d) {
    offset = Math.round((offset + d) * 10) / 10;
    offsetEl.textContent = (offset > 0 ? '+' : '') + offset.toFixed(1) + 's';
    clearActive();
    tick();
  }

  function setVisible(on, notify = true) {
    visible = !!on;
    if (visible) {
      if (!build()) {
        document.addEventListener('DOMContentLoaded', () => setVisible(true, false), { once: true });
        return;
      }
      host.style.display = 'block';
      requestAnimationFrame(() => panel.classList.add('in'));
      if (!lines.length) load();
      else { clearActive(); tick(); }
      startTimer();
    } else {
      if (panel) panel.classList.remove('in');
      if (host) setTimeout(() => { if (!visible) host.style.display = 'none'; }, 200);
      stopTimer();
    }
    if (notify) post({ t: 'lyrics', open: visible });
  }

  // ---------------------------------------------------------------- loading
  function setStatus(text) {
    if (statusEl) statusEl.textContent = text;
  }

  function skeleton() {
    if (!body) return;
    const wrap = el('div', 'skel');
    const widths = [92, 74, 84, 58, 88, 66, 79, 94, 61, 72];
    for (const w of widths) {
      const bar = el('i');
      bar.style.width = w + '%';
      wrap.appendChild(bar);
    }
    body.replaceChildren(wrap);
    lines = [];
    active = -1;
  }

  function message(title, hint, retry) {
    if (!body) return;
    body.replaceChildren();
    const box = document.createElement('div');
    box.className = 'note';
    const b = document.createElement('b');
    b.textContent = title;
    box.appendChild(b);
    if (hint) {
      const p = document.createElement('div');
      p.textContent = hint;
      box.appendChild(p);
    }
    if (retry) {
      const btn = document.createElement('button');
      btn.textContent = 'Try again';
      btn.onclick = () => { loadedKey = ''; load(true); };
      box.appendChild(btn);
    }
    body.appendChild(box);
    lines = [];
    active = -1;
  }

  async function load(force = false) {
    if (!visible || !body) return;
    if (!current) {
      setStatus('Syncs with the song');
      message('No song playing', 'Start a track and its lyrics will appear here.');
      return;
    }
    const d = dur();
    const key = current.key + '|' + d;
    if (!force && key === loadedKey) return;
    if (loading && pendingKey === key) return;

    const q = {
      artists: [current.artist || '', firstArtist(current.artist)]
        .filter((a, i, all) => a && all.indexOf(a) === i),
      title: cleanTitle(current.title),
      album: cleanAlbum(current.album),
      duration: d,
    };
    if (!q.title) {
      message('No song playing', 'Start a track and its lyrics will appear here.');
      return;
    }

    loading = true;
    pendingKey = key;
    const my = ++token;
    loadedKey = key;
    setStatus('Searching LRCLIB…');
    skeleton();

    const cacheKey = [q.artists.join(','), q.title, q.album, q.duration].join('|').toLowerCase();
    let data = cache.get(cacheKey);
    if (!data) {
      try { data = await lookup(q); } catch (_) { data = null; }
      if (data) {
        cache.set(cacheKey, data);
        if (cache.size > 60) cache.delete(cache.keys().next().value);
      }
    }
    if (my !== token) return; // a newer track started
    loading = false;

    if (!data) {
      setStatus('Not found');
      message('No lyrics found', 'Nothing on LRCLIB for this track.', true);
      return;
    }
    if (data.instrumental) {
      setStatus('Instrumental');
      message('Instrumental', 'This track has no lyrics.');
      return;
    }

    const synced = parseLrc(data.syncedLyrics || '');
    if (synced.length) {
      renderSynced(synced);
      setStatus('Synced · ' + (data.trackName || q.title));
    } else if (data.plainLyrics) {
      renderPlain(data.plainLyrics);
      setStatus('Not synced · ' + (data.trackName || q.title));
    } else {
      setStatus('No lyrics');
      message('No lyrics found', 'LRCLIB has no text for this track.', true);
    }
  }

  function renderSynced(parsed) {
    lines = parsed.map((l) => ({ ...l }));
    body.replaceChildren();
    for (const line of lines) {
      const lineEl = document.createElement('div');
      lineEl.className = 'line' + (line.text ? '' : ' gap');
      lineEl.textContent = line.text || '♪';
      lineEl.onclick = () => {
        const v = video();
        if (!v || !line.text) return;
        v.currentTime = Math.max(0, line.t - offset);
      };
      body.appendChild(lineEl);
      line.el = lineEl;
    }
    active = -1;
    tick();
    const v = video();
    if (v) scrollToActive(true);
  }

  function renderPlain(text) {
    body.replaceChildren();
    const plainEl = document.createElement('div');
    plainEl.className = 'plain';
    plainEl.textContent = text;
    body.appendChild(plainEl);
    lines = [];
    active = -1;
  }

  // ------------------------------------------------------------- sync/render
  function startTimer() {
    if (timer) return;
    timer = window.setInterval(tick, 180);
  }

  function stopTimer() {
    if (timer) { clearInterval(timer); timer = 0; }
  }

  function clearActive() {
    if (active >= 0 && lines[active] && lines[active].el) lines[active].el.classList.remove('active');
    active = -1;
  }

  function tick() {
    if (!visible || !lines.length) return;
    const v = video();
    if (!v) return;
    const t = v.currentTime + offset;
    let lo = 0;
    let hi = lines.length - 1;
    let idx = -1;
    while (lo <= hi) {
      const mid = (lo + hi) >> 1;
      if (lines[mid].t <= t) { idx = mid; lo = mid + 1; } else { hi = mid - 1; }
    }
    if (idx === active) return;
    if (active >= 0 && lines[active].el) lines[active].el.classList.remove('active');
    active = idx;
    if (idx >= 0 && lines[idx].el) {
      lines[idx].el.classList.add('active');
      if (Date.now() > userScrollUntil) scrollToActive(false);
    }
  }

  function scrollToActive(instant) {
    const el = active >= 0 ? lines[active]?.el : lines[0]?.el;
    if (!el || !body) return;
    const top = el.offsetTop - body.clientHeight * 0.38;
    body.scrollTo({ top: Math.max(0, top), behavior: instant ? 'auto' : 'smooth' });
  }

  // ------------------------------------------------------------------ tracks
  function onTrack(detail) {
    const title = (detail && detail.title) || '';
    if (!title) return;
    const key = [title, detail.artist || '', detail.album || ''].join('\u0000');
    if (current && current.key === key) return;
    current = { key, title, artist: detail.artist || '', album: detail.album || '' };
    loadedKey = '';
    lines = [];
    active = -1;
    if (visible) load();
    else if (statusEl) setStatus('Syncs with the song');
  }

  // Metadata can arrive before the <video> has a duration, and LRCLIB's exact
  // match wants one. Re-run once the duration settles.
  document.addEventListener('pear-lite-track', (e) => onTrack(e.detail));
  document.addEventListener('durationchange', () => {
    // A duration of 0 (before metadata) produces a weaker query; retry once it settles.
    if (loadedKey.endsWith('|0') && dur() > 0) loadedKey = '';
    if (visible && current && !loading) load();
  }, true);
  document.addEventListener('seeked', () => { if (visible) { clearActive(); tick(); } }, true);

  const api = {
    setVisible: (on) => setVisible(on),
    toggle: () => setVisible(!visible),
    reload: () => { loadedKey = ''; load(true); },
    get visible() { return visible; },
    get lines() { return lines.length; },
  };
  window.__pearLiteLyrics = api;
  if (window.__pearLite) window.__pearLite.lyrics = api;

  // Initial state comes from the host config; don't echo it back on every page load.
  if (CFG.lyricsVisible) setVisible(true, false);
  else setVisible(false, false);
})();
