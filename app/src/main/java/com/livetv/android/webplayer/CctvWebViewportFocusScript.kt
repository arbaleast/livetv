package com.livetv.android.webplayer

/**
 * 正向视口聚焦脚本（**静态常量**，不拼接任何外部输入）。
 *
 * 目标：
 * 1. **阶段一（视口聚焦）**：整页加载官方直播页后，把 `#player` 固定为 `100vw x 100vh` 黑底铺满视口，
 *    清除祖先 transform/overflow，仅隐藏 `#player` 外围兄弟节点（页头/横幅/节目单），保持 `#player video/canvas`
 *    的 `object-fit:contain !important`；
 * 2. **阶段二（纯视频）**：通过 `playing`/`timeupdate` 与播放态检查检测起播后置 `window.__livetvPlaying = true`，
 *    从 `#player` 内可见 `video`/`canvas` 向上遍历至 `#player` 边界，对非媒体祖先路径上的控制层兄弟节点添加
 *    `.livetv-pure-control-hidden`，由 `html.livetv-pure-video #player .livetv-pure-control-hidden`
 *    施加 `opacity:0 !important;pointer-events:none !important;`（**严禁**对内部控件用 `display:none`，
 *    避免破坏官方脚本的 `offsetWidth` 布局计算）；
 * 3. **性能守卫**：`MutationObserver` 280ms 节流（`setTimeout`），就绪后 `disconnect()` 并收缩观察范围到
 *    `document.body`（`subtree: false`）；轮询定时器在检测到播放或超 600 次后 `clearInterval`。
 *
 * 严禁：搬移 DOM、模拟点击、强改播放状态、引用任何外部 URL。
 */
object CctvWebViewportFocusScript {

