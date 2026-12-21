// 央视 CDRM 分片解密，逻辑移植自 NestJS src/cctv/cctv-drm.service.ts
(function () {
  var PLAYER_JSON = '{"h5player":{"ver":20190904,"md5":"c7ed5a71dbe4dee1a2ba171f660ee98d","BTime":"2019-09-04-20:25:10"}}';
  var FAKE_LOC = {
    href: 'https://tv.cctv.com/live/cctv13/',
    origin: 'https://tv.cctv.com',
    protocol: 'https:',
    hostname: 'tv.cctv.com',
    host: 'tv.cctv.com',
    pathname: '/live/cctv13/',
    search: ''
  };
  var SLICE_MID_XOR_MASK = new Uint8Array([
    0xe7, 0xe1, 0x0d, 0x50, 0x28, 0x3e, 0x14, 0xff,
    0x53, 0x27, 0xc2, 0xfa, 0xbc, 0x77, 0x1d, 0x91
  ]);

  var wasmBytes = null;

  function strToBytes(s) {
    return new TextEncoder().encode(s);
  }

  function pseudoBuffer(u8) {
    if (!u8) return new Uint8Array(0);
    return new Uint8Array(u8);
  }

  function postData(url) {
    if (url && url.indexOf('/Library/H5player.json') >= 0) {
      return { status: 200, body: strToBytes(PLAYER_JSON) };
    }
    if (url && url.indexOf('cctv.wasm') >= 0 && wasmBytes) {
      return { status: 200, body: wasmBytes };
    }
    return { status: 0, body: new Uint8Array(0) };
  }

  function FakeXMLHttpRequest() {
    this.readyState = 0;
    this.status = 0;
    this.statusText = '';
    this.response = null;
    this.responseType = '';
    this.responseText = '';
    this.withCredentials = false;
    this.timeout = 0;
    this.onreadystatechange = null;
    this.onload = null;
    this._method = 'GET';
    this._url = '';
  }
  FakeXMLHttpRequest.prototype.open = function (method, url) {
    this._method = method;
    this._url = url;
    this.readyState = 1;
  };
  FakeXMLHttpRequest.prototype.setRequestHeader = function () {};
  FakeXMLHttpRequest.prototype.overrideMimeType = function () {};
  FakeXMLHttpRequest.prototype.abort = function () {};
  FakeXMLHttpRequest.prototype.getResponseHeader = function () { return null; };
  FakeXMLHttpRequest.prototype.getAllResponseHeaders = function () { return ''; };
  FakeXMLHttpRequest.prototype.send = function () {
    var res = postData(this._url);
    this.status = res.status;
    this.statusText = res.status === 200 ? 'OK' : '';
    this.readyState = 4;
    if (this.responseType === 'arraybuffer') {
      this.response = res.body.buffer.slice(res.body.byteOffset, res.body.byteOffset + res.body.byteLength);
    } else {
      this.responseText = new TextDecoder().decode(res.body);
      this.response = this.responseText;
    }
    if (typeof this.onreadystatechange === 'function') {
      this.onreadystatechange({ target: this });
    }
    if (typeof this.onload === 'function') {
      this.onload({ target: this });
    }
  };

  function installShims() {
    try { window.XMLHttpRequest = FakeXMLHttpRequest; } catch (e) { /* ignore */ }
    function makeReq(fakeDb) {
      var req = {};
      var upFn, errFn, okFn;
      Object.defineProperty(req, 'onupgradeneeded', {
        set: function (fn) { upFn = fn; },
        get: function () { return upFn; }
      });
      Object.defineProperty(req, 'onerror', {
        set: function (fn) { errFn = fn; },
        get: function () { return errFn; }
      });
      Object.defineProperty(req, 'onsuccess', {
        set: function (fn) { okFn = fn; fn({ target: { result: fakeDb } }); },
        get: function () { return okFn; }
      });
      return req;
    }
    function makeStoreReq(putResult) {
      var req = {};
      var okFn, errFn;
      Object.defineProperty(req, 'onsuccess', {
        set: function (fn) { okFn = fn; fn({ target: { result: putResult } }); },
        get: function () { return okFn; }
      });
      Object.defineProperty(req, 'onerror', {
        set: function (fn) { errFn = fn; },
        get: function () { return errFn; }
      });
      return req;
    }
    var fakeDb = {
      transaction: function () {
        return {
          objectStore: function () {
            return {
              get: function () { return makeStoreReq(null); },
              put: function () { return makeStoreReq(1); }
            };
          }
        };
      },
      objectStoreNames: { contains: function () { return true; } },
      createObjectStore: function () { return {}; },
      deleteObjectStore: function () {}
    };
    var fakeIndexedDB = {
      open: function () { return makeReq(fakeDb); }
    };
    try {
      Object.defineProperty(window, 'indexedDB', { value: fakeIndexedDB, writable: true, configurable: true });
    } catch (e) {
      try { window.indexedDB = fakeIndexedDB; } catch (e2) { /* ignore */ }
    }
  }

  function setGlobalQuiet(key, value) {
    try {
      Object.defineProperty(window, key, { value: value, writable: true, configurable: true });
    } catch (e) {
      try { window[key] = value; } catch (e2) { /* ignore */ }
    }
  }

  function installBrowserGlobals() {
    setGlobalQuiet('livePlayerObjs', {});
    var noop = function () {};
    try {
      if (!window.requestAnimationFrame) {
        window.requestAnimationFrame = function (cb) { return setTimeout(cb, 16); };
      }
      if (!window.addEventListener) window.addEventListener = noop;
    } catch (e) { /* ignore */ }
  }

  function findVideoPid(buf) {
    var pmtPid = -1;
    var off, q, afc, s, secLen, end, p, prog, ep;
    for (off = 0; off + 188 <= buf.length; off += 188) {
      if (buf[off] !== 0x47) continue;
      var pid = ((buf[off + 1] & 0x1f) << 8) | buf[off + 2];
      if (pid !== 0) continue;
      if (!(buf[off + 1] & 0x40)) continue;
      q = off + 4;
      afc = (buf[off + 3] >> 4) & 3;
      if (afc & 2) q += 1 + buf[off + 4];
      if (!(afc & 1) || q >= off + 188) continue;
      s = q + 1 + buf[q];
      if (s + 8 > off + 188) continue;
      secLen = ((buf[s + 1] & 0x0f) << 8) | buf[s + 2];
      end = s + 3 + secLen - 4;
      if (end > off + 188) continue;
      for (p = s + 8; p + 4 <= end; p += 4) {
        prog = (buf[p] << 8) | buf[p + 1];
        ep = ((buf[p + 2] & 0x1f) << 8) | buf[p + 3];
        if (prog !== 0) {
          pmtPid = ep;
          break;
        }
      }
      if (pmtPid >= 0) break;
    }
    if (pmtPid < 0) return 256;
    for (off = 0; off + 188 <= buf.length; off += 188) {
      if (buf[off] !== 0x47) continue;
      var pid2 = ((buf[off + 1] & 0x1f) << 8) | buf[off + 2];
      if (pid2 !== pmtPid) continue;
      if (!(buf[off + 1] & 0x40)) continue;
      q = off + 4;
      afc = (buf[off + 3] >> 4) & 3;
      if (afc & 2) q += 1 + buf[off + 4];
      if (!(afc & 1) || q >= off + 188) continue;
      s = q + 1 + buf[q];
      if (s + 12 > off + 188) continue;
      secLen = ((buf[s + 1] & 0x0f) << 8) | buf[s + 2];
      end = s + 3 + secLen - 4;
      if (end > off + 188) continue;
      var progInfoLen = ((buf[s + 10] & 0x0f) << 8) | buf[s + 11];
      p = s + 12 + progInfoLen;
      while (p + 5 <= end) {
        var type = buf[p];
        var ep2 = ((buf[p + 1] & 0x1f) << 8) | buf[p + 2];
        var esLen = ((buf[p + 3] & 0x0f) << 8) | buf[p + 4];
        if (type === 0x1b) return ep2;
        p += 5 + esLen;
      }
      break;
    }
    return 256;
  }

  function collectVideoPes(buf, targetPid) {
    var groups = [];
    var cur = null;
    for (var off = 0; off + 188 <= buf.length; off += 188) {
      if (buf[off] !== 0x47) continue;
      var pid = ((buf[off + 1] & 0x1f) << 8) | buf[off + 2];
      if (pid !== targetPid) continue;
      var pusi = (buf[off + 1] & 0x40) !== 0;
      var afc = (buf[off + 3] >> 4) & 3;
      var cc = buf[off + 3] & 0x0f;
      var q = off + 4;
      var core = null;
      if (afc & 2) {
        var afl = buf[off + 4];
        q += 1 + afl;
        if (afl >= 1) {
          var flags = buf[off + 5];
          if (flags !== 0) {
            var rem = afl - 1;
            var p = off + 6;
            var skip = function (n) { p += n; rem -= n; };
            if (flags & 0x10) skip(6);
            if (flags & 0x08) skip(6);
            if (flags & 0x04) skip(1);
            if (flags & 0x02) {
              var l = buf[p];
              skip(1 + l);
            }
            if (flags & 0x01) {
              var l2 = buf[p];
              skip(1 + l2);
            }
            if (rem >= 0 && p <= off + 188) {
              core = new Uint8Array(buf.subarray(off + 5, p));
            }
          }
        }
      }
      var hasPayload = (afc & 1) !== 0 && q < off + 188;
      if (pusi) {
        if (cur) groups.push(cur);
        cur = { slots: [] };
      }
      if (!cur) continue;
      cur.slots.push({
        off: off,
        b1: buf[off + 1],
        b2: buf[off + 2],
        cc: cc,
        pusi: pusi,
        core: core,
        payloadOff: hasPayload ? q : -1,
        payloadLen: hasPayload ? off + 188 - q : 0
      });
    }
    if (cur) groups.push(cur);
    return groups;
  }

  function splitNals(es) {
    var spans = [];
    var i = 0;
    var curStart = -1;
    var curSc = 0;
    while (i + 3 <= es.length) {
      if (es[i] === 0 && es[i + 1] === 0) {
        var sc = 0;
        if (es[i + 2] === 1) sc = 3;
        else if (i + 4 <= es.length && es[i + 2] === 0 && es[i + 3] === 1) sc = 4;
        if (sc) {
          if (curStart >= 0) {
            spans.push({ scStart: curStart, scLen: curSc, start: curStart + curSc, end: i });
          }
          curStart = i;
          curSc = sc;
          i += sc;
          continue;
        }
      }
      i++;
    }
    if (curStart >= 0) {
      spans.push({ scStart: curStart, scLen: curSc, start: curStart + curSc, end: es.length });
    }
    return spans;
  }

  function repacketize(buf, pes, newPes) {
    var slots = pes.slots;
    var totalCap = 0;
    for (var a = 0; a < slots.length; a++) {
      totalCap += slots[a].core ? 183 - slots[a].core.length : 184;
    }
    if (newPes.length > totalCap) return false;
    var pos = 0;
    for (var i = 0; i < slots.length; i++) {
      var s = slots[i];
      var base = s.off;
      var core = s.core;
      var cap = core ? 183 - core.length : 184;
      var remaining = newPes.length - pos;
      var take = i === slots.length - 1 ? remaining : Math.min(cap, remaining);
      if (take < 0 || take > cap) return false;
      var payloadStart;
      if (core) {
        var adaptLen = 183 - take;
        if (adaptLen < core.length) return false;
        buf[base] = 0x47;
        buf[base + 1] = (s.b1 & 0xbf) | (s.pusi ? 0x40 : 0);
        buf[base + 2] = s.b2;
        buf[base + 3] = 0x30 | s.cc;
        buf[base + 4] = adaptLen;
        buf.set(core.subarray(0, core.length), base + 5);
        for (var k = core.length; k < adaptLen; k++) buf[base + 5 + k] = 0xff;
        payloadStart = base + 5 + adaptLen;
      } else if (take === 184) {
        buf[base] = 0x47;
        buf[base + 1] = (s.b1 & 0xbf) | (s.pusi ? 0x40 : 0);
        buf[base + 2] = s.b2;
        buf[base + 3] = 0x10 | s.cc;
        payloadStart = base + 4;
      } else {
        var adaptLen2 = 183 - take;
        buf[base] = 0x47;
        buf[base + 1] = (s.b1 & 0xbf) | (s.pusi ? 0x40 : 0);
        buf[base + 2] = s.b2;
        buf[base + 3] = 0x30 | s.cc;
        buf[base + 4] = adaptLen2;
        if (adaptLen2 >= 1) {
          buf[base + 5] = 0x00;
          for (var k2 = 1; k2 < adaptLen2; k2++) buf[base + 5 + k2] = 0xff;
        }
        payloadStart = base + 5 + adaptLen2;
      }
      if (take > 0) buf.set(newPes.subarray(pos, pos + take), payloadStart);
      pos += take;
    }
    return pos === newPes.length;
  }

  var contextPromise = null;

  function initContext() {
    installShims();
    return Promise.all([
      window.__loadText('cctv/cctv-worker.js'),
      window.__loadBuffer('cctv/cctv.wasm'),
      window.__loadBuffer('cctv/cctv-controls-node.js')
    ]).then(function (arr) {
      var workerCode = arr[0];
      wasmBytes = arr[1];
      var controlsText = new TextDecoder().decode(arr[2]);
      window.__CCTV_FAKE_LOC = FAKE_LOC;
      // cctv worker 的 wasm 通过 embind 读取 global.location 的 host/protocol/href；
      // WebView 以 file:///android_asset 打开时与实际央视频页面不一致，统一伪装成 tv.cctv.com
      var workerPatched = workerCode.replace(
        'E:function(A){return 0===A?Kc(Uc()):(A=Tc(A),Kc(Uc()[A]))},D:function(A,B){return Kc((A=Pc(A))[B=Pc(B)])}',
        'E:function(A){if(0===A)return Kc(Uc());A=Tc(A);var __fl=(typeof window!=="undefined"&&window.__CCTV_FAKE_LOC)||null,__r=Uc();if(__fl&&A==="location")return Kc(__fl);return Kc(__r[A])},' +
          'D:function(A,B){A=Pc(A);B=Pc(B);var __fl=(typeof window!=="undefined"&&window.__CCTV_FAKE_LOC)||null;if(__fl){' +
          'if(B==="location"&&(A===window||A===document||A===Uc()))return Kc(__fl);' +
          'if((A===location||A===__fl)&&Object.prototype.hasOwnProperty.call(__fl,B))return Kc(__fl[B]);' +
          '}return Kc(A[B])}'
      );
      workerPatched = workerPatched.replace(
        'jb=[function(a){a=E(a),a=eval(a);var b=Ba(a)+1,d=A(b);return H(a,F,d,b),d}]',
        'jb=[function(a){a=E(a);var __fl=(typeof window!=="undefined"&&window.__CCTV_FAKE_LOC)||null,__m=__fl&&/^(?:window\\.|self\\.|document\\.)?location\\.(\\w+)$/.exec(a);a=(__m&&Object.prototype.hasOwnProperty.call(__fl,__m[1]))?__fl[__m[1]]:eval(a);var b=Ba(a)+1,d=A(b);return H(a,F,d,b),d}]'
      );
      var moduleObj = { exports: {} };
      var requireShim = function () { return {}; };
      var factory = new Function('module', 'exports', 'require',
        workerPatched + '\n;return module.exports;')(moduleObj, moduleObj.exports, requireShim);
      if (typeof factory !== 'function') throw new Error('cctv worker export missing');
      var m = factory();
      // 注意：Emscripten 返回的 Module 自身带 then 方法，不能直接 Promise.resolve(m)，
      // 否则会反复同化 thenable 永远 pending，这里只 resolve 普通对象
      return new Promise(function (resolve, reject) {
        var onReady = function (ready) {
          try {
            installBrowserGlobals();
            var ctrlModule = { exports: {} };
            var realWin = window;
            var fakeWin = realWin;
            if (typeof Proxy !== 'undefined') {
              fakeWin = new Proxy(realWin, {
                get: function (t, p) {
                  if (p === 'location') return FAKE_LOC;
                  if (p === 'origin') return FAKE_LOC.origin;
                  if (p === 'window' || p === 'self' || p === 'globalThis') return fakeWin;
                  return t[p];
                },
                set: function (t, p, v) { t[p] = v; return true; }
              });
            }
            new Function('module', 'exports', 'require', 'location', 'window', 'self', 'globalThis',
              controlsText + '\n//# sourceURL=cctv-controls-node.js')(
              ctrlModule, ctrlModule.exports, requireShim, FAKE_LOC, fakeWin, fakeWin, fakeWin
            );
            var JA = window.__CCTV_JA;
            if (!JA) throw new Error('cctv drm init failed');
            var TAG = 'h5player_player';
            JA.moduleActive(ready, TAG, JA.INITPLAYER);
            resolve({ inst: ready, JA: JA, TAG: TAG });
          } catch (e) {
            reject(e);
          }
        };
        if (m && typeof m.then === 'function') m.then(onReady, reject);
        else onReady(m);
      });
    });
  }

  function getContext() {
    if (!contextPromise) {
      contextPromise = initContext().catch(function (e) {
        contextPromise = null;
        throw e;
      });
    }
    return contextPromise;
  }

  function decryptSegment(ctx, src) {
    var inst = ctx.inst;
    var JA = ctx.JA;
    var TAG = ctx.TAG;
    var buf = new Uint8Array(src);
    if (buf.length < 188 || buf[0] !== 0x47) return buf;
    var pid = findVideoPid(buf);
    var groups = collectVideoPes(buf, pid);
    for (var gi = 0; gi < groups.length; gi++) {
      var pes = groups[gi];
      var parts = [];
      for (var si = 0; si < pes.slots.length; si++) {
        var s = pes.slots[si];
        if (s.payloadLen > 0) parts.push(src.subarray(s.payloadOff, s.payloadOff + s.payloadLen));
      }
      var full = window.__concatBytes(parts);
      if (full.length < 9 || full[0] !== 0 || full[1] !== 0 || full[2] !== 1) continue;
      var hdrLen = 9 + full[8];
      if (hdrLen >= full.length) continue;
      var es = full.subarray(hdrLen);
      var spans = splitNals(es);
      if (!spans.length) continue;
      var pieces = [];
      if (spans[0].scStart > 0) pieces.push(es.subarray(0, spans[0].scStart));
      for (var ni = 0; ni < spans.length; ni++) {
        var sp = spans[ni];
        pieces.push(es.subarray(sp.scStart, sp.start));
        var nal = es.subarray(sp.start, sp.end);
        if (!nal.length) continue;
        var slack = Math.max(2048, Math.ceil(nal.length / 2) + 64);
        JA.MemoryExtend = slack;
        JA.moduleActive(inst, TAG, JA.UPDATEPLAYER);
        if (nal.length >= 4) {
          var res = JA.moduleDecData(inst, TAG, new Uint8Array(nal), JA.LIVEVIDEO);
          if (!res || !res.length) {
            JA.MemoryExtend = Math.max(slack * 2, nal.length * 2 + 2048);
            JA.moduleActive(inst, TAG, JA.UPDATEPLAYER);
            res = JA.moduleDecData(inst, TAG, new Uint8Array(nal), JA.LIVEVIDEO);
          }
          var out = new Uint8Array(res || []);
          var outType = out.length ? out[0] & 0x1f : 0;
          if ((outType === 1 || outType === 5) && out.length >= 32) {
            var mid = out.length >> 1;
            if (mid + SLICE_MID_XOR_MASK.length <= out.length) {
              for (var k = 0; k < SLICE_MID_XOR_MASK.length; k++) {
                out[mid + k] ^= SLICE_MID_XOR_MASK[k];
              }
            }
          }
          if (out.length >= 4 && (out[0] & 0x1f) === 7 && out[1] === 0x64 && (out[2] & 0x02)) {
            out[2] &= ~0x02;
          }
          pieces.push(out);
        } else {
          pieces.push(nal);
        }
      }
      var allParts = [full.subarray(0, hdrLen)].concat(pieces);
      var newPes = window.__concatBytes(allParts);
      if (newPes.length >= 6) {
        var origLen = (newPes[4] << 8) | newPes[5];
        if (origLen !== 0) {
          var val = newPes.length - 6;
          var w = val <= 0xffff ? val : 0;
          newPes[4] = (w >> 8) & 0xff;
          newPes[5] = w & 0xff;
        }
      }
      if (!repacketize(buf, pes, newPes)) {
        return new Uint8Array(src);
      }
    }
    return buf;
  }

  window.__define('cctv_decrypt', function (src) {
    return getContext().then(function (ctx) {
      return decryptSegment(ctx, src);
    });
  });
})();
