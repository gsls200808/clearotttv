// 央视频签名与 CMG 分片解密，逻辑移植自 NestJS src/ysp/ysp.service.ts 与 ysp-cmg.ts
(function () {
  var ACTIVE_URL = 'https://www.yangshipin.cn';
  var ACTIVE_HOST = 'www.yangshipin.cn';
  var FAKE_LOC = {
    href: ACTIVE_URL + '/tv/home',
    protocol: 'https:',
    host: ACTIVE_HOST,
    hostname: ACTIVE_HOST,
    origin: ACTIVE_URL,
    pathname: '/tv/home',
    search: '',
    hash: '',
    port: ''
  };
  var MEDIA_TAG = '1797697800024';
  var TAG_EXTEND = 2048;

  // ---------- keygen (wasm-bindgen 签名) ----------
  function YspKeygen() {
    this.state = {};
    this.W = [];
    this.Q = 0;
    this.A = null;
    this.ready = null;
    this.V = 0;
    this.encoder = new TextEncoder();
    this.decoder = new TextDecoder('utf-8', { ignoreBOM: true, fatal: false });
  }
  YspKeygen.prototype.init = function () {
    if (!this.ready) {
      var self = this;
      this.ready = this.load().catch(function (e) { self.ready = null; throw e; });
    }
    return this.ready;
  };
  YspKeygen.prototype.load = function () {
    var self = this;
    this.W = new Array(128).fill(undefined);
    this.W.push(undefined, null, true, false);
    this.Q = this.W.length;
    var imports = {
      wbg: {
        __wbg_get_9c1840f7ecd81363: function (e, t) {
          var key = self.decodeStr(e, t);
          var val;
          if (key === 'window.location.host') val = 'www.yangshipin.cn';
          else if (key === 'window.location.protocol') val = 'https:';
          else val = self.state[key.split('.').pop()];
          try {
            return self.addRef(val);
          } finally {
            self.A.__wbindgen_free(e, t, 1);
          }
        },
        __wbindgen_string_get: function (e, t) {
          var obj = self.W[t];
          var str = typeof obj === 'string' ? obj : undefined;
          var ptr = 0;
          var len = 0;
          if (str !== undefined) {
            var buf = self.encoder.encode(str);
            ptr = self.A.__wbindgen_malloc(buf.length, 1) >>> 0;
            self.view().subarray(ptr, ptr + buf.length).set(buf);
            self.V = buf.length;
            len = self.V;
          }
          var dv = new DataView(self.A.memory.buffer);
          dv.setInt32(e + 4, len, true);
          dv.setInt32(e + 0, ptr, true);
        },
        __wbindgen_object_drop_ref: function (e) {
          if (e < 132) return;
          self.W[e] = self.Q;
          self.Q = e;
        }
      },
      env: {}
    };
    return window.__loadBuffer('ysp/keygen_bg.wasm').then(function (bytes) {
      return WebAssembly.compile(bytes);
    }).then(function (mod) {
      return WebAssembly.instantiate(mod, imports);
    }).then(function (instance) {
      self.A = instance.exports;
    });
  };
  YspKeygen.prototype.addRef = function (e) {
    if (this.Q === this.W.length) this.W.push(this.W.length + 1);
    var t = this.Q;
    this.Q = this.W[t];
    this.W[t] = e;
    return t;
  };
  YspKeygen.prototype.view = function () {
    return new Uint8Array(this.A.memory.buffer);
  };
  YspKeygen.prototype.decodeStr = function (ptr, len) {
    return this.decoder.decode(this.view().subarray(ptr, ptr + len));
  };
  YspKeygen.prototype.callStr = function (fn) {
    var sp = this.A.__wbindgen_add_to_stack_pointer(-16);
    try {
      fn(sp);
      var dv = new DataView(this.A.memory.buffer);
      var ptr = dv.getInt32(sp + 0, true);
      var len = dv.getInt32(sp + 4, true);
      var s = this.decodeStr(ptr, len);
      this.A.__wbindgen_free(ptr, len, 1);
      return s;
    } finally {
      this.A.__wbindgen_add_to_stack_pointer(16);
    }
  };
  YspKeygen.prototype.sign = function (yspappid, guid, token, input) {
    var self = this;
    return this.init().then(function () {
      self.state = {
        yspappid: yspappid,
        guid: guid,
        token: token,
        input: input,
        version: 'v1',
        ts: String(Date.now())
      };
      var sig = self.callStr(self.A.get_signature);
      return sig + '-' + input;
    });
  };
  var keygen = new YspKeygen();

  // ---------- CMG 分片解密 ----------
  var ASM_NEEDLE = ',asm=Module.asm(asmGlobalArg,asmLibraryArg,buffer)';
  var ASM_FETCH_SHIM = ',asm=(function(a,l,b){' +
    'l.r=function(A){' +
    'try{' +
    'var flags=HEAPU32[(A+112+52)>>2]||0;' +
    'var cbOk=HEAPU32[(A+112+36)>>2]||0;' +
    "var bytes=new TextEncoder().encode(self.__CMG_JSON||'');" +
    'var len=bytes.length, ptr=0;' +
    'if(flags&1){ ptr=_malloc(len); HEAPU8.set(bytes,ptr); }' +
    'HEAPU32[(A+12)>>2]=ptr;' +
    'Fetch.setu64(A+16,len);' +
    'Fetch.setu64(A+24,0);' +
    'Fetch.setu64(A+32,len);' +
    'HEAPU16[(A+40)>>1]=4;' +
    'HEAPU16[(A+42)>>1]=200;' +
    "stringToUTF8('OK',A+44,64);" +
    'if(cbOk) Module.dynCall_vi(cbOk,A);' +
    '}catch(err){ self.__CMG_FETCH_ERR=err; }' +
    'return A;' +
    '};' +
    'return Module.asm(a,l,b);' +
    '})(asmGlobalArg,asmLibraryArg,buffer)';

  var cmgReady = null;
  var cmgMod = null;
  var vmpTag = '';

  function initCmg() {
    if (cmgReady) return cmgReady;
    cmgReady = Promise.all([
      window.__loadText('ysp/cmg.worker.js'),
      window.__loadText('ysp/CMGPlayer.json')
    ]).then(function (arr) {
      var workerJs = arr[0];
      var playerJson = arr[1];
      if (workerJs.indexOf(ASM_NEEDLE) < 0) throw new Error('YSP CMG runtime not supported');
      var patched = workerJs.replace(ASM_NEEDLE, ASM_FETCH_SHIM);
      // WebView 以 file:///android_asset 或本地页面打开时 location 与央视频域名不一致，
      // CMG 运行时会同时通过 eval 和 embind 读取 location，需要两处统一伪装成央视频页面
      patched = patched.replace(
        'function __emval_get_property(A,e){return __emval_register((A=requireHandle(A))[e=requireHandle(e)])}',
        'function __emval_get_property(A,e){var __o=requireHandle(A),__k=requireHandle(e),' +
          '__fl=(typeof window!=="undefined"&&window.__CMG_FAKE_LOC)||null,__v;' +
          'if(__fl&&__o===location&&Object.prototype.hasOwnProperty.call(__fl,__k)){__v=__fl[__k];}' +
          'else if(__fl&&(__o===window||__o===document)&&__k==="location"){__v=__fl;}' +
          'else if(__fl&&__o===__fl&&Object.prototype.hasOwnProperty.call(__fl,__k)){__v=__fl[__k];}' +
          'else{__v=__o[__k];}' +
          'return __emval_register(__v)}'
      );
      patched = patched.replace(
        'var name=UTF8ToString(thearg),a=eval(name)',
        'var name=UTF8ToString(thearg),' +
          '__fl=(typeof window!=="undefined"&&window.__CMG_FAKE_LOC)||{},' +
          '__m=/^(?:window\\.|self\\.|document\\.)?location\\.(\\w+)$/.exec(name),' +
          'a=(__m&&Object.prototype.hasOwnProperty.call(__fl,__m[1]))?__fl[__m[1]]:eval(name)'
      );
      window.__CMG_JSON = playerJson;
      window.__CMG_FAKE_LOC = FAKE_LOC;
      var moduleObj = { exports: {} };
      var factory;
      try {
        var fn = new Function('module', 'exports',
          patched + '\n;return (typeof CMGDecModule!==\'undefined\')?CMGDecModule:module.exports;');
        factory = fn(moduleObj, moduleObj.exports);
      } catch (e) {
        throw e;
      }
      if (typeof factory !== 'function') throw new Error('YSP CMG runtime not initialized');
      // 注意：EMSCRIPTEN 的 Module 自身带 then 方法，不能经 Promise.resolve/return 返回，
      // 否则 Promise 会反复同化该 thenable 导致永远 pending，这里只 resolve 非 thenable 值
      return new Promise(function (resolve, reject) {
        var setup = function (mod) {
          try {
            if (!mod) throw new Error('YSP CMG module not ready');
            var tagPtr = mod._jsmalloc(MEDIA_TAG.length + TAG_EXTEND);
            try {
              mod.HEAP8.fill(0, tagPtr, tagPtr + MEDIA_TAG.length + TAG_EXTEND);
              for (var i = 0; i < MEDIA_TAG.length; i++) {
                mod.HEAP8[tagPtr + i] = MEDIA_TAG.charCodeAt(i);
              }
              mod._CMG_InitPlayer(tagPtr);
            } finally {
              mod._jsfree(tagPtr);
            }
            cmgMod = mod;
            vmpTag = '';
            resolve(true);
          } catch (e) {
            reject(e);
          }
        };
        try {
          var out = factory({});
          if (out && typeof out.then === 'function') out.then(setup);
          else setup(out);
        } catch (e) {
          reject(e);
        }
      });
    });
    cmgReady.catch(function () { cmgReady = null; cmgMod = null; });
    return cmgReady;
  }

  function updatePlayer() {
    var mod = cmgMod;
    if (!mod) return;
    var ptr = mod._jsmalloc(MEDIA_TAG.length + TAG_EXTEND);
    try {
      mod.HEAP8.fill(0, ptr, ptr + MEDIA_TAG.length + TAG_EXTEND);
      for (var i = 0; i < MEDIA_TAG.length; i++) mod.HEAP8[ptr + i] = MEDIA_TAG.charCodeAt(i);
      var ret = mod._CMG_UpdatePlayer(ptr);
      if (ret !== null && ret !== 0) {
        var hex = ret.toString(16);
        while (hex.length < 8) hex = '0' + hex;
        vmpTag = hex;
      }
    } finally {
      mod._jsfree(ptr);
    }
  }

  function decryptNal(data) {
    var mod = cmgMod;
    if (!mod || data.length === 0) return data;
    var dataPtr = mod._jsmalloc(data.length + TAG_EXTEND);
    if (!dataPtr) return data;
    try {
      mod.HEAP8.set(data, dataPtr);
      for (var i = 0; i < ACTIVE_URL.length; i++) {
        mod.HEAP8[dataPtr + data.length + i] = ACTIVE_URL.charCodeAt(i);
      }
      var tagPtr = mod._jsmalloc(MEDIA_TAG.length);
      if (!tagPtr) return data;
      try {
        for (var j = 0; j < MEDIA_TAG.length; j++) mod.HEAP8[tagPtr + j] = MEDIA_TAG.charCodeAt(j);
        var extraLen = ACTIVE_URL.length;
        for (var k = 0; k < vmpTag.length && k < 8; k++) {
          var ch = vmpTag[k];
          if (ch < '0' || ch > '6') continue;
          var fn = mod['_CMG_jsdecLive' + (7 - k)];
          if (fn) fn(tagPtr, dataPtr, data.length, extraLen);
        }
        var outLen = mod._CMG_jsdecLive8(tagPtr, dataPtr, data.length, extraLen);
        if (outLen <= 0) return data;
        return new Uint8Array(mod.HEAPU8.subarray(dataPtr, dataPtr + outLen));
      } finally {
        mod._jsfree(tagPtr);
      }
    } finally {
      mod._jsfree(dataPtr);
    }
  }

  function parsePsi(ts) {
    var pmtPid = -1;
    var videoPid = -1;
    for (var off = 0; off + 188 <= ts.length; off += 188) {
      if (ts[off] !== 0x47) continue;
      var pusi = !!(ts[off + 1] & 0x40);
      var pid = ((ts[off + 1] & 0x1f) << 8) | ts[off + 2];
      var afc = (ts[off + 3] >> 4) & 3;
      if (afc === 2 || !pusi) continue;
      var p = off + 4;
      if (afc === 3) p += 1 + ts[p];
      if (p >= off + 188) continue;
      var payload = ts.subarray(p, off + 188);
      if (pid === 0) {
        var ptr = payload[0];
        var q = 1 + ptr;
        if (q + 8 > payload.length) continue;
        var secLen = ((payload[q + 1] & 0x0f) << 8) | payload[q + 2];
        var end = Math.min(payload.length, q + 3 + secLen - 4);
        q += 8;
        while (q + 4 <= end) {
          var prog = (payload[q] << 8) | payload[q + 1];
          if (prog !== 0) pmtPid = ((payload[q + 2] & 0x1f) << 8) | payload[q + 3];
          q += 4;
        }
      } else if (pid === pmtPid && pmtPid >= 0) {
        var ptr2 = payload[0];
        var q2 = 1 + ptr2;
        if (q2 + 12 > payload.length) continue;
        var secLen2 = ((payload[q2 + 1] & 0x0f) << 8) | payload[q2 + 2];
        var progInfoLen = ((payload[q2 + 10] & 0x0f) << 8) | payload[q2 + 11];
        q2 += 12 + progInfoLen;
        var end2 = Math.min(payload.length, 3 + ptr2 + secLen2 - 4);
        while (q2 + 5 <= end2) {
          var st = payload[q2];
          var epid = ((payload[q2 + 1] & 0x1f) << 8) | payload[q2 + 2];
          var esLen = ((payload[q2 + 3] & 0x0f) << 8) | payload[q2 + 4];
          if (st === 0x1b || st === 0x24) videoPid = epid;
          q2 += 5 + esLen;
        }
      }
    }
    if (videoPid < 0) videoPid = sniffVideoPid(ts);
    return { pmtPid: pmtPid, videoPid: videoPid };
  }

  function sniffVideoPid(ts) {
    for (var off = 0; off + 188 <= ts.length; off += 188) {
      if (ts[off] !== 0x47) continue;
      var pusi = !!(ts[off + 1] & 0x40);
      if (!pusi) continue;
      var afc = (ts[off + 3] >> 4) & 3;
      if (afc === 2) continue;
      var p = off + 4;
      if (afc === 3) p += 1 + ts[p];
      if (p + 4 > off + 188) continue;
      if (ts[p] === 0 && ts[p + 1] === 0 && ts[p + 2] === 1) {
        var streamId = ts[p + 3];
        if (streamId >= 0xe0 && streamId <= 0xef) {
          return ((ts[off + 1] & 0x1f) << 8) | ts[off + 2];
        }
      }
    }
    return -1;
  }

  function extractVideoEs(ts, videoPid) {
    var chunks = [];
    var flatLen = 0;
    var cur = null;
    function finish() {
      if (cur) {
        for (var k = 0; k < cur.parts.length; k++) chunks.push(cur.parts[k]);
        cur = null;
      }
    }
    for (var off = 0; off + 188 <= ts.length; off += 188) {
      if (ts[off] !== 0x47) continue;
      var pusi = !!(ts[off + 1] & 0x40);
      var pid = ((ts[off + 1] & 0x1f) << 8) | ts[off + 2];
      var afc = (ts[off + 3] >> 4) & 3;
      if (pid !== videoPid) continue;
      var p = off + 4;
      if (afc === 2) continue;
      if (afc === 3) p += 1 + ts[p];
      if (p >= off + 188) continue;
      var payloadStart = p;
      var avail = off + 188 - p;
      if (pusi) {
        finish();
        if (avail < 9) continue;
        var pesLen = (ts[p + 4] << 8) | ts[p + 5];
        var hdrLen = ts[p + 8];
        var dataStart = p + 9 + hdrLen;
        if (dataStart > off + 188) continue;
        var dataLen = pesLen > 0 ? Math.max(0, pesLen - 3 - hdrLen) : Infinity;
        cur = { parts: [], remaining: dataLen };
        var take = Math.min(off + 188 - dataStart, cur.remaining);
        if (take > 0) {
          cur.parts.push({ flatStart: flatLen, len: take, tsStart: dataStart });
          flatLen += take;
          cur.remaining -= take;
        }
        if (cur.remaining === 0) finish();
      } else if (cur) {
        var take2 = Math.min(avail, cur.remaining);
        if (take2 > 0) {
          cur.parts.push({ flatStart: flatLen, len: take2, tsStart: payloadStart });
          flatLen += take2;
          cur.remaining -= take2;
        }
        if (cur.remaining === 0) finish();
      }
    }
    finish();
    var flat = new Uint8Array(flatLen);
    for (var i = 0; i < chunks.length; i++) {
      var ch = chunks[i];
      flat.set(ts.subarray(ch.tsStart, ch.tsStart + ch.len), ch.flatStart);
    }
    return { flat: flat, chunks: chunks };
  }

  function writeBack(ts, flat, chunks) {
    for (var i = 0; i < chunks.length; i++) {
      var ch = chunks[i];
      ts.set(flat.subarray(ch.flatStart, ch.flatStart + ch.len), ch.tsStart);
    }
  }

  function decryptTsSegment(ts) {
    var psi = parsePsi(ts);
    if (psi.videoPid < 0) return ts;
    var extracted = extractVideoEs(ts, psi.videoPid);
    var flat = extracted.flat;
    var chunks = extracted.chunks;
    if (flat.length === 0) return ts;
    var nals = [];
    var i = 0;
    while (i + 3 < flat.length) {
      if (flat[i] === 0 && flat[i + 1] === 0) {
        var start = -1;
        if (flat[i + 2] === 1) start = i + 3;
        else if (flat[i + 2] === 0 && flat[i + 3] === 1) start = i + 4;
        if (start >= 0) {
          nals.push({ start: start, scPos: i });
          i = start;
          continue;
        }
      }
      i++;
    }
    var isLiveDecode = false;
    for (var k = 0; k < nals.length; k++) {
      var nal = nals[k];
      var nextScPos = k + 1 < nals.length ? nals[k + 1].scPos : flat.length;
      var end = nextScPos;
      while (end > nal.start && flat[end - 1] === 0 && k + 1 < nals.length) end--;
      if (end <= nal.start) continue;
      var type = flat[nal.start] & 0x1f;
      updatePlayer();
      if (type === 7) {
        if (!isLiveDecode) {
          var b2 = end - nal.start > 2 ? flat[nal.start + 2] : 0;
          isLiveDecode = (b2 & 3) === 1 || (b2 & 3) === 2;
        }
        decryptNal(flat.subarray(nal.start, end));
        if (end - nal.start > 2) flat[nal.start + 2] = 0;
      } else if ((type === 1 || type === 5) && isLiveDecode) {
        var input = flat.subarray(nal.start, end);
        var out = decryptNal(input);
        if (out.length === 0) continue;
        var available = nextScPos - nal.start;
        if (out.length > available) {
          continue;
        }
        flat.set(out, nal.start);
        if (out.length < end - nal.start) flat.fill(0, nal.start + out.length, end);
      }
    }
    writeBack(ts, flat, chunks);
    return ts;
  }

  window.__define('ysp_sign', function (yspappid, guid, token, input) {
    return keygen.sign(yspappid, guid, token, input);
  });

  window.__define('ysp_sign_locale_string', function (obj) {
    return Object.keys(obj).sort(function (a, b) {
      return a.localeCompare(b);
    }).map(function (k) {
      return k + '=' + decodeURI(String(obj[k]));
    }).join('&');
  });

  window.__define('ysp_cmg_decrypt', function (b64) {
    var bytes = window.__base64ToBytes(b64);
    return initCmg().then(function () {
      try {
        var out = decryptTsSegment(bytes);
        return window.__bytesToBase64(out);
      } catch (e) {
        return b64;
      }
    }).catch(function () {
      return b64;
    });
  });
})();