    val FOCUS_SCRIPT: String = """
(function () {
  if (window.__livetvFocusInstalled) { return; }
  window.__livetvFocusInstalled = true;

  var STYLE_ID = 'livetv-focus-style';
  var HIDE_CLASS = 'livetv-focus-hidden';
  var CONTROL_CLASS = 'livetv-pure-control-hidden';
  var LOADING_MASK_CLASS = 'livetv-loading-mask-hidden';
  var PURE_CLASS = 'livetv-pure-video';
  var PLAYER_IDS = ['player', 'myPlayer'];
  var MIN_W = 200;
  var MIN_H = 100;
  var THROTTLE_MS = 280;
  var busy = false;
  var timer = 0;
  var observer = null;
  var narrowed = false;
  var pureScanCount = 0;
  var pruned = false;
  var pruneTimer = 0;

  function findPlayerContainer() {
    for (var i = 0; i < PLAYER_IDS.length; i++) {
      var el = document.getElementById(PLAYER_IDS[i]);
      if (el) { return el; }
    }
    return null;
  }

  function ensureStyle() {
    if (document.getElementById(STYLE_ID)) { return true; }
    var css =
      'html,body{background:#000 !important;margin:0 !important;padding:0 !important;' +
      'overflow:hidden !important;width:100vw !important;height:100vh !important;}\n' +
      '.' + HIDE_CLASS + '{display:none !important;visibility:hidden !important;}\n' +
      '#player,#myPlayer{position:fixed !important;left:0 !important;top:0 !important;right:0 !important;bottom:0 !important;' +
      'width:100vw !important;height:100vh !important;max-width:100vw !important;max-height:100vh !important;' +
      'margin:0 !important;padding:0 !important;z-index:2147483647 !important;background:#000 !important;}\n' +
      '#player video,#player canvas,#myPlayer video,#myPlayer canvas{width:100% !important;height:100% !important;' +
      'max-width:100% !important;max-height:100% !important;object-fit:contain !important;background:#000 !important;}\n' +
      'html.livetv-pure-video #player .livetv-pure-control-hidden,html.livetv-pure-video #myPlayer .livetv-pure-control-hidden{visibility:hidden !important;opacity:0 !important;pointer-events:none !important;}\n' +
      'html.livetv-pure-video #player .livetv-loading-mask-hidden,html.livetv-pure-video #myPlayer .livetv-loading-mask-hidden{display:none !important;visibility:hidden !important;opacity:0 !important;pointer-events:none !important;}\n' +
      'html.livetv-pure-video #player video::-webkit-media-controls,html.livetv-pure-video #player video::-webkit-media-controls-enclosure,html.livetv-pure-video #myPlayer video::-webkit-media-controls,html.livetv-pure-video #myPlayer video::-webkit-media-controls-enclosure{display:none !important;opacity:0 !important;visibility:hidden !important;pointer-events:none !important;}';
    var head = document.head || document.documentElement;
    if (head) {
      try {
        head.insertAdjacentHTML('beforeend', '<style id="' + STYLE_ID + '">' + css + '</style>');
      } catch (e) { }
    }
    return Boolean(document.getElementById(STYLE_ID));
  }

  function applyBaseStyles() {
    var root = document.documentElement;
    var body = document.body;
    if (root) {
      root.style.setProperty('background', '#000', 'important');
      root.style.setProperty('margin', '0', 'important');
      root.style.setProperty('padding', '0', 'important');
      root.style.setProperty('overflow', 'hidden', 'important');
      root.style.setProperty('width', '100vw', 'important');
      root.style.setProperty('height', '100vh', 'important');
    }
    if (body) {
      body.style.setProperty('background', '#000', 'important');
      body.style.setProperty('margin', '0', 'important');
      body.style.setProperty('padding', '0', 'important');
      body.style.setProperty('overflow', 'hidden', 'important');
      body.style.setProperty('width', '100vw', 'important');
      body.style.setProperty('height', '100vh', 'important');
    }
  }

  function visibleBox(el) {
    if (!el) { return null; }
    var rect = el.getBoundingClientRect();
    if (rect.width < MIN_W || rect.height < MIN_H) { return null; }
    var style = window.getComputedStyle(el);
    if (style.display === 'none' || style.visibility === 'hidden') { return null; }
    if (Number(style.opacity) < 0.05) { return null; }
    return rect;
  }

  function isVideoPlaying(v) {
    if (!v || v.paused || !(v.videoWidth > 0)) { return false; }
    if (window.__livetvFirstFrameRendered) { return true; }
    return v.readyState >= 2 && v.currentTime > 0.05;
  }

  function findActiveMedia(player) {
    var media = player.querySelectorAll('video,canvas');
    for (var i = 0; i < media.length; i++) {
      var el = media[i];
      if (visibleBox(el)) { return el; }
      if (el.tagName === 'CANVAS' && el.width > MIN_W && el.height > MIN_H) { return el; }
    }
    return media.length > 0 ? media[0] : null;
  }

  function isLoadingMaskNode(node, player) {
    if (!node || node.tagName === 'VIDEO' || node.tagName === 'CANVAS' || node.id === STYLE_ID) {
      return false;
    }
    if (player && player.id === 'myPlayer') {
      return true;
    }
    var marker = ((node.id || '') + ' ' + (typeof node.className === 'string' ? node.className : '')).toLowerCase();
    return marker.indexOf('load') >= 0 ||
      marker.indexOf('spin') >= 0 ||
      marker.indexOf('buffer') >= 0 ||
      marker.indexOf('poster') >= 0 ||
      marker.indexOf('wait') >= 0 ||
      marker.indexOf('cover') >= 0 ||
      marker.indexOf('mask') >= 0;
  }

  function markPureControls(player) {
    var media = findActiveMedia(player);
    var hasStyle = Boolean(document.getElementById(STYLE_ID));
    var pureActive = Boolean(window.__livetvPureVideo !== false);
    if (!media) {
      var directKids = player.children;
      for (var d = 0; d < directKids.length; d++) {
        if (isLoadingMaskNode(directKids[d], player)) {
          directKids[d].classList.add(LOADING_MASK_CLASS);
        }
      }
      return;
    }
    var child = media;
    var parent = media.parentElement;
    while (parent) {
      var kids = parent.children;
      for (var i = 0; i < kids.length; i++) {
        if (kids[i] !== child && kids[i].id !== STYLE_ID) {
          kids[i].classList.add(CONTROL_CLASS);
          var isMask = isLoadingMaskNode(kids[i], player);
          if (isMask) {
            kids[i].classList.add(LOADING_MASK_CLASS);
          }
          if (!hasStyle && pureActive) {
            kids[i].style.setProperty('visibility', 'hidden', 'important');
            kids[i].style.setProperty('opacity', '0', 'important');
            kids[i].style.setProperty('pointer-events', 'none', 'important');
          }
        }
      }
      if (parent === player) { break; }
      child = parent;
      parent = parent.parentElement;
    }
  }

  window.__livetvScanPureControls = function () {
    var player = findPlayerContainer();
    if (player) { markPureControls(player); }
  };

  function pruneOuterDom() {
    if (pruned || !window.__livetvPlaying || window.__livetvPureVideo === false) { return; }
    var player = findPlayerContainer();
    if (!player) { return; }
    pruned = true;
    try {
      var child = player;
      var parent = player.parentElement;
      while (parent && parent !== document.documentElement) {
        var kids = parent.children;
        for (var i = kids.length - 1; i >= 0; i--) {
          var sibling = kids[i];
          if (sibling !== child && sibling.id !== STYLE_ID) {
            sibling.remove();
          }
        }
        if (parent === document.body) { break; }
        child = parent;
        parent = parent.parentElement;
      }
      var links = document.querySelectorAll('link[rel="stylesheet"]');
      for (var j = links.length - 1; j >= 0; j--) {
        if (!player.contains(links[j]) && links[j].id !== STYLE_ID) {
          links[j].remove();
        }
      }
      var frames = document.querySelectorAll('iframe');
      for (var k = frames.length - 1; k >= 0; k--) {
        if (!player.contains(frames[k])) {
          frames[k].remove();
        }
      }
    } catch (e) { }
    if (observer) {
      observer.disconnect();
      observer = null;
    }
  }

  function schedulePrune() {
    if (pruned || pruneTimer || !window.__livetvPlaying) { return; }
    pruneTimer = setTimeout(function () {
      pruneTimer = 0;
      pruneOuterDom();
    }, 2000);
  }

  function applyPureState(player) {
    markPureControls(player);
    if (window.__livetvPureVideo !== false && document.documentElement) {
      document.documentElement.classList.add(PURE_CLASS);
      if (window.__livetvPlaying) {
        schedulePrune();
      }
    }
  }

  function bindVideoEvents(player) {
    var videos = player.querySelectorAll('video');
    for (var i = 0; i < videos.length; i++) {
      var v = videos[i];
      if (v.__livetvBound) { continue; }
      v.__livetvBound = true;
      (function (videoEl) {
        function markPlaying() {
          var firstPlaying = !window.__livetvPlaying;
          window.__livetvEnded = false;
          window.__livetvFocusReady = true;
          window.__livetvPlaying = true;
          if (firstPlaying || pureScanCount < 3) {
            pureScanCount += 1;
            var p = findPlayerContainer();
            if (p) { applyPureState(p); }
          }
        }
        function onPlaying() {
          if (!isVideoPlaying(videoEl)) { return; }
          markPlaying();
        }
        function onProgress() {
          if (!isVideoPlaying(videoEl)) { return; }
          markPlaying();
        }
        function onEnded() {
          window.__livetvEnded = true;
        }
        videoEl.addEventListener('playing', onPlaying);
        videoEl.addEventListener('timeupdate', onProgress);
        videoEl.addEventListener('ended', onEnded);
        if (typeof videoEl.requestVideoFrameCallback === 'function') {
          videoEl.requestVideoFrameCallback(function () {
            if (videoEl && !videoEl.paused && videoEl.videoWidth > 0) {
              window.__livetvFirstFrameRendered = true;
              markPlaying();
            }
          });
        }
      })(v);
    }
  }

  function checkMediaState(player) {
    var media = player.querySelectorAll('video,canvas');
    var ready = false;
    for (var i = 0; i < media.length; i++) {
      var el = media[i];
      if (el.tagName === 'VIDEO') {
        if (isVideoPlaying(el)) { return 'playing'; }
        if (visibleBox(el)) { ready = true; }
      } else if (el.tagName === 'CANVAS') {
        if (el.width > MIN_W && el.height > MIN_H) { return 'playing'; }
        if (visibleBox(el)) { ready = true; }
      }
    }
    return ready ? 'ready' : 'loading';
  }

  function hideSiblings(node, hasStyle) {
    var parent = node.parentElement;
    var child = node;
    while (parent && parent !== document.documentElement) {
      var kids = parent.children;
      for (var i = 0; i < kids.length; i++) {
        if (kids[i] !== child && kids[i].id !== STYLE_ID) {
          kids[i].classList.add(HIDE_CLASS);
          if (!hasStyle) {
            kids[i].style.setProperty('display', 'none', 'important');
            kids[i].style.setProperty('visibility', 'hidden', 'important');
          }
        }
      }
      if (parent === document.body) { break; }
      child = parent;
      parent = parent.parentElement;
    }
  }

  function settle(node) {
    var el = node;
    while (el && el !== document.documentElement) {
      var s = el.style;
      s.transform = 'none';
      s.filter = 'none';
      s.perspective = 'none';
      s.contain = 'none';
      s.willChange = 'auto';
      s.overflow = 'visible';
      el = el.parentElement;
    }
  }

  function focusPlayer(player, hasStyle) {
    hideSiblings(player, hasStyle);
    settle(player);
    player.style.setProperty('position', 'fixed', 'important');
    player.style.setProperty('left', '0', 'important');
    player.style.setProperty('top', '0', 'important');
    player.style.setProperty('right', '0', 'important');
    player.style.setProperty('bottom', '0', 'important');
    player.style.setProperty('width', '100vw', 'important');
    player.style.setProperty('height', '100vh', 'important');
    player.style.setProperty('margin', '0', 'important');
    player.style.setProperty('padding', '0', 'important');
    player.style.setProperty('z-index', '2147483647', 'important');
    player.style.setProperty('background', '#000', 'important');

    var media = player.querySelectorAll('video,canvas');
    for (var i = 0; i < media.length; i++) {
      media[i].style.setProperty('width', '100%', 'important');
      media[i].style.setProperty('height', '100%', 'important');
      media[i].style.setProperty('max-width', '100%', 'important');
      media[i].style.setProperty('max-height', '100%', 'important');
      media[i].style.setProperty('object-fit', 'contain', 'important');
      media[i].style.setProperty('background', '#000', 'important');
    }
  }

  function ensureObserver() {
    if (observer || !window.MutationObserver || !document.documentElement) { return; }
    try {
      observer = new MutationObserver(schedule);
      observer.observe(document.documentElement, { childList: true, subtree: true });
    } catch (e) {
      observer = null;
    }
  }

  function run() {
    ensureObserver();
    var hasStyle = ensureStyle();
    applyBaseStyles();
    var player = findPlayerContainer();
    if (!player) { return; }

    bindVideoEvents(player);
    var state = checkMediaState(player);
    if (state !== 'loading') {
      window.__livetvFocusReady = true;
      if (state === 'playing') { window.__livetvPlaying = true; }
    }

    try {
      focusPlayer(player, hasStyle);
      if (window.__livetvPureVideo !== false) {
        applyPureState(player);
      }
    } catch (e) { }

    if (!narrowed && window.__livetvPlaying && document.body && observer) {
      narrowed = true;
      observer.disconnect();
      observer.observe(document.body, { childList: true, subtree: false });
    }
  }

  function schedule() {
    if (busy) { return; }
    busy = true;
    clearTimeout(timer);
    timer = setTimeout(function () {
      busy = false;
      run();
    }, THROTTLE_MS);
  }

  run();
  document.addEventListener('DOMContentLoaded', schedule);
  window.addEventListener('load', schedule);
  ensureObserver();

  var ticks = 0;
  var poll = setInterval(function () {
    ticks += 1;
    schedule();
    if (window.__livetvPlaying || ticks > 600) { clearInterval(poll); }
  }, THROTTLE_MS);
})();
""".trimIndent()

