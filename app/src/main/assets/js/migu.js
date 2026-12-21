// 咪咕 wasm 加密/解密模块，逻辑移植自 NestJS src/migu/migu-crypto.service.ts
(function () {
  var MGP_INSTANCE_OFFSET = 84216;
  var p83ModulePromise = null;
  var gatewayModulePromise = null;
  var mgprtclModulePromise = null;
  var mgPatchPromise = null;

  function getP83Module() {
    if (!p83ModulePromise) {
      p83ModulePromise = window.__loadBuffer('migu/p83.wasm').then(function (bytes) {
        return WebAssembly.compile(bytes);
      });
    }
    return p83ModulePromise;
  }
  function getGatewayModule() {
    if (!gatewayModulePromise) {
      gatewayModulePromise = window.__loadBuffer('migu/gateway-crypto.wasm').then(function (bytes) {
        return WebAssembly.compile(bytes);
      });
    }
    return gatewayModulePromise;
  }
  function getMgprtclModule() {
    if (!mgprtclModulePromise) {
      mgprtclModulePromise = window.__loadBuffer('migu/mgprtcl.wasm').then(function (bytes) {
        return WebAssembly.compile(bytes);
      });
    }
    return mgprtclModulePromise;
  }
  function getMgPatch() {
    if (!mgPatchPromise) {
      mgPatchPromise = window.__loadText('migu/mgprtcl-patch.json').then(function (t) {
        return JSON.parse(t);
      });
    }
    return mgPatchPromise;
  }

  function concatZero(str) {
    var b = new TextEncoder().encode(String(str));
    var out = new Uint8Array(b.length + 1);
    out.set(b, 0);
    out[b.length] = 0;
    return out;
  }

  async function instantiateP83(mod) {
    var mem;
    var instRes = await WebAssembly.instantiate(mod, {
      env: {
        time: function (p) {
          var v = new Int32Array(mem.buffer);
          var t = Math.floor(Date.now() / 1000);
          v[p / 4] = t;
          v[p / 4 + 1] = 0;
          return t;
        },
        __assert_fail: function () { throw new Error('p83 wasm assert_fail'); },
        emscripten_resize_heap: function (size) {
          var cur = mem.buffer.byteLength;
          if (size <= cur) return 1;
          try {
            mem.grow(Math.ceil((size - cur) / 65536));
            return 1;
          } catch (e) { return 0; }
        },
        emscripten_memcpy_big: function (dest, src, num) {
          new Uint8Array(mem.buffer).copyWithin(dest, src, src + num);
          return dest;
        },
        setTempRet0: function () {}
      },
      wasi_snapshot_preview1: {
        fd_write: function (_a, _b, _c, d) {
          var v = new Int32Array(mem.buffer);
          v[d / 4] = 0;
          return 0;
        }
      }
    });
    var instance = instRes.instance || instRes;
    var ex = instance.exports;
    mem = ex.memory;
    function readCStr(ptr) {
      var u = new Uint8Array(mem.buffer);
      var i = ptr;
      while (i < u.length && u[i]) i++;
      return new TextDecoder().decode(new Uint8Array(mem.buffer, ptr, i - ptr));
    }
    function writeStr(s) {
      var bytes = concatZero(s);
      var ptr = ex.malloc(bytes.length);
      new Uint8Array(mem.buffer).set(bytes, ptr);
      return ptr;
    }
    return function (name) {
      var args = Array.prototype.slice.call(arguments, 1);
      var ptrs = args.map(writeStr);
      var r = ex[name].apply(null, ptrs);
      return r ? readCStr(r) : '';
    };
  }

  async function gatewayDecrypt(mod, text) {
    var mem;
    var instRes = await WebAssembly.instantiate(mod, {
      wbg: {
        __wbindgen_object_drop_ref: function () {},
        __wbindgen_string_new: function (p, l) {
          return new TextDecoder().decode(new Uint8Array(mem.buffer, p, l));
        },
        __wbindgen_debug_string: function (n, _p, _l) {
          var v = new Int32Array(mem.buffer);
          v[n / 4] = 0;
          v[n / 4 + 1] = 0;
        }
      }
    });
    var instance = instRes.instance || instRes;
    var ex = instance.exports;
    mem = ex.memory;
    var bytes = new TextEncoder().encode(text);
    var p = ex.__wbindgen_malloc(bytes.length, 1);
    new Uint8Array(mem.buffer).set(bytes, p);
    var sp = ex.__wbindgen_add_to_stack_pointer(-16);
    ex.gateway_decrypt(sp, p, bytes.length, 0, 0);
    var v = new Int32Array(mem.buffer);
    var op = v[sp / 4];
    var ol = v[sp / 4 + 1];
    var err = v[sp / 4 + 2];
    ex.__wbindgen_add_to_stack_pointer(16);
    if (err) throw new Error('gateway_decrypt error ' + err);
    return op && ol ? new TextDecoder().decode(new Uint8Array(mem.buffer, op, ol)) : '';
  }

  async function mgReplay(mod, patch, params) {
    var instRes = await WebAssembly.instantiate(mod, {
      a: {
        a: function () { return 0; }, b: function () { return 0; },
        c: function () { return 0; }, d: function () { return 1; },
        e: function () { return 0; }, f: function () { return 0; },
        g: function () { return 0; }, h: function () { return 0; },
        i: function () { return 0; }, j: function () { return 0; },
        k: function () { return 0; }, l: function () { return 0; }
      }
    });
    var instance = instRes.instance || instRes;
    var ex = instance.exports;
    var mem = ex.m;
    var u8 = new Uint8Array(mem.buffer);
    for (var i = 0; i < patch.length; i++) {
      var part = patch[i];
      u8.set(window.__base64ToBytes(part.data), part.start);
    }
    function writeBuf(s) {
      var bytes = concatZero(s);
      var ptr = ex.p(bytes.length);
      u8.set(bytes, ptr);
      return [ptr, bytes.length - 1];
    }
    function readCStr(ptr) {
      var i = ptr;
      while (i < u8.length && u8[i]) i++;
      return new TextDecoder().decode(new Uint8Array(mem.buffer, ptr, i - ptr));
    }
    var o = MGP_INSTANCE_OFFSET;
    var vPid = writeBuf(params.ProgramID || '');
    var vTs = writeBuf(params.timestamp || '');
    var vUid = writeBuf(params.userid || '');
    var vPu = writeBuf(params.puData || '');
    var vCh = writeBuf(params.Channel_ID || '');
    var vFac = writeBuf(params.factor || '');
    var vMode = writeBuf(params.mode || '');
    var pN = ex.p(128);
    var pDd = ex.p(128);
    ex.t(o, vPid[0], vPid[1]);
    ex.C(o, vTs[0], vTs[1]);
    ex.B(o, vUid[0], vUid[1]);
    ex.v(o, 0, 0);
    ex.D(o, 0, 0);
    ex.A(o, vPu[0], vPu[1]);
    ex.u(o, vCh[0], vCh[1]);
    ex.F(o, vFac[0], vFac[1], pN, 128);
    var n = readCStr(pN);
    var vN = writeBuf(n);
    ex.z(o, vN[0], vN[1]);
    var rc = -1;
    for (var k = 0; k < 20; k++) {
      rc = ex.w(o, pDd, vMode[0]);
      if (rc === 0) break;
    }
    if (rc !== 0) throw new Error('mgReplay failed rc=' + rc);
    var dd = readCStr(pDd);
    ex.E(o, pDd, 64);
    return dd;
  }

  window.__define('migu_p83', function () {
    var args = Array.prototype.slice.call(arguments);
    var name = args.shift();
    return getP83Module().then(function (mod) {
      return instantiateP83(mod);
    }).then(function (fn) {
      return fn.apply(null, [name].concat(args));
    });
  });

  window.__define('migu_gateway_decrypt', function (text) {
    return getGatewayModule().then(function (mod) {
      return gatewayDecrypt(mod, text);
    });
  });

  window.__define('migu_mg_replay', function (params) {
    return Promise.all([getMgprtclModule(), getMgPatch()]).then(function (arr) {
      return mgReplay(arr[0], arr[1], params);
    });
  });
})();
