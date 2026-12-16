(function (global) {
  function pageHref() {
    return global.location && global.location.href ? global.location.href : "http://wled.local/";
  }

  function resolveUrl(url, base) {
    try {
      return new URL(url, base || pageHref());
    } catch (e) {
      return null;
    }
  }

  function isDeviceUrl(url, base) {
    const target = resolveUrl(url, base);
    const page = resolveUrl(base || pageHref(), base || pageHref());
    if (!target || !page) return false;
    if (page.protocol === "wled-ble:") return target.protocol === "wled-ble:";
    if (!global.__wledBleActive) return false;
    const sameHost = target.host === page.host;
    const http = target.protocol === "http:" || target.protocol === "https:";
    return sameHost && http;
  }

  function classifyWsSend(text) {
    if (text === "p") return { kind: "pong" };
    if (typeof text !== "string") return { kind: "ignore" };
    let obj;
    try {
      obj = JSON.parse(text);
    } catch (e) {
      return { kind: "forward", text: text };
    }
    if (obj && Object.keys(obj).length === 1 && (obj.lv === true || obj.lv === false)) {
      return { kind: "ignore" };
    }
    return { kind: "forward", text: text };
  }

  function install(bridge) {
    if (!bridge || global.__wledBleInstalled) return;
    global.__wledBleInstalled = true;
    const sockets = new Set();

    function dispatch(text) {
      sockets.forEach(function (ws) {
        if (typeof ws.onmessage === "function") ws.onmessage({ data: text });
      });
    }

    global.__wledBlePush = dispatch;
    global.__wledBleDone = function (id, status, mime, body) {
      const pending = global.__wledBlePending && global.__wledBlePending[id];
      if (!pending) return;
      delete global.__wledBlePending[id];
      pending({ status: status, mime: mime, body: body });
    };

    function callNative(method, url, body) {
      return new Promise(function (resolve) {
        const id = (global.__wledBleSeq = (global.__wledBleSeq || 0) + 1);
        global.__wledBlePending = global.__wledBlePending || {};
        global.__wledBlePending[id] = resolve;
        bridge.request(id, method, String(url), body == null ? "" : String(body));
      });
    }

    const origFetch = global.fetch;
    if (typeof origFetch === "function") {
      global.fetch = function (input, init) {
        const url = typeof input === "string" ? input : input && input.url;
        if (!isDeviceUrl(url)) return origFetch.apply(this, arguments);
        const method = (init && init.method) || (input && input.method) || "GET";
        const body = init && typeof init.body === "string" ? init.body : "";
        return callNative(method, url, body).then(function (res) {
          return new Response(res.body, {
            status: res.status,
            headers: { "Content-Type": res.mime || "application/octet-stream" },
          });
        });
      };
    }

    if (typeof global.XMLHttpRequest === "function") {
      const proto = global.XMLHttpRequest.prototype;
      const origOpen = proto.open;
      const origSend = proto.send;
      proto.open = function (method, url) {
        this.__wledMethod = method;
        this.__wledUrl = url;
        return origOpen.apply(this, arguments);
      };
      proto.send = function (body) {
        if (!isDeviceUrl(this.__wledUrl)) return origSend.apply(this, arguments);
        const xhr = this;
        const payload = typeof body === "string" ? body : "";
        callNative(xhr.__wledMethod || "GET", xhr.__wledUrl, payload).then(function (res) {
          xhr.status = res.status;
          xhr.responseText = res.body;
          xhr.response = res.body;
          xhr.readyState = 4;
          if (typeof xhr.onreadystatechange === "function") xhr.onreadystatechange();
          if (typeof xhr.onload === "function") xhr.onload();
        });
      };
    }

    if (typeof global.WebSocket === "function") {
      const OrigWS = global.WebSocket;
      function DeviceSocket(url) {
        this.url = url;
        this.readyState = 0;
        const self = this;
        sockets.add(self);
        setTimeout(function () {
          self.readyState = 1;
          if (typeof self.onopen === "function") self.onopen({ type: "open" });
        }, 0);
      }
      DeviceSocket.prototype.send = function (data) {
        const kind = classifyWsSend(typeof data === "string" ? data : null);
        if (kind.kind === "pong") {
          if (typeof this.onmessage === "function") this.onmessage({ data: "pong" });
          return;
        }
        if (kind.kind === "ignore") return;
        callNative("WS", this.url, kind.text).then(function (res) {
          if (res.body) dispatch(res.body);
        });
      };
      DeviceSocket.prototype.close = function () {
        this.readyState = 3;
        sockets.delete(this);
      };
      DeviceSocket.CONNECTING = 0;
      DeviceSocket.OPEN = 1;
      DeviceSocket.CLOSING = 2;
      DeviceSocket.CLOSED = 3;
      global.WebSocket = function (url, protocols) {
        if (!isDeviceUrl(url)) return new OrigWS(url, protocols);
        return new DeviceSocket(url);
      };
      global.WebSocket.prototype = DeviceSocket.prototype;
      global.WebSocket.CONNECTING = 0;
      global.WebSocket.OPEN = 1;
      global.WebSocket.CLOSING = 2;
      global.WebSocket.CLOSED = 3;
    }

    if (typeof global.document !== "undefined") {
      global.document.addEventListener("submit", function (event) {
        const form = event.target;
        if (!form || !form.action || !isDeviceUrl(form.action)) return;
        event.preventDefault();
        const params = new URLSearchParams(new FormData(form));
        callNative("POST", form.action, params.toString()).then(function (res) {
          global.document.open();
          global.document.write(res.body);
          global.document.close();
        });
      }, true);
    }
  }

  const api = { isDeviceUrl: isDeviceUrl, classifyWsSend: classifyWsSend, install: install };
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (global.document && (global.__wledBleActive || (global.location && global.location.protocol === "wled-ble:"))) {
    const iosBridge = global.webkit && global.webkit.messageHandlers && global.webkit.messageHandlers.wledBle;
    const bridge = global.WledBleNative || (iosBridge && {
      request: function (id, method, url, body) {
        iosBridge.postMessage({ id: id, method: method, url: url, body: body });
      },
    });
    install(bridge);
  }
})(typeof window !== "undefined" ? window : globalThis);