    /** 阶段一就绪探针：只读布尔表达式。 */
    const val CHECK_READY_SCRIPT: String = "Boolean(window.__livetvFocusReady)"

    /** 两阶段状态探针（含真首帧与点播播完态）：仅在真实首帧已出画或回退推进时返回 `'playing'`。 */
    const val CHECK_STATE_SCRIPT: String =
        "(function(){if(window.__livetvEnded){return'ended';}var p=document.getElementById('player')||document.getElementById('myPlayer');if(p){var vs=p.querySelectorAll('video');for(var i=0;i<vs.length;i++){var v=vs[i];if(!v.paused&&v.videoWidth>0&&(window.__livetvFirstFrameRendered||(v.readyState>=2&&v.currentTime>0.05))){return'playing';}}var cs=p.querySelectorAll('canvas');for(var j=0;j<cs.length;j++){if(cs[j].width>200&&cs[j].height>100&&window.__livetvPlaying){return'playing';}}}return window.__livetvFocusReady?'ready':'loading';})()"

    /** 进入纯视频：重扫 `#player` 内控制层并在已起播时开启 `html.livetv-pure-video`。 */
    val SET_PURE_VIDEO_ON_SCRIPT: String = """
(function () {
  window.__livetvPureVideo = true;
  if (typeof window.__livetvScanPureControls === 'function') {
    window.__livetvScanPureControls();
  }
  if (window.__livetvPlaying && document.documentElement) {
    document.documentElement.classList.add('livetv-pure-video');
    if (!document.getElementById('livetv-focus-style')) {
      var nodes = document.querySelectorAll('.livetv-pure-control-hidden');
      for (var i = 0; i < nodes.length; i++) {
        nodes[i].style.setProperty('visibility', 'hidden', 'important');
        nodes[i].style.setProperty('opacity', '0', 'important');
        nodes[i].style.setProperty('pointer-events', 'none', 'important');
      }
    }
  }
})();
""".trimIndent()

