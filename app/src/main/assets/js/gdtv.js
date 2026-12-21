// 广东广电前端 WASM 签名，逻辑移植自 NestJS src/gdtv/gdtv-signer.service.ts
(function () {
  var UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36';
  var signerPromise = null;

  function createSigner(vendorCode, wasmBytes) {
    var captured = null;
    var noop = function () { return undefined; };
    function Location() {}
    function HTMLElement() {}
    var loc = new Location();
    Object.assign(loc, {
      href: 'https://gdtv.cn/', origin: 'https://gdtv.cn', host: 'gdtv.cn',
      hostname: 'gdtv.cn', protocol: 'https:', pathname: '/', search: '', hash: ''
    });
    var nav = {
      userAgent: UA, platform: 'Win32', language: 'zh-CN',
      languages: ['zh-CN', 'zh'], cookieEnabled: true
    };
    var screenObj = { width: 1920, height: 1080 };
    var docEl = new HTMLElement();
    var doc = {
      location: loc, documentElement: docEl, head: { appendChild: function () {} },
      body: {}, createElement: function () { return {}; }, cookie: ''
    };
    function DummyXHR() {}
    function Window() {}

    // 与 NestJS 版沙箱保持一致：window 需具备 location/document 等属性，且 instanceof Window
    var sandbox = {
      console: { log: noop, info: noop, warn: noop, error: noop, debug: noop, trace: noop, dir: noop, table: noop },
      TextEncoder: TextEncoder,
      TextDecoder: TextDecoder,
      setTimeout: setTimeout,
      clearTimeout: clearTimeout,
      WebAssembly: WebAssembly,
      webpackJsonp: {
        push: function (arr) { captured = arr; }
      },
      location: loc,
      navigator: nav,
      screen: screenObj,
      document: doc,
      XMLHttpRequest: DummyXHR,
      innerWidth: 1440,
      innerHeight: 900,
      Location: Location,
      HTMLElement: HTMLElement
    };
    Object.setPrototypeOf(sandbox, Window.prototype);
    sandbox.Window = Window;
    sandbox.window = sandbox;
    sandbox.self = sandbox;
    sandbox.globalThis = sandbox;

    // vendor/wasm 内部会调用 eval 与 new Function，需保证其看到的 window/location 等为沙箱值
    var SANDBOX_GLOBAL_NAMES = [
      'window', 'self', 'globalThis', 'location', 'navigator', 'screen',
      'document', 'XMLHttpRequest', 'innerWidth', 'innerHeight', 'Window',
      'Location', 'HTMLElement'
    ];
    var SANDBOX_GLOBAL_VALUES = [
      sandbox, sandbox, sandbox, loc, nav, screenObj, doc, DummyXHR, 1440, 900, Window,
      Location, HTMLElement
    ];
    function evalShim(code) {
      var runner = new Function(
        SANDBOX_GLOBAL_NAMES.concat(['__code']).join(','),
        'return eval(__code);'
      );
      return runner.apply(null, SANDBOX_GLOBAL_VALUES.concat([String(code)]));
    }
    function FunctionShim() {
      var args = Array.prototype.slice.call(arguments);
      var body = String(args.pop());
      var params = args.map(String);
      var extraNames = [];
      var extraValues = [];
      for (var i = 0; i < SANDBOX_GLOBAL_NAMES.length; i++) {
        if (params.indexOf(SANDBOX_GLOBAL_NAMES[i]) < 0) {
          extraNames.push(SANDBOX_GLOBAL_NAMES[i]);
          extraValues.push(SANDBOX_GLOBAL_VALUES[i]);
        }
      }
      var factory = new Function(params.concat(extraNames).join(','), body);
      return function () {
        var callArgs = Array.prototype.slice.call(arguments);
        // 声明参数多于实参时需补位，避免与追加的沙箱全局变量错位
        while (callArgs.length < params.length) callArgs.push(undefined);
        callArgs = callArgs.concat(extraValues);
        return factory.apply(this, callArgs);
      };
    }

    var wrapper = new Function(
      'window', 'self', 'globalThis', 'webpackJsonp', 'location', 'navigator',
      'screen', 'document', 'XMLHttpRequest', 'innerWidth', 'innerHeight', 'Window',
      'Location', 'HTMLElement', 'eval', 'Function',
      vendorCode + '\n//# sourceURL=gdtv-vendor.js'
    );
    wrapper(sandbox, sandbox, sandbox, sandbox.webpackJsonp, loc, nav, screenObj, doc, DummyXHR, 1440, 900, Window, Location, HTMLElement, evalShim, FunctionShim);

    if (!captured || !captured[1] || !captured[1][265]) {
      throw new Error('gdtv vendor module 265 not found');
    }
    var moduleObj = { exports: {} };
    captured[1][265].call(moduleObj.exports, moduleObj, moduleObj.exports, function () { return sandbox; });
    var wasmMod = moduleObj.exports;
    wasmMod.initSync(wasmBytes);
    return wasmMod;
  }

  function getSigner() {
    if (!signerPromise) {
      signerPromise = Promise.all([
        window.__loadText('gdtv/gdtv-vendor.js'),
        window.__loadBuffer('gdtv/gdtv-wasm.bin')
      ]).then(function (arr) {
        return WebAssembly.compile(arr[1]).then(function (mod) {
          return createSigner(arr[0], mod);
        });
      });
      signerPromise.catch(function () { signerPromise = null; });
    }
    return signerPromise;
  }

  window.__define('gdtv_sign', function (method, url, deviceId, client, extra) {
    return getSigner().then(function (wasmMod) {
      var map = wasmMod.a(method, url, deviceId, client, extra, undefined);
      var out = {};
      if (map && typeof map.forEach === 'function') {
        map.forEach(function (v, k) { out[String(k)] = String(v); });
      }
      return JSON.stringify(out);
    });
  });
})();
