(function () {
  var veil = document.querySelector(".veil");
  var nav = document.querySelector(".nav");
  var reduced = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  var stage = document.querySelector("[data-stage]");
  var frame = document.querySelector("[data-frame]");
  var statusNode = document.querySelector("[data-status]");
  var disconnectBox = document.querySelector("[data-disconnected]");
  var disconnectReason = document.querySelector("[data-disconnect-reason]");
  var reconnectBtn = document.querySelector("[data-reconnect]");
  var loadingBox = document.querySelector("[data-loading]");
  var loadingStatus = document.querySelector("[data-loading-status]");
  var loadingTimer = document.querySelector("[data-loading-timer]");
  var loadingHint = document.querySelector("[data-loading-hint]");
  var loadingRefresh = document.querySelector("[data-loading-refresh]");
  var joinAddress = "ws://127.0.0.1:25565";
  var joinReady = false;
  var queued = false;
  var started = false;

  if (nav) {
    var onScroll = function () {
      nav.classList.toggle("is-scrolled", window.scrollY > 8);
    };
    onScroll();
    window.addEventListener("scroll", onScroll, { passive: true });
  }

  var menuBtn = document.querySelector("[data-menu]");
  if (menuBtn && nav) {
    menuBtn.addEventListener("click", function () {
      var open = nav.classList.toggle("is-open");
      menuBtn.setAttribute("aria-expanded", open ? "true" : "false");
    });
    nav.addEventListener("click", function (event) {
      if (!event.target.closest("a")) return;
      nav.classList.remove("is-open");
      menuBtn.setAttribute("aria-expanded", "false");
    });
  }

  function closeDrops(except) {
    var drops = document.querySelectorAll(".drop");
    for (var i = 0; i < drops.length; i++) {
      if (drops[i] === except) continue;
      drops[i].classList.remove("is-open");
      var button = drops[i].querySelector("button");
      if (button) button.setAttribute("aria-expanded", "false");
    }
  }
  var dropButtons = document.querySelectorAll(".drop > button");
  for (var d = 0; d < dropButtons.length; d++) {
    dropButtons[d].addEventListener("click", function (event) {
      event.stopPropagation();
      var drop = event.currentTarget.parentElement;
      var open = !drop.classList.contains("is-open");
      closeDrops(open ? drop : null);
      drop.classList.toggle("is-open", open);
      event.currentTarget.setAttribute("aria-expanded", open ? "true" : "false");
    });
  }
  document.addEventListener("click", function (event) {
    if (event.target.closest(".drop")) return;
    closeDrops(null);
  });

  var helpSearch = document.querySelector("[data-help-search]");
  if (helpSearch) {
    var articles = document.querySelectorAll("[data-article]");
    var filterHelp = function () {
      var query = helpSearch.value.trim().toLowerCase();
      for (var i = 0; i < articles.length; i++) {
        var hay = (articles[i].getAttribute("data-article") || "") + " " + articles[i].textContent;
        articles[i].hidden = query.length > 0 && hay.toLowerCase().indexOf(query) < 0;
      }
    };
    helpSearch.addEventListener("input", filterHelp);
    var preset = new URLSearchParams(location.search).get("q");
    if (preset) {
      helpSearch.value = preset;
      filterHelp();
    }
  }

  document.addEventListener("click", function (event) {
    var link = event.target.closest("a");
    if (!link || !veil || link.hasAttribute("data-launch")) return;
    if (event.defaultPrevented || event.button !== 0) return;
    if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
    if (link.target && link.target !== "_self") return;
    var url = new URL(link.href, location.href);
    if (url.origin !== location.origin) return;
    if (url.pathname === location.pathname && url.search === location.search) return;
    event.preventDefault();
    veil.classList.add("is-on");
    window.setTimeout(function () { location.href = link.href; }, reduced ? 0 : 180);
  });

  function paintStatus(online, text) {
    if (!statusNode) return;
    statusNode.classList.toggle("is-on", !!online);
    statusNode.classList.toggle("is-off", !online);
    var label = statusNode.querySelector("[data-status-label]");
    if (label) label.textContent = text;
  }

  // ---- Loading overlay: first visit downloads ~57 MB, compiles WASM, then connects. Say what is going on.
  var HINTS_DOWNLOAD = [
    "This can take a minute the first time. The game is about 57 MB.",
    "Nothing is frozen: the game is downloading. Next visits open much faster.",
    "Hang on. Once it is downloaded it is saved in your browser."
  ];
  var loadState = null;

  function mmss(sec) {
    sec = Math.max(0, Math.floor(sec));
    return Math.floor(sec / 60) + ":" + (sec % 60 < 10 ? "0" : "") + (sec % 60);
  }

  function loadingText(node, text) {
    if (node && node.textContent !== text) node.textContent = text;
  }

  function loadingStop() {
    if (!loadState) return;
    window.clearInterval(loadState.tick);
    window.clearInterval(loadState.hook);
    loadState = null;
    if (loadingBox) loadingBox.classList.remove("is-on");
  }

  function hookSocket() {
    if (!loadState || !frame) return;
    try {
      var win = frame.contentWindow;
      if (!win || !win.location || win.location.pathname.indexOf("/client/") !== 0) return;
      var doc = win.document;
      if (!doc || doc === loadState.hookedDoc || doc === loadState.staleDoc) return;
      if (!installGameSocketHook(win)) return;
      loadState.hookedDoc = doc;
      window.clearInterval(loadState.hook);
      loadState.hook = 0;
    } catch (e) {}
  }

  // One wrapper: loading-state flags and the faucet scanner. Does not replace an already-installed hook.
  function installGameSocketHook(win) {
    if (!win) return false;
    if (win.WebSocket && win.WebSocket.__catharsisHook) return true;
    var Orig = win.WebSocket;
    if (!Orig) return false;
    var Wrapped = function (url, protocols) {
      var sock = protocols === undefined ? new Orig(url) : new Orig(url, protocols);
      try {
        if (loadState) loadState.wsSeen = true;
        sock.addEventListener("open", function () {
          if (loadState) loadState.wsOpen = true;
          bootMark("ok");
        });
        sock.addEventListener("message", onGameSocketMessage);
      } catch (e) {}
      return sock;
    };
    Wrapped.prototype = Orig.prototype;
    Wrapped.CONNECTING = Orig.CONNECTING;
    Wrapped.OPEN = Orig.OPEN;
    Wrapped.CLOSING = Orig.CLOSING;
    Wrapped.CLOSED = Orig.CLOSED;
    Wrapped.__catharsisHook = true;
    win.WebSocket = Wrapped;
    win.__catharsisFaucetHook = true;
    return true;
  }

  function loadingTick() {
    if (!loadState) return;
    var now = Date.now();
    var el = (now - loadState.t0) / 1000;
    var hasCanvas = false;
    var bootReady = false;
    try {
      var doc = childDoc();
      if (doc && loadState.frameSet && doc !== loadState.staleDoc) {
        hasCanvas = !!(doc.querySelector && doc.querySelector("canvas"));
        // The game has its own boot screen (#loading_screen); it gets .is-ready once the game screen is up.
        var boot = doc.getElementById && doc.getElementById("loading_screen");
        bootReady = !!(boot && boot.classList && boot.classList.contains("is-ready"));
      }
    } catch (e) {}
    if (hasCanvas && !loadState.canvasAt) loadState.canvasAt = now;
    loadingText(loadingTimer, mmss(el));

    // Game screen is up (first-time players see the profile screen, returning players connect): hand over.
    if (loadState.wsOpen || bootReady) {
      loadingText(loadingStatus, loadState.wsOpen ? "Connected. Entering the world\u2026" : "Ready!");
      loadingText(loadingHint, "");
      if (!loadState.openAt) loadState.openAt = now;
      if (now - loadState.openAt > 700) loadingStop();
      return;
    }
    if (el > 300) { loadingStop(); return; }
    if (el > 90) {
      loadingText(loadingStatus, "Still loading\u2026 If nothing happens, press Try again.");
      loadingText(loadingHint, "A slow connection can make the first load take a few minutes.");
      if (loadingRefresh) {
        loadingRefresh.hidden = false;
        var tryLab = loadingRefresh.querySelector("[data-label]");
        if (tryLab) tryLab.textContent = "Try again";
      }
      return;
    }
    if (!loadState.frameSet) {
      loadingText(loadingStatus, "Loading Catharsis\u2026");
      loadingText(loadingHint, isPhonePlay()
        ? "The game is large. Close other tabs first so the phone has enough memory."
        : HINTS_DOWNLOAD[0]);
    } else if (!loadState.frameLoaded) {
      loadingText(loadingStatus, loadState.reconnect ? "Connecting to the server\u2026" : "Downloading the game\u2026");
      loadingText(loadingHint, loadState.reconnect ? "" : HINTS_DOWNLOAD[Math.floor(el / 9) % HINTS_DOWNLOAD.length]);
    } else if (!loadState.wsSeen) {
      loadingText(loadingStatus, "Starting the game\u2026");
      loadingText(loadingHint, "Getting everything ready. This takes a few seconds.");
      // If the game never reports ready (client changed), do not cover it forever once its canvas is up.
      if (loadState.canvasAt && now - loadState.canvasAt > 25000) loadingStop();
    } else {
      loadingText(loadingStatus, "Connecting to the server\u2026");
      loadingText(loadingHint, "Almost there.");
    }
  }

  function loadingBegin() {
    if (!loadingBox || loadState) return;
    loadState = { t0: Date.now(), frameSet: false, frameLoaded: false, wsSeen: false, wsOpen: false,
      openAt: 0, canvasAt: 0, hookedDoc: null, staleDoc: null, reconnect: false, tick: 0, hook: 0 };
    if (loadingRefresh) loadingRefresh.hidden = true;
    loadingBox.classList.add("is-on");
    loadState.tick = window.setInterval(loadingTick, 250);
    loadingTick();
  }

  function loadingFrameStarted(isReconnect) {
    if (isReconnect) {
      loadingStop();
      loadingBegin();
    }
    if (!loadState) return;
    // The previous game document stays in the frame until the new one commits; ignore it.
    loadState.staleDoc = childDoc();
    loadState.frameSet = true;
    loadState.frameLoaded = false;
    loadState.wsSeen = false;
    loadState.wsOpen = false;
    loadState.hookedDoc = null;
    loadState.openAt = 0;
    loadState.canvasAt = 0;
    loadState.reconnect = !!isReconnect;
    window.clearInterval(loadState.hook);
    loadState.hook = window.setInterval(hookSocket, 40);
    loadingTick();
  }

  function loadingFrameLoaded() {
    if (!loadState || !loadState.frameSet) return;
    loadState.frameLoaded = true;
    hookSocket();
    loadingTick();
  }

  function isPhonePlay() {
    var ua = navigator.userAgent || "";
    if (/iPhone|iPad|iPod|Android/i.test(ua)) return true;
    try {
      if ((navigator.maxTouchPoints || 0) > 1 && /Macintosh/.test(ua)) return true;
    } catch (e) {}
    try {
      return !!(window.matchMedia
        && window.matchMedia("(pointer: coarse)").matches
        && window.matchMedia("(hover: none)").matches);
    } catch (e2) {
      return false;
    }
  }

  function clientSrc(reconnect) {
    var q = "join=" + encodeURIComponent(joinAddress);
    if (reconnect) q += "&r=" + Date.now();
    // Official client knobs: fewer Wasm isolates and a lower pixel ratio on phones.
    if (isPhonePlay()) q += "&device=mobile-low&singlethread&chunkunload=capped";
    return "/client/index.html?" + q;
  }

  var BOOT_KEY = "catharsis-boot";
  function bootMark(state) {
    try { sessionStorage.setItem(BOOT_KEY, JSON.stringify({ t: Date.now(), state: state })); } catch (e) {}
  }
  function bootRead() {
    try { return JSON.parse(sessionStorage.getItem(BOOT_KEY) || "null"); } catch (e) { return null; }
  }
  function pageWasReloaded() {
    try {
      var entries = performance.getEntriesByType && performance.getEntriesByType("navigation");
      if (entries && entries[0] && entries[0].type) return entries[0].type === "reload";
      if (performance.navigation) return performance.navigation.type === 1;
    } catch (e) {}
    return false;
  }
  // A phone tab that dies mid-load is often restored with #play, which used to start the
  // 57 MB client again immediately and loop. Hold auto-start and ask for a tap instead.
  function shouldHoldAutoStart() {
    var prev = bootRead();
    var recent = prev && prev.state && prev.state !== "ok" && (Date.now() - prev.t) < 5 * 60 * 1000;
    if (pageWasReloaded() && (recent || isPhonePlay())) return true;
    if (recent && isPhonePlay()) return true;
    return false;
  }
  function showInterrupted() {
    if (loadingBox) {
      loadingBox.classList.add("is-on");
      loadingText(loadingStatus, "The page was interrupted before the game finished starting.");
      loadingText(loadingHint, "On a phone this is often the browser running out of memory. Close other tabs, then press Play to try again.");
      loadingText(loadingTimer, "");
      if (loadingRefresh) {
        loadingRefresh.hidden = false;
        var lab = loadingRefresh.querySelector("[data-label]");
        if (lab) lab.textContent = "Play";
      }
    }
    if (stage) stage.scrollIntoView({ behavior: "auto", block: "center" });
  }

  function retryGame() {
    if (loadingRefresh) loadingRefresh.hidden = true;
    if (started && frame) {
      frame.src = clientSrc(true);
      loadingFrameStarted(true);
      bootMark("starting");
      grab();
      return;
    }
    startGame({ force: true });
  }

  if (loadingRefresh) {
    loadingRefresh.addEventListener("click", function () { retryGame(); });
  }

  // ---- Faucet window (Booster holders): the game sends the purse address in a short chat line; the page opens the
  // official Somnia faucet and the player presses Send 1 STT themselves. Nothing is submitted from here.
  var faucetBox = document.querySelector("[data-faucet]");
  var faucetFrame = document.querySelector("[data-faucet-frame]");
  var faucetAddr = document.querySelector("[data-faucet-addr]");
  var faucetNote = document.querySelector("[data-faucet-note]");
  var faucetCopy = document.querySelector("[data-faucet-copy]");
  var faucetClose = document.querySelector("[data-faucet-close]");
  var FAUCET_MARK = "cathfaucet:";

  function faucetOpen() {
    return !!(faucetBox && !faucetBox.hidden);
  }

  function faucetSay(text) {
    if (faucetNote) faucetNote.textContent = text || "";
  }

  function faucetCopyAddress(addr) {
    if (!navigator.clipboard || !navigator.clipboard.writeText) return Promise.reject(new Error("no clipboard"));
    return navigator.clipboard.writeText(addr);
  }

  function showFaucet(addr) {
    if (!faucetBox || !faucetFrame || !faucetAddr || faucetOpen()) return;
    if (!/^0x[0-9a-fA-F]{40}$/.test(addr)) return;
    faucetBox.setAttribute("data-addr", addr);
    faucetAddr.textContent = addr;
    faucetSay("");
    // The faucet cannot be filled in from a link, so the address is copied (or copy it with the button).
    faucetCopyAddress(addr).then(function () {
      faucetSay("Address copied. Paste it into the faucet.");
    }, function () {
      faucetSay("Press Copy address, then paste it into the faucet.");
    });
    try { if (document.pointerLockElement && document.exitPointerLock) document.exitPointerLock(); } catch (e) {}
    try {
      var doc = childDoc();
      if (doc && doc.pointerLockElement && doc.exitPointerLock) doc.exitPointerLock();
    } catch (e) {}
    faucetFrame.src = "https://explorer.testnet.somnia.network/faucet";
    faucetBox.hidden = false;
    faucetBox.classList.add("is-on");
  }

  function hideFaucet() {
    if (!faucetBox) return;
    faucetBox.classList.remove("is-on");
    faucetBox.hidden = true;
    if (faucetFrame) faucetFrame.src = "about:blank";
    window.setTimeout(grab, 0);
  }

  function faucetFromString(s) {
    if (!s) return "";
    var at = s.indexOf(FAUCET_MARK);
    if (at < 0) return "";
    var addr = s.substr(at + FAUCET_MARK.length, 42);
    return /^0x[0-9a-fA-F]{40}$/.test(addr) ? addr : "";
  }

  function faucetFromFrame(u8, step) {
    if (!u8) return "";
    var m = FAUCET_MARK;
    var n = m.length;
    step = step || 1;
    var last = u8.length - (step === 2 ? n * 2 + 42 * 2 : n + 42);
    for (var i = 0; i <= last; i++) {
      if (u8[i] !== 99) continue;
      var ok = true;
      if (step === 1) {
        for (var j = 1; j < n; j++) {
          if (u8[i + j] !== m.charCodeAt(j)) { ok = false; break; }
        }
        if (!ok) continue;
        var addr = "";
        for (var k = 0; k < 42; k++) addr += String.fromCharCode(u8[i + n + k]);
        if (/^0x[0-9a-fA-F]{40}$/.test(addr)) return addr;
      } else {
        for (var j2 = 0; j2 < n; j2++) {
          if (u8[i + j2 * 2] !== m.charCodeAt(j2) || u8[i + j2 * 2 + 1] !== 0) { ok = false; break; }
        }
        if (!ok) continue;
        var addr2 = "";
        var base = i + n * 2;
        for (var k2 = 0; k2 < 42; k2++) {
          if (u8[base + k2 * 2 + 1] !== 0) { ok = false; break; }
          addr2 += String.fromCharCode(u8[base + k2 * 2]);
        }
        if (ok && /^0x[0-9a-fA-F]{40}$/.test(addr2)) return addr2;
      }
    }
    return "";
  }

  function faucetFromBytes(u8) {
    return faucetFromFrame(u8, 1) || faucetFromFrame(u8, 2);
  }

  function onGameSocketData(d) {
    if (!d) return;
    if (typeof d === "string") {
      var fromText = faucetFromString(d);
      if (fromText) showFaucet(fromText);
      return;
    }
    var kind = Object.prototype.toString.call(d);
    function after(u8) {
      var found = faucetFromBytes(u8);
      if (found) {
        showFaucet(found);
        return;
      }
      if (u8.length >= 2 && u8[0] === 0x78 && typeof DecompressionStream !== "undefined") {
        try {
          var ab = u8.buffer.slice(u8.byteOffset, u8.byteOffset + u8.byteLength);
          new Response(new Blob([ab]).stream().pipeThrough(new DecompressionStream("deflate"))).arrayBuffer().then(function (buf) {
            var inflated = faucetFromBytes(new Uint8Array(buf));
            if (inflated) showFaucet(inflated);
          }, function () {});
        } catch (e) {}
      }
    }
    if (kind === "[object ArrayBuffer]") {
      if (d.byteLength > 2 * 1024 * 1024) return;
      after(new Uint8Array(d));
    } else if (kind === "[object Blob]" && typeof d.arrayBuffer === "function") {
      if (d.size > 2 * 1024 * 1024) return;
      d.arrayBuffer().then(function (buf) { after(new Uint8Array(buf)); }, function () {});
    }
  }

  function onGameSocketMessage(ev) {
    onGameSocketData(ev && ev.data);
  }

  // Parent-side backup wrap (the early hook in the client page is the one that wins the race).
  function hookFaucetSocket() {
    if (!frame || !faucetBox) return;
    try {
      var win = frame.contentWindow;
      if (!win || !win.location || win.location.pathname.indexOf("/client/") !== 0) return;
      installGameSocketHook(win);
    } catch (e) {}
  }

  if (faucetBox) {
    if (faucetClose) faucetClose.addEventListener("click", hideFaucet);
    if (faucetCopy) {
      faucetCopy.addEventListener("click", function () {
        var addr = faucetBox.getAttribute("data-addr") || "";
        faucetCopyAddress(addr).then(function () {
          faucetSay("Address copied. Paste it into the faucet.");
        }, function () {
          faucetSay("Could not copy. Select the address above and copy it.");
        });
      });
    }
    faucetBox.addEventListener("keydown", function (e) {
      if (e.key === "Escape") hideFaucet();
    });
    window.setInterval(hookFaucetSocket, 100);
    window.addEventListener("message", function (event) {
      if (event.origin !== location.origin) return;
      if (frame && event.source && event.source !== frame.contentWindow) return;
      if (!event.data || event.data.type !== "catharsis:faucet") return;
      showFaucet(String(event.data.addr || ""));
    });
  }

  function startGame(opts) {
    if (!stage || !frame) return;
    if (!(opts && opts.force) && !started && !queued && shouldHoldAutoStart()) {
      showInterrupted();
      return;
    }
    loadingBegin();
    if (!joinReady) {
      queued = true;
      return;
    }
    if (!started) {
      started = true;
      var buttons = document.querySelectorAll("[data-launch]");
      for (var i = 0; i < buttons.length; i++) {
        buttons[i].setAttribute("aria-busy", "true");
        buttons[i].disabled = true;
        var label = buttons[i].querySelector("[data-label]");
        if (label) label.textContent = "Opening";
      }
      frame.addEventListener("load", function () {
        loadingFrameLoaded();
        if (reconnectBtn) {
          reconnectBtn.disabled = false;
          reconnectBtn.removeAttribute("aria-busy");
          var rLabel = reconnectBtn.querySelector("[data-label]");
          if (rLabel) rLabel.textContent = "Reconnect";
        }
        bindFrame();
        grab();
      });
      if (reconnectBtn) {
        reconnectBtn.addEventListener("click", function () {
          if (!frame) return;
          reconnectBtn.disabled = true;
          reconnectBtn.setAttribute("aria-busy", "true");
          var rLabel = reconnectBtn.querySelector("[data-label]");
          if (rLabel) rLabel.textContent = "Reconnecting";
          if (disconnectBox) {
            disconnectBox.classList.remove("is-on");
            disconnectBox.hidden = true;
          }
          frame.src = clientSrc(true);
          loadingFrameStarted(true);
          bootMark("starting");
          grab();
        });
      }
      window.addEventListener("message", function (event) {
        if (event.origin !== location.origin || !frame || event.source !== frame.contentWindow) return;
        if (!event.data || event.data.type !== "catharsis:disconnected") return;
        loadingStop();
        bootMark("disconnected");
        if (!disconnectBox) return;
        var reason = String(event.data.reason || "").trim();
        if (disconnectReason) disconnectReason.textContent = reason || "Connection to the world closed.";
        disconnectBox.hidden = false;
        disconnectBox.classList.add("is-on");
        try { if (document.pointerLockElement && document.exitPointerLock) document.exitPointerLock(); } catch (e) {}
        try {
          var doc = childDoc();
          if (doc && doc.pointerLockElement && doc.exitPointerLock) doc.exitPointerLock();
        } catch (e) {}
      });
      frame.src = clientSrc(false);
      loadingFrameStarted(false);
      bootMark("starting");
      stage.classList.add("is-live");
      releaseLauncherFocus();
    }
    if (location.hash !== "#play") history.replaceState(null, "", "#play");
    stage.scrollIntoView({ behavior: reduced ? "auto" : "smooth", block: "center" });
  }

  document.addEventListener("click", function (event) {
    var launch = event.target.closest("[data-launch]");
    if (!launch) return;
    event.preventDefault();
    startGame({ force: true });
  });
  window.addEventListener("hashchange", function () {
    if (location.hash === "#play") startGame({ force: true });
  });

  var boundDoc = null;

  function editable(node) {
    if (!node || !node.tagName) return false;
    var tag = node.tagName;
    return tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || node.isContentEditable;
  }

  function releaseLauncherFocus() {
    try {
      var active = document.activeElement;
      if (active && active.hasAttribute && active.hasAttribute("data-launch")) active.blur();
    } catch (e) {}
  }

  function childDoc() {
    try { return frame && frame.contentDocument; } catch (e) { return null; }
  }

  function childLocked() {
    var doc = childDoc();
    return !!(doc && doc.pointerLockElement);
  }

  function grab(event) {
    var doc = childDoc();
    if (!doc) return;
    if (event && editable(event.target)) return;
    var target = doc.querySelector("canvas") || doc.getElementById("game_frame");
    if (!target) return;
    if (target.tabIndex < 0) target.tabIndex = 0;
    try { target.focus({ preventScroll: true }); }
    catch (e) { try { target.focus(); } catch (e2) {} }
    try { if (frame.contentWindow) frame.contentWindow.focus(); } catch (e) {}
  }

  function onLock() {
    var doc = childDoc();
    var on = !!(doc && doc.pointerLockElement);
    document.documentElement.classList.toggle("is-grabbed", on);
    if (on && doc && !doc.hasFocus()) grab();
  }

  function bindFrame() {
    var doc = childDoc();
    if (!doc || doc === boundDoc) return;
    boundDoc = doc;
    doc.addEventListener("pointerdown", grab, true);
    doc.addEventListener("mousedown", grab, true);
    doc.addEventListener("pointerlockchange", onLock, true);
    var view = frame.contentWindow;
    if (view) {
      view.addEventListener("keydown", onGameKey, true);
      view.addEventListener("keyup", onGameKey, true);
      view.addEventListener("wheel", onGameWheel, { capture: true, passive: false });
    }
  }

  function forwardKey(type, e) {
    var view = frame && frame.contentWindow;
    if (!view || !view.document) return;
    var ev;
    try {
      ev = new view.KeyboardEvent(type, {
        // view = the game window, so fromGame() sees this copy and it is not forwarded again (loop).
        view: view,
        key: e.key,
        code: e.code,
        location: e.location,
        repeat: e.repeat,
        shiftKey: e.shiftKey,
        ctrlKey: e.ctrlKey,
        altKey: e.altKey,
        metaKey: e.metaKey,
        bubbles: true,
        cancelable: true
      });
      var vals = { keyCode: e.keyCode, which: e.which, charCode: e.charCode };
      Object.keys(vals).forEach(function (name) {
        var value = vals[name];
        Object.defineProperty(ev, name, { configurable: true, get: function () { return value; } });
      });
    } catch (err) {
      return;
    }
    var target = view.document.querySelector("canvas") || view.document.getElementById("game_frame") || view;
    try { target.dispatchEvent(ev); } catch (err) {}
  }

  function playing() {
    return !!(started && stage && stage.classList.contains("is-live") && (!disconnectBox || disconnectBox.hidden) && !faucetOpen());
  }

  function fromGame(e) {
    return !!(frame && frame.contentWindow && e.view === frame.contentWindow);
  }

  function gameOwnsKey(e) {
    if (!playing()) return false;
    // Ctrl alone still reaches the game: it is sprint, and Ctrl+Q (drop the stack) needs the game to see it held.
    if ((e.metaKey || e.ctrlKey || e.altKey) && e.key !== "Control") return false;
    if (editable(e.target)) return false;
    if (fromGame(e) || childLocked()) return true;
    if (e.target === frame || document.activeElement === frame) return true;
    return false;
  }

  function gameShouldHear(e) {
    if (!playing()) return false;
    if (fromGame(e)) return !editable(e.target);
    if (editable(e.target)) return false;
    if (childLocked() || document.activeElement === frame) return true;
    try {
      if (frame.contentDocument && frame.contentDocument.hasFocus()) return true;
    } catch (err) {}
    var active = document.activeElement;
    return !active || active === document.body || active === document.documentElement;
  }

  // Ctrl is sprint, so Ctrl+W is "walk" and also "close tab".
  // The same chord family reloads, opens a tab, or leaves the page.
  function fatalShortcut(e) {
    var code = e.code || "";
    var key = (e.key || "").toLowerCase();
    if (e.altKey && !e.ctrlKey && !e.metaKey && (code === "F4" || key === "f4")) return true;
    if (e.altKey && !e.ctrlKey && !e.metaKey && (code === "ArrowLeft" || code === "ArrowRight" || code === "KeyD")) return true;
    if (!e.ctrlKey && !e.metaKey && (code === "F5" || key === "f5")) return true;
    if (!e.ctrlKey && !e.metaKey && !e.altKey && code === "Backspace" && !editable(e.target)) return true;
    if (!(e.ctrlKey || e.metaKey) || e.altKey) return false;
    if (code === "KeyW" || code === "KeyR" || code === "KeyT" || code === "KeyN" || code === "KeyQ" || code === "F4") return true;
    return key === "w" || key === "r" || key === "t" || key === "n" || key === "q" || key === "f4";
  }

  function chromeShortcut(e) {
    if (!(e.ctrlKey || e.metaKey) || e.altKey) return false;
    var code = e.code || "";
    var key = e.key || "";
    if (code === "KeyA" || code === "KeyD" || code === "KeyE" || code === "KeyF" || code === "KeyG" || code === "KeyH" || code === "KeyJ" || code === "KeyK" || code === "KeyL" || code === "KeyO" || code === "KeyP" || code === "KeyS" || code === "KeyU") return true;
    if (code === "Tab" || code === "PageUp" || code === "PageDown") return true;
    if (code === "Equal" || code === "Minus" || code === "Digit0" || code === "NumpadAdd" || code === "NumpadSubtract") return true;
    return key === "+" || key === "-" || key === "_" || key === "=" || key === "0";
  }

  // F1 (browser help), F12 and Ctrl+Shift+I/J/C (devtools). F3/F11 stay with the game.
  function devtoolsShortcut(e) {
    var code = e.code || "";
    var key = (e.key || "").toLowerCase();
    if (!e.ctrlKey && !e.metaKey && !e.altKey && (code === "F1" || key === "f1" || code === "F12" || key === "f12")) return true;
    if ((e.ctrlKey || e.metaKey) && e.shiftKey && !e.altKey && (code === "KeyI" || code === "KeyJ" || code === "KeyC" || key === "i" || key === "j" || key === "c")) return true;
    return false;
  }

  function onGameWheel(e) {
    if (!playing()) return;
    if (!(e.ctrlKey || e.metaKey)) return;
    e.preventDefault();
  }

  var lockedKeys = [
    "KeyW", "KeyR", "KeyT", "KeyN", "KeyQ", "KeyS", "KeyP", "KeyF", "KeyD", "KeyH", "KeyJ", "KeyU", "KeyI", "KeyC",
    "F1", "F4", "F5", "F11", "F12",
    "Digit0", "Equal", "Minus", "NumpadAdd", "NumpadSubtract",
    "ArrowLeft", "ArrowRight", "Backspace", "Tab", "PageUp", "PageDown"
  ];

  function lockKeys() {
    try {
      if (!playing() || !document.fullscreenElement) return;
      if (navigator.keyboard && navigator.keyboard.lock) {
        navigator.keyboard.lock(lockedKeys);
      }
    } catch (err) {}
  }

  function unlockKeys() {
    try {
      if (navigator.keyboard && navigator.keyboard.unlock) navigator.keyboard.unlock();
    } catch (err) {}
  }

  var holdClose = false;

  function closeChord(e) {
    var code = e.code || "";
    var key = (e.key || "").toLowerCase();
    if (e.altKey) return false;
    if (!(e.ctrlKey || e.metaKey)) return false;
    return code === "KeyW" || key === "w" || code === "F4" || key === "f4";
  }

  window.addEventListener("beforeunload", function (e) {
    if (!holdClose) return;
    e.preventDefault();
    e.returnValue = "";
  });

  function onGameKey(e) {
    if (closeChord(e)) {
      holdClose = e.type === "keydown";
      e.preventDefault();
      e.stopPropagation();
      if (playing() && gameShouldHear(e) && !fromGame(e)) forwardKey(e.type, e);
      return;
    }
    if (playing() && (fatalShortcut(e) || devtoolsShortcut(e))) {
      e.preventDefault();
      if (gameShouldHear(e) && !fromGame(e)) forwardKey(e.type, e);
      return;
    }
    if (gameShouldHear(e) && chromeShortcut(e)) {
      e.preventDefault();
      if (!fromGame(e)) forwardKey(e.type, e);
      return;
    }
    if (!gameOwnsKey(e) || fromGame(e)) return;
    if (e.type === "keydown" && e.key !== "Escape") e.preventDefault();
    forwardKey(e.type, e);
    var doc = childDoc();
    if (doc && !doc.hasFocus()) grab();
  }
  window.addEventListener("keydown", onGameKey, true);
  window.addEventListener("keyup", onGameKey, true);
  window.addEventListener("wheel", onGameWheel, { capture: true, passive: false });

  var full = document.querySelector("[data-fullscreen]");
  if (full && stage) {
    var syncFull = function () {
      var on = document.fullscreenElement === stage;
      full.textContent = on ? "Exit full screen" : "Full screen";
      full.setAttribute("aria-pressed", on ? "true" : "false");
      if (on) lockKeys();
      else unlockKeys();
    };
    full.addEventListener("click", function () {
      if (document.fullscreenElement === stage) {
        document.exitFullscreen();
      } else {
        var req = stage.requestFullscreen();
        if (req && req.then) req.then(lockKeys).catch(function () {});
        else window.setTimeout(lockKeys, 0);
      }
      window.setTimeout(grab, 0);
    });
    document.addEventListener("fullscreenchange", syncFull);
  }

  fetch("/api/join", { headers: { Accept: "application/json" } })
    .then(function (response) { return response.json(); })
    .then(function (info) {
      if (info && info.join) joinAddress = info.join;
      joinReady = true;
      paintStatus(!!info.online, info.online ? "World is online" : "World is offline");
      if (queued) startGame({ force: true });
      else if (location.hash === "#play") startGame();
    })
    .catch(function () {
      joinReady = true;
      paintStatus(false, "Could not check the world");
      if (queued) startGame({ force: true });
      else if (location.hash === "#play") startGame();
    });

  document.addEventListener("click", function (event) {
    var node = event.target.closest("[data-copy]");
    if (!node || !navigator.clipboard) return;
    var text = node.getAttribute("data-copy");
    var label = node.getAttribute("data-label");
    if (!label) {
      label = node.textContent;
      node.setAttribute("data-label", label);
    }
    navigator.clipboard.writeText(text).then(function () {
      node.textContent = "Copied";
      window.setTimeout(function () { node.textContent = label; }, 1200);
    });
  });

  function showPane(button) {
    var mega = button.closest(".mega");
    if (!mega) return;
    var id = button.getAttribute("data-mega");
    var buttons = mega.querySelectorAll("[data-mega]");
    var panes = mega.querySelectorAll("[data-pane]");
    var i;
    for (i = 0; i < buttons.length; i++) {
      var on = buttons[i] === button;
      buttons[i].classList.toggle("is-on", on);
      buttons[i].setAttribute("aria-selected", on ? "true" : "false");
    }
    for (i = 0; i < panes.length; i++) {
      panes[i].classList.toggle("is-on", panes[i].getAttribute("data-pane") === id);
    }
  }
  var megas = document.querySelectorAll("[data-mega]");
  for (var m = 0; m < megas.length; m++) {
    megas[m].addEventListener("mouseenter", function (event) { showPane(event.currentTarget); });
    megas[m].addEventListener("focus", function (event) { showPane(event.currentTarget); });
    megas[m].addEventListener("click", function (event) {
      event.preventDefault();
      showPane(event.currentTarget);
    });
  }

  var track = document.querySelector("[data-news-track]");
  if (track) {
    var newsIndex = 0;
    var newsWindow = track.parentElement;
    var newsTimer = 0;
    function newsEsc(value) {
      return String(value == null ? "" : value).replace(/[&<>"']/g, function (ch) {
        return { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[ch];
      });
    }
    function newsLayout() {
      var cards = track.children;
      if (!cards.length) return;
      var gap = 16;
      var width = cards[0].getBoundingClientRect().width + gap;
      var view = newsWindow.getBoundingClientRect().width;
      var visible = Math.max(1, Math.round(view / width));
      var max = Math.max(0, cards.length - visible);
      if (newsIndex > max) newsIndex = 0;
      if (newsIndex < 0) newsIndex = max;
      track.style.transform = "translateX(" + (-newsIndex * width) + "px)";
    }
    function newsSlide(dir) {
      var cards = track.children;
      if (!cards.length) return;
      var gap = 16;
      var width = cards[0].getBoundingClientRect().width + gap;
      var view = newsWindow.getBoundingClientRect().width;
      var visible = Math.max(1, Math.round(view / width));
      var max = Math.max(0, cards.length - visible);
      newsIndex += dir;
      if (newsIndex > max) newsIndex = 0;
      if (newsIndex < 0) newsIndex = max;
      if (!reduced) {
        newsWindow.classList.remove("is-mist");
        void newsWindow.offsetWidth;
        newsWindow.classList.add("is-mist");
      }
      newsLayout();
    }
    var newsSig = "";
    function paintNews(items) {
      track.innerHTML = items.map(function (item) {
        var img = '<img src="' + newsEsc(item.image) + '" alt="">';
        var body = '<span class="news-tag">' + newsEsc(item.tag || "News") + "</span><h3>"
          + newsEsc(item.title) + "</h3><p>" + newsEsc(item.blurb) + "</p>";
        var href = item.href || "";
        if (href.charAt(0) === "/" || href.indexOf("https://") === 0) {
          var extra = href.indexOf("https://") === 0 ? ' target="_blank" rel="noreferrer"' : "";
          return '<article class="news-card"><a href="' + newsEsc(href) + '"' + extra + '>' + img + "<div>" + body + "</div></a></article>";
        }
        return '<article class="news-card">' + img + "<div>" + body + "</div></article>";
      }).join("");
      newsLayout();
    }
    function pullNews() {
      if (document.hidden) return;
      fetch("/api/news", { headers: { Accept: "application/json" }, cache: "no-store" })
        .then(function (response) { return response.json(); })
        .then(function (data) {
          var items = data.items || [];
          var next = items.map(function (item) {
            return [item.id, item.title, item.blurb, item.image, item.href].join("\t");
          }).join("\n");
          if (next === newsSig) return;
          newsSig = next;
          if (!items.length) {
            track.innerHTML = '<p class="xpl-empty">The dispatches are quiet.</p>';
            return;
          }
          paintNews(items);
        })
        .catch(function () {
          if (!track.children.length) track.innerHTML = '<p class="xpl-empty">The dispatches are quiet.</p>';
        });
    }
    pullNews();
    window.setInterval(pullNews, 20000);
    document.addEventListener("visibilitychange", function () {
      if (!document.hidden) pullNews();
    });
    try {
      var newsCast = new BroadcastChannel("catharsis-news");
      newsCast.onmessage = function () { pullNews(); };
    } catch (e) {}
    var prev = document.querySelector("[data-news='prev']");
    var next = document.querySelector("[data-news='next']");
    if (prev) prev.addEventListener("click", function () { newsSlide(-1); });
    if (next) next.addEventListener("click", function () { newsSlide(1); });
    window.addEventListener("resize", newsLayout);
    if (!reduced) {
      newsTimer = window.setInterval(function () { newsSlide(1); }, 8000);
      newsWindow.addEventListener("mouseenter", function () { window.clearInterval(newsTimer); });
      newsWindow.addEventListener("mouseleave", function () {
        window.clearInterval(newsTimer);
        newsTimer = window.setInterval(function () { newsSlide(1); }, 8000);
      });
    }
  }
})();

(function () {
  var reduced = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  if (reduced) return;
  var brand = document.querySelector("[data-eyes]");
  if (!brand) return;
  var brandPupils = brand.querySelectorAll(".pupil");
  var mouse = { x: window.innerWidth * 0.62, y: 220, on: false };

  window.addEventListener("pointermove", function (event) {
    mouse.x = event.clientX;
    mouse.y = event.clientY;
    mouse.on = !document.hidden && !document.pointerLockElement;
  }, { passive: true });
  window.addEventListener("pointerleave", function () { mouse.on = false; });
  window.addEventListener("mouseout", function (event) {
    if (!event.relatedTarget) mouse.on = false;
  });
  window.addEventListener("blur", function () { mouse.on = false; });
  document.addEventListener("visibilitychange", function () {
    if (document.hidden) mouse.on = false;
  });

  function gaze(ox, oy, tx, ty, reach) {
    var dx = tx - ox;
    var dy = ty - oy;
    var len = Math.hypot(dx, dy) || 1;
    var amount = Math.min(reach, len);
    return { x: dx / len * amount, y: dy / len * amount };
  }

  function tracker(reach) {
    var x = 0;
    var y = 0;
    return function (pupils, ox, oy, tx, ty, blink) {
      var shift = gaze(ox, oy, tx, ty, reach);
      x += (shift.x - x) * 0.2;
      y += (shift.y - y) * 0.2;
      var move = "translate(-50%, -50%) translate(" + x.toFixed(2) + "px, " + y.toFixed(2) + "px) scaleY(" + blink.toFixed(3) + ")";
      for (var i = 0; i < pupils.length; i++) pupils[i].style.transform = move;
    };
  }

  var lookBrand = tracker(14);

  function blinkOf(now) {
    var beat = now % 4800;
    if (beat < 4460) return 1;
    var p = (beat - 4460) / 340;
    return 0.2 + 0.8 * Math.abs(Math.cos(p * Math.PI));
  }

  function frame(now) {
    var aimX = mouse.x;
    var aimY = mouse.y;
    if (!mouse.on) {
      var box = brand.getBoundingClientRect();
      aimX = box.left + box.width / 2 + Math.cos(now / 1400) * 160;
      aimY = box.top + box.height / 2 + 80 + Math.sin(now / 1400) * 40;
    }
    var home = brand.getBoundingClientRect();
    lookBrand(brandPupils, home.left + home.width / 2, home.top + home.height / 2, aimX, aimY, blinkOf(now));
    window.requestAnimationFrame(frame);
  }
  window.requestAnimationFrame(frame);
})();

// ---- Donate easter egg: a real SOMI transfer to the donate address (checked on Somnia mainnet, chain 5031)
// unlocks throws: floor(amount / 5), so 5 SOMI is one throw, 10 is two. Axe or tomato, each click uses one.
// The axe follows the cursor and, on click, flies into the face and sticks, with cracks at the impact.
(function () {
  var open = document.querySelector("[data-tip-open]");
  var form = document.querySelector("[data-tip-form]");
  var arms = document.querySelector("[data-tip-arms]");
  var target = document.querySelector("[data-tip-target]");
  var face = document.querySelector("[data-tip-face]");
  if (!open || !form || !arms || !target || !face) return;
  var KEY = "catharsis-tip";
  var AXE_SRC = "/img/tip-axe.png?v=20261202-tip3";
  var TOM_SRC = "/img/tip-tomato.png?v=20261202-tip3";
  // Blade leads up-right in the PNG; handle sits down-left. Shaft angle is used so the blade points at the face.
  var SHAFT = -46;
  var BLADE_ORIGIN = "90% 28%";
  var GRIP = { x: 0.38, y: 0.62 };
  var AXE_W = 124;
  var TOM_W = 46;
  var msg = form.querySelector("[data-tip-msg]");
  var input = form.querySelector("input");
  var leftEl = arms.querySelector("[data-tip-left]");
  var more = arms.querySelector("[data-tip-more]");
  var reduced = window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  var fine = window.matchMedia && window.matchMedia("(pointer: fine)").matches;
  var saved = null;
  var armed = null;
  var flying = false;
  var hand = null;
  var ptr = { x: 0, y: 0 };
  var t3 = null;
  var t3State = "idle";
  try { saved = JSON.parse(localStorage.getItem(KEY) || "null"); } catch (e) { saved = null; }
  if (saved && saved.token && saved.left == null) {
    saved.throws = saved.throws || 1;
    saved.left = saved.throws;
    persist();
  }


  // The 3D throw (WebGL, built from website/tip3d) loads on first use. Without it the flat 2D throw below still works.
  function load3d(then) {
    if (t3) { then(); return; }
    if (t3State === "failed") return;
    if (t3State === "loading") return;
    t3State = "loading";
    var sc = document.createElement("script");
    sc.src = "/js/tip3d.js?v=20261202-tip3";
    sc.async = true;
    sc.onload = function () {
      try {
        var lib = window.CathTip3D;
        t3 = lib && lib.create({
          face: target,
          layer: face,
          faceImg: target.querySelector("img"),
          reduced: reduced,
          coarse: !fine
        });
      } catch (e) { t3 = null; }
      t3State = t3 ? "ready" : "failed";
      if (t3) then();
    };
    sc.onerror = function () { t3State = "failed"; };
    document.head.appendChild(sc);
  }
  function sync3d() {
    if (!t3) return;
    if (armed) {
      t3.arm(armed, ptr.x, ptr.y, fine);
      if (hand) hand.hidden = true;
    } else t3.disarm();
  }

  function persist() {
    try { localStorage.setItem(KEY, JSON.stringify(saved)); } catch (e) {}
  }
  function left() { return (saved && saved.left) || 0; }
  function knownHashes() {
    var list = [];
    if (!saved) return list;
    if (saved.hash) list.push(String(saved.hash).toLowerCase());
    if (saved.hashes) {
      for (var i = 0; i < saved.hashes.length; i++) {
        var h = String(saved.hashes[i] || "").toLowerCase();
        if (h && list.indexOf(h) < 0) list.push(h);
      }
    }
    return list;
  }
  function showForm() {
    form.hidden = false;
    if (msg) msg.textContent = "";
    if (input) { input.focus(); }
  }
  function paintLeft() {
    if (!leftEl) return;
    var n = left();
    leftEl.textContent = n <= 0 ? "No throws left." : n === 1 ? "1 throw left" : n + " throws left";
    var buttons = arms.querySelectorAll("[data-throw]");
    for (var i = 0; i < buttons.length; i++) buttons[i].disabled = n <= 0;
  }
  function unlock() {
    arms.hidden = false;
    form.hidden = left() > 0;
    open.textContent = "Throw something";
    open.setAttribute("aria-expanded", "true");
    paintLeft();
  }
  function preload() {
    [AXE_SRC, TOM_SRC].forEach(function (src) { var i = new Image(); i.src = src; });
  }
  if (saved && saved.token) unlock();
  preload();

  open.addEventListener("click", function () {
    if (saved && saved.token) {
      var hide = !arms.hidden;
      arms.hidden = hide;
      open.setAttribute("aria-expanded", String(!hide));
      if (hide) {
        form.hidden = true;
        disarm();
      } else if (left() <= 0) showForm();
      return;
    }
    form.hidden = !form.hidden;
    open.setAttribute("aria-expanded", String(!form.hidden));
    if (!form.hidden) input.focus();
  });
  if (more) more.addEventListener("click", function () {
    if (form.hidden) showForm();
    else form.hidden = true;
  });

  form.addEventListener("submit", function (event) {
    event.preventDefault();
    var raw = input.value.trim();
    var m = raw.match(/0x[0-9a-fA-F]{64}/);
    if (!m) { msg.textContent = "Paste the transaction hash: 0x and 64 characters."; return; }
    var h = m[0].toLowerCase();
    if (knownHashes().indexOf(h) >= 0) {
      msg.textContent = "That transfer already unlocked its throws.";
      return;
    }
    msg.textContent = "Checking Somnia mainnet...";
    fetch("/api/tip", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ hash: m[0] }) })
      .then(function (r) { return r.json().then(function (j) { return { ok: r.ok, j: j }; }); })
      .then(function (res) {
        if (!res.ok || !res.j.ok) { msg.textContent = (res.j && res.j.error) || "That did not work."; return; }
        if (knownHashes().indexOf(h) >= 0) {
          msg.textContent = "That transfer already unlocked its throws.";
          return;
        }
        var n = Math.max(1, Math.min(200, Number(res.j.throws) || 1));
        var hashes = knownHashes();
        hashes.push(h);
        var remain = Math.min(200, ((saved && saved.left) || 0) + n);
        saved = { hash: h, token: res.j.token, throws: n, left: remain, hashes: hashes };
        persist();
        input.value = "";
        msg.textContent = "";
        unlock();
      })
      .catch(function () { msg.textContent = "The check is not answering. Try again later."; });
  });

  function faceBox() { return target.getBoundingClientRect(); }
  function faceCenter() {
    var b = faceBox();
    return { x: b.left + b.width / 2, y: b.top + b.height / 2, r: Math.min(b.width, b.height) / 2 };
  }
  function aimRot(x, y) {
    var c = faceCenter();
    return Math.atan2(c.y - y, c.x - x) * 180 / Math.PI - SHAFT;
  }
  function ensureHand() {
    if (hand) return hand;
    hand = document.createElement("img");
    hand.className = "tip-hand";
    hand.alt = "";
    hand.hidden = true;
    document.body.appendChild(hand);
    return hand;
  }
  function placeHand(x, y, rot, kind) {
    var el = ensureHand();
    var w = kind === "tomato" ? TOM_W : AXE_W;
    var gx = kind === "tomato" ? 0.5 : GRIP.x;
    var gy = kind === "tomato" ? 0.5 : GRIP.y;
    el.width = w;
    el.style.width = w + "px";
    el.style.transformOrigin = (gx * 100) + "% " + (gy * 100) + "%";
    el.style.transform = "translate(" + (x - w * gx) + "px," + (y - w * (el.naturalHeight ? el.naturalHeight / el.naturalWidth : 0.96) * gy) + "px) rotate(" + rot + "deg)";
  }
  function arm(kind) {
    if (left() <= 0) return;
    if (armed === kind) { disarm(); return; }
    armed = kind;
    document.body.classList.add("tip-aiming");
    document.body.classList.toggle("tip-aim-axe", kind === "axe");
    document.body.classList.toggle("tip-aim-tomato", kind === "tomato");
    var el = ensureHand();
    el.src = kind === "axe" ? AXE_SRC : TOM_SRC;
    el.className = "tip-hand tip-hand-" + kind;
    el.hidden = !fine || !!t3;
    if (fine && !t3) placeHand(ptr.x, ptr.y, kind === "axe" ? aimRot(ptr.x, ptr.y) : 0, kind);
    if (t3) sync3d(); else load3d(function () { if (armed) { sync3d(); } });
    var buttons = arms.querySelectorAll("[data-throw]");
    for (var i = 0; i < buttons.length; i++) buttons[i].classList.toggle("is-on", buttons[i].getAttribute("data-throw") === kind);
    if (leftEl) leftEl.textContent = (left() === 1 ? "1 throw left" : left() + " throws left") + (fine ? ". Aim, then click." : ". Then tap the face.");
  }
  function disarm() {
    armed = null;
    document.body.classList.remove("tip-aiming", "tip-aim-axe", "tip-aim-tomato");
    if (hand) hand.hidden = true;
    if (t3) t3.disarm();
    var buttons = arms.querySelectorAll("[data-throw]");
    for (var i = 0; i < buttons.length; i++) buttons[i].classList.remove("is-on");
    paintLeft();
  }

  arms.addEventListener("click", function (event) {
    var btn = event.target.closest("[data-throw]");
    if (!btn || btn.disabled) return;
    event.preventDefault();
    arm(btn.getAttribute("data-throw"));
  });

  function onMove(event) {
    ptr.x = event.clientX;
    ptr.y = event.clientY;
    if (t3) { t3.move(ptr.x, ptr.y); return; }
    if (!armed || flying || !fine || (hand && hand.hidden)) return;
    placeHand(ptr.x, ptr.y, armed === "axe" ? aimRot(ptr.x, ptr.y) : 0, armed);
  }
  document.addEventListener("pointermove", onMove, { passive: true });
  document.addEventListener("mousemove", onMove, { passive: true });

  function hitPoint(fromX, fromY, clickX, clickY) {
    var c = faceCenter();
    var dx = clickX - c.x, dy = clickY - c.y;
    var d = Math.hypot(dx, dy);
    if (d < c.r * 0.92 && d > 2) {
      var k = Math.min(0.78, d / c.r);
      return { x: c.x + dx / d * c.r * k, y: c.y + dy / d * c.r * k };
    }
    var vx = c.x - fromX, vy = c.y - fromY;
    var len = Math.hypot(vx, vy) || 1;
    var enter = 0.28 + Math.random() * 0.3;
    return { x: c.x - vx / len * c.r * enter, y: c.y - vy / len * c.r * enter };
  }

  function consume() {
    if (!saved) return false;
    if (saved.left <= 0) return false;
    saved.left -= 1;
    persist();
    paintLeft();
    if (saved.left <= 0) showForm();
    return true;
  }

  function crackAt(px, py, w, h) {
    var ns = "http://www.w3.org/2000/svg";
    var svg = document.createElementNS(ns, "svg");
    svg.setAttribute("viewBox", "0 0 " + w + " " + h);
    svg.setAttribute("class", "tip-cracks");
    var n = 7 + Math.floor(Math.random() * 3);
    for (var i = 0; i < n; i++) {
      var ang = -Math.PI + (i / n) * Math.PI * 2 + (Math.random() - 0.5) * 0.35;
      var len = Math.min(w, h) * (0.28 + Math.random() * 0.42);
      var pts = px.toFixed(1) + "," + py.toFixed(1);
      var x = px, y = py;
      var steps = 3 + Math.floor(Math.random() * 3);
      for (var s = 1; s <= steps; s++) {
        var t = s / steps;
        x = px + Math.cos(ang) * len * t + (Math.random() - 0.5) * 7;
        y = py + Math.sin(ang) * len * t + (Math.random() - 0.5) * 7;
        pts += " " + x.toFixed(1) + "," + y.toFixed(1);
        if (s === 2 && Math.random() > 0.4) {
          var b = document.createElementNS(ns, "polyline");
          var bx = x + Math.cos(ang + 0.9) * len * 0.25;
          var by = y + Math.sin(ang + 0.9) * len * 0.25;
          b.setAttribute("points", x.toFixed(1) + "," + y.toFixed(1) + " " + bx.toFixed(1) + "," + by.toFixed(1));
          b.setAttribute("class", "tip-crack");
          svg.appendChild(b);
        }
      }
      var p = document.createElementNS(ns, "polyline");
      p.setAttribute("points", pts);
      p.setAttribute("class", "tip-crack");
      svg.appendChild(p);
    }
    face.appendChild(svg);
  }

  function impactFx(kind, hx, hy, dirX, dirY) {
    var box = faceBox();
    var lx = hx - box.left, ly = hy - box.top;
    target.style.setProperty("--jx", (dirX * 9).toFixed(1) + "px");
    target.style.setProperty("--jy", (dirY * 9).toFixed(1) + "px");
    target.classList.remove("is-hit");
    void target.offsetWidth;
    target.classList.add("is-hit");
    if (kind === "axe") crackAt(lx, ly, box.width, box.height);
    var flash = document.createElement("span");
    flash.className = "tip-flash";
    flash.style.left = lx + "px";
    flash.style.top = ly + "px";
    face.appendChild(flash);
    window.setTimeout(function () { flash.remove(); }, 280);
    var bits = kind === "axe" ? 8 : 6;
    for (var i = 0; i < bits; i++) {
      var shard = document.createElement("span");
      shard.className = kind === "axe" ? "tip-shard" : "tip-juice";
      var ang = Math.atan2(dirY, dirX) + Math.PI + (Math.random() - 0.5) * 1.6;
      var dist = 18 + Math.random() * 36;
      shard.style.left = lx + "px";
      shard.style.top = ly + "px";
      shard.style.setProperty("--sx", (Math.cos(ang) * dist).toFixed(1) + "px");
      shard.style.setProperty("--sy", (Math.sin(ang) * dist + 8).toFixed(1) + "px");
      shard.style.setProperty("--rot", (Math.random() * 180 - 90).toFixed(0) + "deg");
      face.appendChild(shard);
      (function (node) { window.setTimeout(function () { node.remove(); }, 520); })(shard);
    }
  }

  function stickAxe(hx, hy, rot) {
    var box = faceBox();
    var el = document.createElement("img");
    el.src = AXE_SRC;
    el.alt = "";
    el.className = "tip-stuck-axe";
    var w = 100, h = 100 * 402 / 420;
    el.style.width = w + "px";
    el.style.left = (hx - box.left - w * 0.9) + "px";
    el.style.top = (hy - box.top - h * 0.28) + "px";
    el.style.transformOrigin = BLADE_ORIGIN;
    el.style.transform = "rotate(" + rot + "deg) scale(0.86)";
    target.appendChild(el);
  }

  function splat(hx, hy) {
    var box = faceBox();
    var mark = document.createElement("span");
    mark.className = "tip-splat";
    mark.style.left = (hx - box.left) + "px";
    mark.style.top = (hy - box.top) + "px";
    face.appendChild(mark);
  }

  function flyTo(kind, x0, y0, hit) {
    flying = true;
    if (hand) hand.hidden = true;
    var startRot = kind === "axe" ? aimRot(x0, y0) : 0;
    var travel = Math.atan2(hit.y - y0, hit.x - x0);
    var endRot = kind === "axe" ? travel * 180 / Math.PI - SHAFT : startRot + 200;
    var dist = Math.hypot(hit.x - x0, hit.y - y0);
    var dur = reduced ? 1 : Math.min(520, Math.max(280, dist * 0.7));
    var midX = (x0 + hit.x) / 2;
    var midY = (y0 + hit.y) / 2 - Math.min(70, dist * 0.16);
    var spins = kind === "axe" ? (dist > 180 ? 360 : 180) : 140;
    var fly = document.createElement("img");
    fly.className = "tip-hand tip-fly-real tip-hand-" + kind;
    fly.src = kind === "axe" ? AXE_SRC : TOM_SRC;
    fly.alt = "";
    var w = kind === "axe" ? AXE_W : TOM_W;
    fly.style.width = w + "px";
    var ox = kind === "axe" ? 0.9 : 0.5;
    var oy = kind === "axe" ? 0.28 : 0.5;
    fly.style.transformOrigin = (ox * 100) + "% " + (oy * 100) + "%";
    document.body.appendChild(fly);
    var t0 = performance.now();
    function at(t) {
      var e = t * t * (1.35 - 0.35 * t);
      var u = 1 - e, uu = u * u, ee = e * e, ue = 2 * u * e;
      var x = uu * x0 + ue * midX + ee * hit.x;
      var y = uu * y0 + ue * midY + ee * hit.y;
      var rot = startRot + (endRot + spins - startRot) * e;
      var sc = t < 0.82 ? 1.02 + 0.1 * Math.sin(t * Math.PI) : 1.12 - (t - 0.82) / 0.18 * 0.28;
      fly.style.transform = "translate(" + (x - w * ox) + "px," + (y - w * (fly.naturalHeight ? fly.naturalHeight / fly.naturalWidth : 0.96) * oy) + "px) rotate(" + rot + "deg) scale(" + sc + ")";
    }
    function done() {
      fly.remove();
      var dirL = Math.hypot(hit.x - x0, hit.y - y0) || 1;
      var dx = (hit.x - x0) / dirL, dy = (hit.y - y0) / dirL;
      if (kind === "axe") stickAxe(hit.x, hit.y, endRot);
      else splat(hit.x, hit.y);
      impactFx(kind, hit.x, hit.y, dx, dy);
      flying = false;
      if (left() > 0 && armed && fine) {
        ensureHand().hidden = false;
        placeHand(ptr.x, ptr.y, armed === "axe" ? aimRot(ptr.x, ptr.y) : 0, armed);
      }
    }
    if (reduced) { at(1); done(); return; }
    function frame(now) {
      var t = Math.min(1, (now - t0) / dur);
      at(t);
      if (t < 1) window.requestAnimationFrame(frame);
      else done();
    }
    window.requestAnimationFrame(frame);
  }

  function startThrow(fromX, fromY, clickX, clickY) {
    if (!armed || flying || left() <= 0) return;
    var kind = armed;
    if (t3) {
      if (!consume()) return;
      flying = true;
      t3.throwAt(kind, clickX, clickY, function () {
        flying = false;
        if (armed) sync3d();
      });
      if (left() <= 0) disarm();
      return;
    }
    var startX = fromX, startY = fromY;
    if (!fine) {
      var btn = arms.querySelector('[data-throw="' + kind + '"]');
      var br = btn ? btn.getBoundingClientRect() : { left: fromX - 80, top: fromY + 80, width: 40, height: 40 };
      startX = br.left + br.width / 2;
      startY = br.top + br.height / 2;
    }
    var hit = hitPoint(startX, startY, clickX, clickY);
    if (!consume()) return;
    flyTo(kind, startX, startY, hit);
    if (left() <= 0) disarm();
  }

  document.addEventListener("pointerdown", function (event) {
    if (!armed || flying) return;
    if (event.target.closest("a, input, textarea, select, [data-copy], [data-tip-open], [data-throw]")) return;
    var onFace = event.target.closest("[data-tip-target], .hall-brand, .studio-marks");
    if (!onFace && event.pointerType !== "mouse") return;
    if (!onFace && !fine) return;
    event.preventDefault();
    startThrow(event.clientX, event.clientY, event.clientX, event.clientY);
  });
})();