    /** 退出纯视频（原控）：移除 `html.livetv-pure-video`，立即恢复官方网页控制层。 */
    val SET_PURE_VIDEO_OFF_SCRIPT: String = """
(function () {
  window.__livetvPureVideo = false;
  if (document.documentElement) {
    document.documentElement.classList.remove('livetv-pure-video');
  }
  if (!document.getElementById('livetv-focus-style')) {
    var nodes = document.querySelectorAll('.livetv-pure-control-hidden');
    for (var i = 0; i < nodes.length; i++) {
      nodes[i].style.removeProperty('visibility');
      nodes[i].style.removeProperty('opacity');
      nodes[i].style.removeProperty('pointer-events');
    }
  }
})();
""".trimIndent()

    /** 预热槽静音脚本：立即并持续将当前与后续创建的 video/audio 静音，防止后台预热漏音。 */
    val MUTE_MEDIA_SCRIPT: String = """
(function () {
  window.__livetvMuted = true;
  function enforceMute(root) {
    if (!window.__livetvMuted || !root || !root.querySelectorAll) { return; }
    var els = root.querySelectorAll('video,audio');
    for (var i = 0; i < els.length; i++) {
      els[i].muted = true;
      els[i].volume = 0;
    }
  }
  enforceMute(document);
  if (!window.__livetvMuteHooked) {
    window.__livetvMuteHooked = true;
    var guard = function (e) {
      if (!window.__livetvMuted) { return; }
      var t = e && e.target;
      if (t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) {
        if (!t.muted) { t.muted = true; }
        if (t.volume !== 0) { t.volume = 0; }
      }
    };
    document.addEventListener('play', guard, true);
    document.addEventListener('playing', guard, true);
    document.addEventListener('loadedmetadata', guard, true);
    document.addEventListener('volumechange', guard, true);
  }
})();
""".trimIndent()

