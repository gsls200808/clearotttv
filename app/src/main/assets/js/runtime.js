// JS/WASM 运行时桥接：Kotlin 通过 __invoke 调用各模块处理器，结果经 AndroidBridge 回传
(function () {
  if (typeof globalThis === 'undefined') { window.globalThis = window; }
  var NativeXHR = window.XMLHttpRequest;
  var handlers = {};
  window.__handlers = handlers;
  window.__define = function (name, fn) { handlers[name] = fn; };

  window.__loadText = function (url) {
    return new Promise(function (resolve, reject) {
      try {
        var xhr = new NativeXHR();
        xhr.open('GET', url, true);
        xhr.onreadystatechange = function () {
          if (xhr.readyState === 4) {
            if (xhr.status === 200 || xhr.status === 0) resolve(xhr.responseText);
            else reject(new Error('loadText failed ' + url + ' status=' + xhr.status));
          }
        };
        xhr.onerror = function () { reject(new Error('loadText error ' + url)); };
        xhr.send();
      } catch (e) { reject(e); }
    });
  };

  window.__loadBuffer = function (url) {
    return new Promise(function (resolve, reject) {
      try {
        var xhr = new NativeXHR();
        xhr.open('GET', url, true);
        xhr.responseType = 'arraybuffer';
        xhr.onreadystatechange = function () {
          if (xhr.readyState === 4) {
            if ((xhr.status === 200 || xhr.status === 0) && xhr.response) {
              resolve(new Uint8Array(xhr.response));
            } else {
              reject(new Error('loadBuffer failed ' + url + ' status=' + xhr.status));
            }
          }
        };
        xhr.onerror = function () { reject(new Error('loadBuffer error ' + url)); };
        xhr.send();
      } catch (e) { reject(e); }
    });
  };

  window.__bytesToBase64 = function (u8) {
    var chunks = [];
    var step = 0x8000;
    for (var i = 0; i < u8.length; i += step) {
      chunks.push(String.fromCharCode.apply(null, u8.subarray(i, Math.min(i + step, u8.length))));
    }
    return btoa(chunks.join(''));
  };

  window.__base64ToBytes = function (b64) {
    var bin = atob(b64 || '');
    var out = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  };

  window.__concatBytes = function (list) {
    var total = 0;
    for (var i = 0; i < list.length; i++) total += list[i].length;
    var out = new Uint8Array(total);
    var off = 0;
    for (var j = 0; j < list.length; j++) {
      out.set(list[j], off);
      off += list[j].length;
    }
    return out;
  };

  window.__invoke = function (id, fn, argsJson) {
    var nativeBridge = window.AndroidBridge;
    Promise.resolve().then(function () {
      var impl = handlers[fn];
      if (!impl) throw new Error('unknown handler: ' + fn);
      var args = JSON.parse(argsJson);
      return impl.apply(null, args);
    }).then(function (res) {
      var out;
      if (typeof res === 'string') out = res;
      else if (res === undefined || res === null) out = '';
      else out = JSON.stringify(res);
      nativeBridge.onResult(id, true, out);
    }, function (err) {
      var msg = err && err.stack ? String(err.stack) : String(err);
      try { nativeBridge.onResult(id, false, msg); } catch (e) { /* ignore */ }
    });
  };

  window.__invokeBytes = function (id, fn, len) {
    var nativeBridge = window.AndroidBridge;
    Promise.resolve().then(function () {
      var impl = handlers[fn];
      if (!impl) throw new Error('unknown handler: ' + fn);
      var input = new Uint8Array(len);
      var step = 0x8000;
      for (var off = 0; off < len; off += step) {
        var n = Math.min(step, len - off);
        var part = window.__base64ToBytes(nativeBridge.getBytesChunk(id, off, n));
        input.set(part, off);
      }
      return impl(input);
    }).then(function (res) {
      if (!(res && typeof res.length === 'number')) {
        throw new Error('handler did not return bytes');
      }
      var step = 0x8000;
      for (var off = 0; off < res.length; off += step) {
        var sub = res.subarray(off, Math.min(off + step, res.length));
        nativeBridge.putBytesChunk(id, off, window.__bytesToBase64(sub));
      }
      nativeBridge.onBytesResult(id, true, '');
    }, function (err) {
      var msg = err && err.stack ? String(err.stack) : String(err);
      try { nativeBridge.onBytesResult(id, false, msg); } catch (e) { /* ignore */ }
    });
  };

  var readyNotified = false;
  function notifyReady() {
    if (readyNotified) return;
    readyNotified = true;
    try {
      if (window.AndroidBridge && window.AndroidBridge.onReady) {
        window.AndroidBridge.onReady();
      }
    } catch (e) { /* ignore */ }
  }
  // 等待 runtime.html 中后续模块脚本全部加载并注册 handler 后再通知原生层
  if (document.readyState === 'complete') {
    notifyReady();
  } else {
    window.addEventListener('load', notifyReady);
    setTimeout(notifyReady, 8000);
  }
})();
