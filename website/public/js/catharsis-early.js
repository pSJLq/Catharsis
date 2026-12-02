// Runs at the top of /client/index.html (injected by the site server) so it wraps WebSocket
// before the game captures it. When a faucet marker arrives, tell the parent page. Nothing is submitted.
(function () {
  if (window.__catharsisEarlyHook) return;
  window.__catharsisEarlyHook = true;
  var MARK = "cathfaucet:";
  var MARK16 = [];
  for (var i = 0; i < MARK.length; i++) {
    MARK16.push(MARK.charCodeAt(i), 0);
  }

  function addrFrom(s, at) {
    if (at < 0 || at + MARK.length + 42 > s.length) return "";
    var addr = s.substr(at + MARK.length, 42);
    return /^0x[0-9a-fA-F]{40}$/.test(addr) ? addr : "";
  }

  function scanString(s) {
    if (!s) return "";
    return addrFrom(s, s.indexOf(MARK));
  }

  function scanBytes(u8) {
    if (!u8 || u8.length < MARK.length + 42) return "";
    var ascii = scanAscii(u8, 1);
    if (ascii) return ascii;
    return scanAscii(u8, 2);
  }

  function scanAscii(u8, step) {
    var n = MARK.length;
    var last = u8.length - (step === 2 ? n * 2 + 42 * 2 : n + 42);
    for (var i = 0; i <= last; i++) {
      if (u8[i] !== 99) continue;
      var ok = true;
      if (step === 1) {
        for (var j = 1; j < n; j++) {
          if (u8[i + j] !== MARK.charCodeAt(j)) { ok = false; break; }
        }
        if (!ok) continue;
        var addr = "";
        for (var k = 0; k < 42; k++) addr += String.fromCharCode(u8[i + n + k]);
        if (/^0x[0-9a-fA-F]{40}$/.test(addr)) return addr;
      } else {
        for (var j2 = 0; j2 < n; j2++) {
          if (u8[i + j2 * 2] !== MARK.charCodeAt(j2) || u8[i + j2 * 2 + 1] !== 0) { ok = false; break; }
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

  function tell(addr) {
    if (!addr) return;
    try {
      if (window.parent && window.parent !== window) {
        window.parent.postMessage({ type: "catharsis:faucet", addr: addr }, window.location.origin);
      }
    } catch (e) {}
  }

  function fromData(d) {
    if (!d) return;
    if (typeof d === "string") {
      tell(scanString(d));
      return;
    }
    var kind = Object.prototype.toString.call(d);
    function after(u8) {
      var found = scanBytes(u8);
      if (found) {
        tell(found);
        return;
      }
      if (u8.length >= 2 && u8[0] === 0x78 && typeof DecompressionStream !== "undefined") {
        try {
          var ab = u8.buffer.slice(u8.byteOffset, u8.byteOffset + u8.byteLength);
          new Response(new Blob([ab]).stream().pipeThrough(new DecompressionStream("deflate"))).arrayBuffer().then(function (buf) {
            tell(scanBytes(new Uint8Array(buf)));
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
    } else if (typeof d === "object" && d && d.length && typeof d !== "function") {
      try { after(d instanceof Uint8Array ? d : new Uint8Array(d)); } catch (e) {}
    }
  }

  var Orig = window.WebSocket;
  if (!Orig) return;
  var WS = function (url, protocols) {
    var sock = protocols === undefined ? new Orig(url) : new Orig(url, protocols);
    try { sock.addEventListener("message", function (ev) { fromData(ev && ev.data); }); } catch (e) {}
    return sock;
  };
  WS.prototype = Orig.prototype;
  WS.CONNECTING = Orig.CONNECTING;
  WS.OPEN = Orig.OPEN;
  WS.CLOSING = Orig.CLOSING;
  WS.CLOSED = Orig.CLOSED;
  window.WebSocket = WS;
})();