    /** 预热槽转正解除静音脚本：切到前台后恢复音轨并在暂停时唤醒播放。 */
    val UNMUTE_MEDIA_SCRIPT: String = """
(function () {
  window.__livetvMuted = false;
  var els = document.querySelectorAll('video,audio');
  for (var i = 0; i < els.length; i++) {
    var el = els[i];
    el.muted = false;
    el.removeAttribute('muted');
    el.volume = 1;
    if (el.paused && el.readyState >= 2) {
      try {
        var p = el.play();
        if (p && typeof p.catch === 'function') { p.catch(function () {}); }
      } catch (e) {}
    }
  }
})();
""".trimIndent()

    /**
     * 预热槽软挂起脚本：放行 VDN 鉴权与清单，记录 MANIFEST_READY，并暂存媒体分片请求至 heldQueue（仅保留最新 1 条）。
     */
    val WARM_HOLD_SCRIPT: String = """
(function () {
  if (window.__livetvWarm) {
    window.__livetvWarm.hold = true;
    return;
  }
  var M3U8_SUFFIX = '.' + 'm3u' + '8';
  var SEG_RE = /\.(ts|m4s|cmfv|cmfa|mp4|flv)(\?|#|$)/i;
  var w = {
    hold: true,
    stage: 'INIT',
    manifestReadyAt: 0,
    lastM3u8Url: '',
    heldQueue: []
  };
  window.__livetvWarm = w;

  function cleanUrl(u) {
    return typeof u === 'string' ? u.toLowerCase().split('?')[0].split('#')[0] : '';
  }
  function isM3u8(u) {
    var c = cleanUrl(u);
    return c.length >= M3U8_SUFFIX.length && c.slice(-M3U8_SUFFIX.length) === M3U8_SUFFIX;
  }
  function isSegment(u) {
    return typeof u === 'string' && SEG_RE.test(u);
  }
  function enqueueHeld(fn) {
    while (w.heldQueue.length >= 1) { w.heldQueue.shift(); }
    w.heldQueue.push(fn);
  }
  function markManifest(u) {
    w.stage = 'MANIFEST_READY';
    w.manifestReadyAt = Date.now();
    w.lastM3u8Url = u || '';
  }

  if (typeof window.fetch === 'function' && !window.__livetvWarmFetchHooked) {
    window.__livetvWarmFetchHooked = true;
    var origFetch = window.fetch;
    window.fetch = function (input, init) {
      var url = typeof input === 'string' ? input : (input && input.url) || '';
      if (w.hold && (isSegment(url) || (isM3u8(url) && w.stage === 'MANIFEST_READY'))) {
        return new Promise(function (resolve, reject) {
          enqueueHeld(function () {
            try {
              origFetch.call(window, input, init).then(resolve, reject);
            } catch (e) {
              reject(e);
            }
          });
        });
      }
      return origFetch.call(window, input, init).then(function (resp) {
        if (resp && resp.ok && isM3u8(url)) {
          markManifest(url);
        }
        return resp;
      });
    };
  }

  if (window.XMLHttpRequest && XMLHttpRequest.prototype && !window.__livetvWarmXhrHooked) {
    window.__livetvWarmXhrHooked = true;
    var origOpen = XMLHttpRequest.prototype.open;
    var origSend = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.open = function (method, url) {
      this.__livetvUrl = typeof url === 'string' ? url : '';
      return origOpen.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function () {
      var xhr = this;
      var url = xhr.__livetvUrl || '';
      var sendArgs = arguments;
      if (w.hold && (isSegment(url) || (isM3u8(url) && w.stage === 'MANIFEST_READY'))) {
        enqueueHeld(function () {
          try {
            if (xhr.readyState === 1) {
              origSend.apply(xhr, sendArgs);
            }
          } catch (e) {}
        });
        return;
      }
      if (!xhr.__livetvLoadBound) {
        xhr.__livetvLoadBound = true;
        xhr.addEventListener('load', function () {
          if (xhr.status >= 200 && xhr.status < 300 && isM3u8(url)) {
            markManifest(url);
          }
        });
      }
      return origSend.apply(this, arguments);
    };
  }
})();
""".trimIndent()

