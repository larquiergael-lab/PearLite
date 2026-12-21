// Injected at document start into the top frame. `__PEAR_LITE_CFG__` is prepended by the host.
(() => {
  const CFG = window.__PEAR_LITE_CFG__ || {};
  delete window.__PEAR_LITE_CFG__;
  const SITE = { 'music.youtube.com': 'music', 'www.youtube.com': 'youtube' }[location.hostname];
  if (window.__pearLite || !SITE) return;

  const post = (msg) => {
    try { window.ipc.postMessage(JSON.stringify(msg)); } catch (_) {}
  };

  // YouTube Music asks "Leave site?" when the page changes while music plays. The prompt froze the
  // player whenever the phone sent another song. This listener runs first and hides the event.
  window.addEventListener('beforeunload', (e) => e.stopImmediatePropagation(), true);

  // ------------------------------------------------- resume a song from the phone
  // The host opens a song from the phone with #pearlite=<seconds>,<1 to play or 0 to pause>.
  const resume = () => {
    const m = /^#pearlite=([\d.]+),([01])$/.exec(location.hash);
    if (!m) return;
    const r = { t: Number(m[1]), play: m[2] === '1' };
    history.replaceState(history.state, '', location.pathname + location.search);
    let tries = 0;
    const go = () => {
      const v = document.querySelector('video');
      if (v && v.readyState >= 1) {
        if (r.t > 1 && (!isFinite(v.duration) || r.t < v.duration - 2)) v.currentTime = r.t;
        if (r.play) v.play().catch(() => {}); else v.pause();
        return;
      }
      if (++tries < 80) setTimeout(go, 250);
    };
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', go, { once: true });
    else go();
  };
  resume();
  // The same song again only changes the fragment, which doesn't reload the page.
  window.addEventListener('hashchange', resume);

  // ---------------------------------------------------------------- ad block
  // Same idea as uBlock Origin's json-prune: drop ad payloads from player responses
  // before the player sees them. Hooks are Proxies so they still look native.
  if (CFG.adBlock) {
    const AD_KEYS = ['adPlacements', 'adSlots', 'playerAds', 'adBreakHeartbeatParams'];
    const prune = (o) => {
      if (!o || typeof o !== 'object') return;
      for (const k of AD_KEYS) if (k in o) delete o[k];
      if (o.playerResponse && typeof o.playerResponse === 'object') prune(o.playerResponse);
    };
    JSON.parse = new Proxy(JSON.parse, {
      apply(target, self, args) {
        const r = Reflect.apply(target, self, args);
        try { prune(r); } catch (_) {}
        return r;
      },
    });
    // YouTube puts the first player response into the page itself.
    let initial;
    Object.defineProperty(window, 'ytInitialPlayerResponse', {
      configurable: true,
      get: () => initial,
      set(v) {
        try { prune(v); } catch (_) {}
        initial = v;
      },
    });
    Response.prototype.json = new Proxy(Response.prototype.json, {
      apply(target, self, args) {
        return Reflect.apply(target, self, args).then((r) => {
          try { prune(r); } catch (_) {}
          return r;
        });
      },
    });
  }

  // Fallback for ads that still get through: skip, or mute + fast-forward.
  let adSaved = null;
  const checkAd = (v) => {
    const player = document.getElementById('movie_player');
    if (player && player.classList.contains('ad-showing')) {
      const skip = document.querySelector('.ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern');
      if (skip) skip.click();
      if (!adSaved) adSaved = { rate: v.playbackRate, muted: v.muted };
      v.muted = true;
      if (v.playbackRate !== 16) v.playbackRate = 16;
    } else if (adSaved) {
      v.playbackRate = adSaved.rate;
      v.muted = adSaved.muted;
      adSaved = null;
    }
  };

  // ------------------------------------------------------- media session tap
  // YouTube Music publishes track info and transport handlers via the Media Session
  // API; capture both so the native side (SMTC, tray, Discord) mirrors the page exactly.
  const handlers = {};
  const msProto = window.MediaSession && MediaSession.prototype;
  if (msProto) {
    const origSet = msProto.setActionHandler;
    msProto.setActionHandler = function (action, fn) {
      handlers[action] = fn;
      return origSet.call(this, action, fn);
    };
    const desc = Object.getOwnPropertyDescriptor(msProto, 'metadata');
    if (desc && desc.set) {
      Object.defineProperty(msProto, 'metadata', {
        ...desc,
        set(v) {
          desc.set.call(this, v);
          queueMicrotask(sendMeta);
        },
      });
    }
  }

  const video = () => document.querySelector('video');

  let lastMetaKey = '';
  function sendMeta() {
    const md = navigator.mediaSession && navigator.mediaSession.metadata;
    if (!md || !md.title) return;
    const art = md.artwork && md.artwork.length ? md.artwork[md.artwork.length - 1].src : '';
    const videoId = new URLSearchParams(location.search).get('v') || '';
    const key = [md.title, md.artist, md.album, art, videoId].join('\u0000');
    if (key === lastMetaKey) return;
    lastMetaKey = key;
    post({ t: 'meta', title: md.title || '', artist: md.artist || '', album: md.album || '', art, video_id: videoId, site: SITE });
  }

  let lastStateAt = 0;
  let lastPlaying = null;
  function sendState(force) {
    const v = video();
    if (!v) return;
    const playing = !v.paused && !v.ended;
    const now = Date.now();
    // Periodic updates keep the Windows media flyout's progress bar honest without IPC spam.
    if (!force && playing === lastPlaying && now - lastStateAt < 5000) return;
    lastStateAt = now;
    lastPlaying = playing;
    sendMeta();
    post({
      t: 'state',
      playing,
      pos: v.currentTime || 0,
      dur: Number.isFinite(v.duration) ? v.duration : 0,
      // The phone remote mirrors the YouTube Music player volume, not the Windows mixer.
      vol: Math.round((Number.isFinite(v.volume) ? v.volume : 1) * 100),
      muted: !!v.muted,
    });
  }

  // After a long stretch without input YouTube Music pauses and asks "Are you still there?".
  // Nobody is looking at a player hidden in the tray, so answer it.
  const dismissStillThere = () => {
    const btn = document.querySelector('ytmusic-you-there-renderer button, ytmusic-you-there-renderer yt-button-renderer');
    if (btn) btn.click();
  };

  const onMedia = (ev) => {
    const v = ev.target;
    if (!(v instanceof HTMLMediaElement)) return;
    if (CFG.adBlock) checkAd(v);
    if (ev.type === 'pause') setTimeout(dismissStillThere, 1000);
    sendState(ev.type !== 'timeupdate');
  };
  // Media events don't bubble, but capture-phase listeners on document still see them.
  // `volumechange` fires for both the mute button and volume changes made by the phone,
  // so the remote sees the new value immediately instead of on the next 5 s tick.
  for (const type of ['play', 'playing', 'pause', 'ended', 'seeked', 'durationchange', 'timeupdate', 'volumechange']) {
    document.addEventListener(type, onMedia, true);
  }

  // --------------------------------------------------------- host commands
  const call = (action, details) => {
    const fn = handlers[action];
    if (!fn) return false;
    try { fn({ action, ...details }); return true; } catch (_) { return false; }
  };
  const click = (sel) => {
    const el = document.querySelector(sel);
    if (!el) return false;
    el.click();
    return true;
  };

  window.__pearLite = {
    cmd(name, arg) {
      const v = video();
      switch (name) {
        case 'toggle':
          return this.cmd(v && !v.paused ? 'pause' : 'play');
        case 'play':
          if (v && !v.paused) return;
          return call('play') || click('#play-pause-button') || (v && v.play());
        case 'pause':
          if (!v || v.paused) return;
          return call('pause') || click('#play-pause-button') || v.pause();
        case 'next':
          return call('nexttrack') || click('.next-button, .ytp-next-button');
        case 'prev':
          return call('previoustrack') || click('.previous-button, .ytp-prev-button');
        case 'seek':
          return call('seekto', { seekTime: arg }) || (v && (v.currentTime = arg));
        // The phone remote sets the YouTube Music player volume (0..100) and unmutes, the
        // same way a click on YTM's own volume slider would.
        case 'volume': {
          const n = Math.max(0, Math.min(100, Number(arg) || 0));
          const player = document.getElementById('movie_player');
          let ok = false;
          if (player && typeof player.setVolume === 'function') {
            try { player.setVolume(n); ok = true; } catch (_) {}
          }
          if (v) {
            v.volume = n / 100;
            v.muted = false;
            ok = true;
          }
          sendState(true);
          return ok;
        }
        // arg === 1 mutes, arg === 0 unmutes, anything else toggles (the desktop sends -1
        // when the phone omitted the argument).
        case 'mute': {
          if (!v) return false;
          const n = Number(arg);
          v.muted = n === 1 ? true : n === 0 ? false : !v.muted;
          sendState(true);
          return true;
        }
      }
    },
  };

  // ------------------------------------------------------------ user styles
  if (CFG.css && SITE === 'music') {
    const add = () => {
      const s = document.createElement('style');
      s.id = 'pear-lite-custom-css';
      s.textContent = CFG.css;
      document.documentElement.appendChild(s);
    };
    document.documentElement ? add() : document.addEventListener('DOMContentLoaded', add, { once: true });
  }
})();