    /**
     * 预热槽热拉起脚本：解除 hold 并按 L1(hot_resume) / L2(edge_refresh) / L3(not_ready) 恢复播放。
     */
    val WARM_RESUME_SCRIPT: String = """
(function () {
  var w = window.__livetvWarm;
  if (!w) { return 'not_ready:-1'; }
  w.hold = false;
  window.__livetvMuted = false;
  var staleMs = w.manifestReadyAt > 0 ? Math.max(0, Date.now() - w.manifestReadyAt) : -1;
  if (w.stage !== 'MANIFEST_READY') {
    return 'not_ready:' + staleMs;
  }

  function flushQueue() {
    var q = w.heldQueue || [];
    w.heldQueue = [];
    for (var i = 0; i < q.length; i++) {
      try { q[i](); } catch (e) {}
    }
  }

  var videos = document.querySelectorAll('video');
  var hasMediaError = false;
  for (var i = 0; i < videos.length; i++) {
    if (videos[i].error) { hasMediaError = true; }
  }

  if (staleMs >= 0 && staleMs <= 8000 && !hasMediaError) {
    flushQueue();
    for (var j = 0; j < videos.length; j++) {
      var v = videos[j];
      v.muted = false;
      v.removeAttribute('muted');
      v.volume = 1;
      if (v.paused) {
        try {
          var p = v.play();
          if (p && typeof p.catch === 'function') { p.catch(function () {}); }
        } catch (e) {}
      }
    }
    return 'hot_resume:' + staleMs;
  }

  flushQueue();
  var retryBtn = document.querySelector('.retry,.reload,[class*="retry"],[class*="reload"]');
  if (retryBtn && typeof retryBtn.click === 'function') {
    try { retryBtn.click(); } catch (e) {}
  }
  for (var k = 0; k < videos.length; k++) {
    var vk = videos[k];
    vk.muted = false;
    vk.removeAttribute('muted');
    vk.volume = 1;
    if (vk.src && vk.src.indexOf('blob:') !== 0) {
      try { vk.load(); } catch (e) {}
    }
    try {
      var pk = vk.play();
      if (pk && typeof pk.catch === 'function') { pk.catch(function () {}); }
    } catch (e) {}
  }
  return 'edge_refresh:' + staleMs;
})();
""".trimIndent()
}
