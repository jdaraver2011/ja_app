/* Pair request capture with the visible player and report read-only media-source metadata. */
(() => {
  "use strict";
  if (globalThis.__jaExoHandoffStarted) return;
  globalThis.__jaExoHandoffStarted = true;
  let port;
  try { port = browser.runtime.connect({ name: "ja-exo-frame" }); } catch (_) { return; }
  let nativePort;
  try { nativePort = browser.runtime.connectNative("ja_exo_handoff"); } catch (_) { return; }
  let lastState = null;
  let lastSent = 0;
  let drmDetected = false;
  let lastMediaSourceSignature = "";
  let mediaSourceLogCount = 0;
  let candidateObserved = false;
  let opaqueMseTimer = 0;
  let hlsSourceHookPoll = 0;
  let hlsSourceHookPolls = 0;
  let hlsSourceHookAttached = false;
  let hlsSourceCount = 0;
  let hlsHookFailureLogged = false;
  let configResponseCount = 0;
  let configSourceHintCount = 0;
  let configHookAttached = false;
  let configHookPoll = 0;
  let configHookPolls = 0;
  let configHookFailureLogged = false;
  let mseAppendCount = 0;
  let mseAppendBytes = 0;
  const reportedMediaSources = new Set();
  const pageLoadId = Array.from(crypto.getRandomValues(new Uint8Array(8)), byte => byte.toString(16).padStart(2, "0")).join("");
  const hookedMediaSourcePrototypes = new WeakSet();
  const hookedHlsPrototypes = new WeakSet();
  const hookedSourceBufferPrototypes = new WeakSet();
  const hookedFetchFunctions = new WeakSet();
  const hookedXhrPrototypes = new WeakSet();
  const xhrRequestInfo = new WeakMap();
  const MAX_CONFIG_RESPONSE_SCANS = 12;
  const MAX_CONFIG_RESPONSE_BYTES = 96 * 1024;
  const MAX_CONFIG_SOURCE_HINTS = 24;
  const MAX_CONFIG_URLS_PER_RESPONSE = 8;

  function nativeDiagnostic(stage, fields = {}) {
    const message = {
      type: "HANDOFF_DIAGNOSTIC", stage: String(stage || "unknown").slice(0, 32), pageLoadId,
      frameHost: String(location.host || "unknown").slice(0, 180),
      frameOrigin: String(location.origin || "unknown").slice(0, 200),
      ...fields
    };
    try { nativePort.postMessage(message); }
    catch (error) { try { console.warn("[JA_EXO_DIAG] native-message-failed", String(error).slice(0, 100)); } catch (_) {} }
  }

  // This is context only, not proof that media requests came from a worker.
  // Keep the signal scalar so it is safe across GeckoView's native bridge.
  try {
    nativeDiagnostic("WORKER_CONTEXT", {
      decision: "observed",
      reason: "document-service-worker-controller-state",
      serviceWorkerControlled: !!(navigator.serviceWorker && navigator.serviceWorker.controller)
    });
  } catch (_) {}

  function activePlayerFrame() {
    const videos = Array.from(document.querySelectorAll("video"));
    if (!videos.length) return { active: false, reason: "no-video-element", videoCount: 0 };
    let sawVisible = false;
    let sawLarge = false;
    for (const video of videos) {
      const rect = video.getBoundingClientRect();
      const style = getComputedStyle(video);
      const onScreen = rect.bottom > 0 && rect.right > 0 && rect.top < innerHeight && rect.left < innerWidth &&
        style.display !== "none" && style.visibility !== "hidden" && Number(style.opacity || 1) > 0;
      if (!onScreen) continue;
      sawVisible = true;
      const largeEnough = rect.width >= 240 && rect.height >= 135;
      if (!largeEnough) continue;
      sawLarge = true;
      const ready = video.videoWidth >= 240 || video.readyState > 0 || !!video.currentSrc;
      if (ready) return { active: true, reason: "visible-video-ready", videoCount: videos.length };
    }
    if (!sawVisible) return { active: false, reason: "video-not-visible", videoCount: videos.length };
    if (!sawLarge) return { active: false, reason: "video-below-minimum-size", videoCount: videos.length };
    return { active: false, reason: "visible-video-not-ready", videoCount: videos.length };
  }
  function reportVideoSources() {
    for (const video of Array.from(document.querySelectorAll("video")).slice(0, 8)) {
      let source = "";
      try { source = String(video.currentSrc || video.src || ""); } catch (_) {}
      let host = "unknown", pathSuffix = "unknown", scheme = "none";
      try {
        const parsed = new URL(source, location.href);
        scheme = parsed.protocol.replace(":", "").slice(0, 16) || "none";
        host = parsed.host.toLowerCase().slice(0, 100) || "unknown";
        const match = parsed.pathname.match(/\.([a-z0-9]{1,8})$/i);
        pathSuffix = match ? `.${match[1].toLowerCase()}` : "<no-extension>";
      } catch (_) {}
      const hasSrcObject = !!video.srcObject;
      const srcObjectType = hasSrcObject ? String(video.srcObject.constructor && video.srcObject.constructor.name || "set").slice(0, 32) : "none";
      const signature = [scheme, host, pathSuffix, hasSrcObject, srcObjectType, video.videoWidth, video.videoHeight].join("|");
      if (signature !== lastMediaSourceSignature) {
        lastMediaSourceSignature = signature;
        if (mediaSourceLogCount < 24) {
          mediaSourceLogCount++;
          nativeDiagnostic("VIDEO_SOURCE", { decision: "observed", reason: source.startsWith("blob:") ? "blob-media-source" :
            (hasSrcObject ? "src-object" : "video-url"), scheme, host, pathSuffix, hasSrcObject, srcObjectType,
            width: Number(video.videoWidth) || 0, height: Number(video.videoHeight) || 0,
            readyState: Number(video.readyState) || 0, videoCount: document.querySelectorAll("video").length });
        }
      }
      if (!hasSrcObject && /^https?:/i.test(source) && !reportedMediaSources.has(source) && reportedMediaSources.size < 8) {
        reportedMediaSources.add(source);
        try { port.postMessage({ type: "MEDIA_ELEMENT_SOURCE", url: source, pageLoadId }); } catch (_) {}
      }
      if (source.startsWith("blob:") && !candidateObserved && !opaqueMseTimer) {
        opaqueMseTimer = setTimeout(() => {
          opaqueMseTimer = 0;
          if (!candidateObserved && !drmDetected) nativeDiagnostic("HANDOFF_INELIGIBLE", {
            decision: "not-eligible", reason: "opaque-mse-no-playlist-exposed", scheme: "blob",
            srcObjectType, width: Number(video.videoWidth) || 0, height: Number(video.videoHeight) || 0
          });
        }, 20000);
      }
    }
  }
  function hookMediaSourceBuffers() {
    try {
      const page = window.wrappedJSObject;
      const proto = page && page.MediaSource && page.MediaSource.prototype;
      const original = proto && proto.addSourceBuffer;
      if (typeof exportFunction !== "function" || typeof original !== "function" || hookedMediaSourcePrototypes.has(proto)) return;
      proto.addSourceBuffer = exportFunction(function (mime) {
        if (mediaSourceLogCount < 24) {
          mediaSourceLogCount++;
          nativeDiagnostic("MSE_SOURCE_BUFFER", { decision: "observed", reason: "addSourceBuffer",
            mime: String(mime || "unknown").slice(0, 120), sourceBufferIndex: mediaSourceLogCount });
        }
        return original.call(this, mime);
      }, window);
      hookedMediaSourcePrototypes.add(proto);
    } catch (_) {
      nativeDiagnostic("MSE_HOOK", { decision: "unavailable", reason: "page-context-hook-failed" });
    }
  }
  function configFieldIsMediaRelated(key) {
    const folded = String(key || "").replace(/([a-z0-9])([A-Z])/g, "$1_$2")
      .replace(/\[[^\]]*\]/g, "_").replace(/[.]/g, "_").toLowerCase();
    return /(^|[_-])(file|src|source|sources|stream|hls|playlist|manifest|dash|media|video|url)([_-]|$)/.test(folded) ||
      /^(file|src|source|sources|stream|hls|playlist|manifest|dash|media|video|url)(url|src|file|source|playlist|manifest)?$/.test(folded);
  }
  function collectPageConfigUrls(text, baseUrl) {
    const normalized = String(text || "").slice(0, MAX_CONFIG_RESPONSE_BYTES)
      .replace(/\\\//g, "/").replace(/\\u002[fF]/g, "/").replace(/&amp;/gi, "&");
    const urls = new Map();
    const add = (raw, field, requireMediaField = true) => {
      const value = String(raw || "").trim().replace(/[\\\"'<>),;]+$/g, "");
      if (!value || value.length > 4096 || (requireMediaField && !configFieldIsMediaRelated(field) && !/\.(?:m3u8|mpd)(?:\?|$)/i.test(value))) return;
      if (!/^(?:https?:)?\/\//i.test(value) && !/^(?:\/|\.\.?\/)/.test(value)) return;
      try {
        const resolved = new URL(value, baseUrl);
        if (!/^https?:$/.test(resolved.protocol)) return;
        const key = resolved.origin.toLowerCase() + resolved.pathname;
        if (!urls.has(key)) urls.set(key, { url: resolved.href, field: String(field || "source").slice(0, 96) });
      } catch (_) {}
    };
    for (const match of normalized.matchAll(/(?:https?:)?\/\/[^\s"'<>\\]+?\.(?:m3u8|mpd)(?:\?[^\s"'<>\\]*)?/gi))
      add(match[0], "manifest-url", false);
    let jsonKeys = "";
    let parsedJson = false;
    try {
      const data = JSON.parse(normalized);
      parsedJson = true;
      if (data && typeof data === "object" && !Array.isArray(data)) {
        jsonKeys = Object.keys(data).slice(0, 16)
          .map(key => String(key).replace(/[^a-zA-Z0-9_.-]/g, "_").slice(0, 32)).join(",");
      }
      let visited = 0;
      const visit = (value, path = "", key = "", depth = 0) => {
        if (depth > 8 || visited >= 512 || urls.size >= MAX_CONFIG_URLS_PER_RESPONSE || value == null) return;
        visited++;
        if (typeof value === "string") {
          add(value, path || key);
        } else if (Array.isArray(value)) {
          value.slice(0, 24).forEach((item, index) => visit(item, path + "[" + index + "]", key, depth + 1));
        } else if (typeof value === "object") {
          Object.entries(value).slice(0, 48).forEach(([childKey, child]) => {
            const safeKey = String(childKey).replace(/[^a-zA-Z0-9_.-]/g, "_").slice(0, 32);
            visit(child, path ? path + "." + safeKey : safeKey, childKey, depth + 1);
          });
        }
      };
      visit(data);
    } catch (_) {}
    return { references: Array.from(urls.values()).slice(0, MAX_CONFIG_URLS_PER_RESPONSE), jsonKeys, parsedJson };
  }
  function reportPageConfigBody(text, responseUrl, contentType, status, via, truncated = false) {
    if (configResponseCount >= MAX_CONFIG_RESPONSE_SCANS) return;
    configResponseCount++;
    const body = String(text || "").slice(0, MAX_CONFIG_RESPONSE_BYTES);
    const scan = collectPageConfigUrls(body, responseUrl);
    let host = "unknown", pathSuffix = "<invalid-url>";
    try {
      const parsed = new URL(responseUrl);
      host = parsed.host.toLowerCase().slice(0, 180);
      pathSuffix = (parsed.pathname.match(/\.([a-z0-9]{1,8})$/i) || [])[0] || "<no-extension>";
    } catch (_) {}
    nativeDiagnostic("CONFIG_RESPONSE_SUMMARY", { decision: scan.parsedJson ? "parsed" : "not-json",
      reason: scan.references.length ? "bounded-config-url-scan" : "no-media-url-field-found",
      via, host, pathSuffix, contentType: String(contentType || "unknown").split(";")[0].slice(0, 80),
      status: Number(status) || 0, bodyBytesInspected: body.length, bodyTruncated: truncated,
      referenceCount: scan.references.length, jsonKeys: scan.jsonKeys || "none" });
    for (const reference of scan.references) {
      if (configSourceHintCount >= MAX_CONFIG_SOURCE_HINTS) break;
      configSourceHintCount++;
      try {
        port.postMessage({ type: "CONFIG_SOURCE_HINT", url: reference.url, field: reference.field,
          responseUrl: String(responseUrl || "").slice(0, 4096), responseStatus: Number(status) || 0,
          responseContentType: String(contentType || "unknown").slice(0, 96), bodyBytesInspected: body.length,
          bodyTruncated: !!truncated, via, pageLoadId });
      } catch (_) { /* A missed hint never affects the page or network response. */ }
    }
  }
  async function inspectFetchConfigResponse(response, requestedUrl) {
    try {
      const type = String(response.headers && response.headers.get("content-type") || "").toLowerCase();
      if (!/(?:application\/(?:[^;]+\+)?json|text\/plain)/.test(type) || response.type === "opaque") return;
      const lengthText = response.headers && response.headers.get("content-length");
      const knownLength = /^\d+$/.test(String(lengthText || "")) ? Number(lengthText) : null;
      if (knownLength != null && knownLength > MAX_CONFIG_RESPONSE_BYTES) {
        reportPageConfigBody("", response.url || requestedUrl, type, response.status, "fetch", true);
        return;
      }
      const clone = response.clone();
      const reader = clone.body && clone.body.getReader ? clone.body.getReader() : null;
      if (!reader) {
        const text = await clone.text();
        reportPageConfigBody(text.slice(0, MAX_CONFIG_RESPONSE_BYTES), response.url || requestedUrl,
          type, response.status, "fetch", text.length > MAX_CONFIG_RESPONSE_BYTES);
        return;
      }
      const chunks = [];
      let byteCount = 0;
      let truncated = false;
      while (byteCount < MAX_CONFIG_RESPONSE_BYTES) {
        const result = await reader.read();
        if (result.done) break;
        const chunk = result.value;
        if (!chunk) continue;
        const take = Math.min(chunk.byteLength, MAX_CONFIG_RESPONSE_BYTES - byteCount);
        chunks.push(new Uint8Array(chunk.buffer, chunk.byteOffset, take));
        byteCount += take;
        if (take < chunk.byteLength || byteCount >= MAX_CONFIG_RESPONSE_BYTES) {
          truncated = true;
          try { await reader.cancel(); } catch (_) {}
          break;
        }
      }
      const bytes = new Uint8Array(byteCount);
      let offset = 0;
      for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.length; }
      reportPageConfigBody(new TextDecoder("utf-8", { fatal: false }).decode(bytes),
        response.url || requestedUrl, type, response.status, "fetch", truncated);
    } catch (_) { /* Cloning/reading is diagnostic-only and must never affect fetch. */ }
  }
  function inspectXhrConfigResponse(xhr, info) {
    try {
      if (!info || configResponseCount >= MAX_CONFIG_RESPONSE_SCANS) return;
      const type = String(xhr.getResponseHeader("content-type") || "").toLowerCase();
      if (!/(?:application\/(?:[^;]+\+)?json|text\/plain)/.test(type)) return;
      let text = "";
      if (xhr.responseType === "json" && xhr.response != null) text = JSON.stringify(xhr.response);
      else if (!xhr.responseType || xhr.responseType === "text") text = String(xhr.responseText || "");
      else return;
      reportPageConfigBody(text.slice(0, MAX_CONFIG_RESPONSE_BYTES), xhr.responseURL || info.url,
        type, xhr.status, "xhr", text.length > MAX_CONFIG_RESPONSE_BYTES);
    } catch (_) { /* Invalid responseType access or a closed XHR is ignored. */ }
  }
  function hookPageConfigResponses() {
    try {
      const page = window.wrappedJSObject;
      if (!page || typeof exportFunction !== "function") throw new Error("page-context-unavailable");
      let attached = false;
      const originalFetch = page.fetch;
      if (typeof originalFetch === "function" && !hookedFetchFunctions.has(originalFetch)) {
        const wrappedFetch = exportFunction(function (input, init) {
          let requestedUrl = "";
          try { requestedUrl = String(input && input.url || input || ""); } catch (_) {}
          const result = originalFetch.apply(this, arguments);
          try { result.then(response => { void inspectFetchConfigResponse(response, requestedUrl); }, () => {}); } catch (_) {}
          return result;
        }, window);
        page.fetch = wrappedFetch;
        hookedFetchFunctions.add(wrappedFetch);
        attached = true;
      }
      const xhrProto = page.XMLHttpRequest && page.XMLHttpRequest.prototype;
      if (xhrProto && !hookedXhrPrototypes.has(xhrProto)) {
        const originalOpen = xhrProto.open;
        const originalSend = xhrProto.send;
        if (typeof originalOpen === "function" && typeof originalSend === "function") {
          xhrProto.open = exportFunction(function (method, url) {
            try { xhrRequestInfo.set(this, { method: String(method || "GET").toUpperCase().slice(0, 8), url: String(url || "") }); } catch (_) {}
            return originalOpen.apply(this, arguments);
          }, window);
          xhrProto.send = exportFunction(function () {
            const info = xhrRequestInfo.get(this);
            if (info && configResponseCount < MAX_CONFIG_RESPONSE_SCANS) {
              try {
                const xhr = this;
                xhr.addEventListener("loadend", exportFunction(function () { inspectXhrConfigResponse(xhr, info); }, window), { once: true });
              } catch (_) {}
            }
            return originalSend.apply(this, arguments);
          }, window);
          hookedXhrPrototypes.add(xhrProto);
          attached = true;
        }
      }
      if (attached && !configHookAttached) {
        configHookAttached = true;
        nativeDiagnostic("PAGE_CONFIG_HOOK", { decision: "attached", reason: "fetch-and-xhr-json-inspection",
          maxResponses: MAX_CONFIG_RESPONSE_SCANS, maxBytes: MAX_CONFIG_RESPONSE_BYTES });
      }
      return attached;
    } catch (_) {
      if (!configHookFailureLogged) {
        configHookFailureLogged = true;
        nativeDiagnostic("PAGE_CONFIG_HOOK", { decision: "unavailable", reason: "page-context-hook-failed" });
      }
      return false;
    }
  }
  function hookSourceBufferAppends() {
    try {
      const page = window.wrappedJSObject;
      const proto = page && page.SourceBuffer && page.SourceBuffer.prototype;
      const original = proto && proto.appendBuffer;
      if (typeof exportFunction !== "function" || typeof original !== "function" || hookedSourceBufferPrototypes.has(proto)) return;
      proto.appendBuffer = exportFunction(function (data) {
        try {
          const length = Number(data && data.byteLength) || 0;
          mseAppendCount++;
          mseAppendBytes += length;
          if (mseAppendCount <= 12) {
            let prefix = "none";
            if (length > 0) {
              const view = ArrayBuffer.isView(data) ? new Uint8Array(data.buffer, data.byteOffset, Math.min(8, length)) :
                data instanceof ArrayBuffer ? new Uint8Array(data, 0, Math.min(8, length)) : null;
              if (view) prefix = Array.from(view).map(value => value.toString(16).padStart(2, "0")).join("");
            }
            nativeDiagnostic("MSE_APPEND", { decision: "observed", reason: "source-buffer-append",
              appendIndex: mseAppendCount, appendBytes: length, cumulativeBytes: mseAppendBytes, prefixHex: prefix });
          } else if (mseAppendCount === 13) {
            nativeDiagnostic("MSE_APPEND_SUMMARY", { decision: "capped", reason: "per-frame-append-log-limit",
              appendCount: mseAppendCount, cumulativeBytes: mseAppendBytes });
          }
        } catch (_) { /* Diagnostics never alter media bytes or append behavior. */ }
        return original.apply(this, arguments);
      }, window);
      hookedSourceBufferPrototypes.add(proto);
    } catch (_) { nativeDiagnostic("MSE_APPEND_HOOK", { decision: "unavailable", reason: "page-context-hook-failed" }); }
  }
  function hookHlsLoadSource() {
    try {
      const page = window.wrappedJSObject;
      const hls = page && page.Hls;
      const proto = hls && hls.prototype;
      const original = proto && proto.loadSource;
      if (!proto || typeof original !== "function" || hookedHlsPrototypes.has(proto)) return false;
      if (typeof exportFunction !== "function") {
        if (!hlsHookFailureLogged) {
          hlsHookFailureLogged = true;
          nativeDiagnostic("HLSJS_HOOK", { decision: "unavailable", reason: "export-function-missing" });
        }
        return false;
      }
      proto.loadSource = exportFunction(function (sourceUrl) {
        if (hlsSourceCount < 8 && !drmDetected) {
          hlsSourceCount++;
          try {
            const resolved = new URL(String(sourceUrl || ""), location.href);
            if (["http:", "https:"].includes(resolved.protocol)) {
              port.postMessage({ type: "HLSJS_LOAD_SOURCE", url: resolved.href, pageLoadId });
              candidateObserved = true;
              if (opaqueMseTimer) { clearTimeout(opaqueMseTimer); opaqueMseTimer = 0; }
              nativeDiagnostic("HLSJS_LOAD_SOURCE", { decision: "observed", reason: "hls-prototype-loadSource",
                scheme: resolved.protocol.slice(0, -1), host: resolved.host.slice(0, 180),
                pathSuffix: (resolved.pathname.match(/\.([a-z0-9]{1,8})$/i) || [])[0] || "<no-extension>",
                queryKeys: Array.from(new Set(Array.from(resolved.searchParams.keys()).slice(0, 12))).join(",") || "none",
                via: "page-context-hook" });
            } else {
              nativeDiagnostic("HLSJS_LOAD_SOURCE", { decision: "not-eligible", reason: "non-http-manifest-url",
                scheme: resolved.protocol.slice(0, 16), via: "page-context-hook" });
            }
          } catch (_) {
            nativeDiagnostic("HLSJS_LOAD_SOURCE", { decision: "not-eligible", reason: "invalid-manifest-url",
              via: "page-context-hook" });
          }
        }
        return original.call(this, sourceUrl);
      }, window);
      hookedHlsPrototypes.add(proto);
      hlsSourceHookAttached = true;
      nativeDiagnostic("HLSJS_HOOK", { decision: "attached", reason: "prototype-loadSource-hooked" });
      if (hlsSourceHookPoll) { clearInterval(hlsSourceHookPoll); hlsSourceHookPoll = 0; }
      return true;
    } catch (_) {
      if (!hlsHookFailureLogged) {
        hlsHookFailureLogged = true;
        nativeDiagnostic("HLSJS_HOOK", { decision: "unavailable", reason: "page-context-hook-failed" });
      }
      return false;
    }
  }
  function publishState(force = false) {
    const state = activePlayerFrame();
    const active = state.active;
    const at = Date.now();
    if (!force && active === lastState && at - lastSent < 2000) return;
    lastState = active;
    lastSent = at;
    try { port.postMessage({ type: "FRAME_STATE", active, reason: state.reason, videoCount: state.videoCount, pageLoadId }); } catch (_) {}
  }
  const playSignalAt = new WeakMap();
  document.addEventListener("play", event => {
    const video = event.target;
    if (!video || String(video.tagName || "").toLowerCase() !== "video") return;
    const at = Date.now();
    if (at - (playSignalAt.get(video) || 0) < 750) return;
    playSignalAt.set(video, at);
    let sourceScheme = "unknown", sourceHost = "unknown", sourceSuffix = "unknown";
    try {
      const source = new URL(String(video.currentSrc || video.src || ""), location.href);
      sourceScheme = source.protocol.replace(":", "").slice(0, 16) || "unknown";
      sourceHost = source.host.toLowerCase().slice(0, 120) || "unknown";
      const match = source.pathname.match(/\.([a-z0-9]{1,8})$/i);
      sourceSuffix = match ? `.${match[1].toLowerCase()}` : "<no-extension>";
    } catch (_) {}
    try { port.postMessage({ type: "MEDIA_PLAY_SIGNAL", pageLoadId, trustedEvent: event.isTrusted === true,
      sourceScheme, sourceHost, sourceSuffix }); } catch (_) {}
    publishState(true);
  }, true);
  port.onMessage.addListener(message => {
    if (!message) return;
    if (message.type === "GECKO_HEADER_PROFILE") {
      try {
        nativePort.postMessage({ type: "GECKO_HEADER_PROFILE",
          pageLoadId: String(message.pageLoadId || "").slice(0, 48),
          origin: String(message.origin || "").slice(0, 512),
          headersJson: String(message.headersJson || "[]").slice(0, 24000) });
      } catch (_) { /* Header learning is best-effort; do not disturb the page. */ }
      return;
    }
    if (message.type === "HLS_ROUTE_OBSERVATION") {
      const expectedUrl = String(message.expectedUrl || "").slice(0, 4096);
      const actualUrl = String(message.actualUrl || "").slice(0, 4096);
      const status = Number(message.status) || 0;
      const role = String(message.role || "unknown").slice(0, 24);
      if (expectedUrl && actualUrl && [200, 206].includes(status)) {
        try { nativePort.postMessage({ type: "HLS_ROUTE_OBSERVATION", pageLoadId,
          expectedUrl, actualUrl, status, role }); } catch (_) {}
      }
      return;
    }
    if (message.type === "HANDOFF_DIAGNOSTIC") {
      const flat = {};
      for (const [key, value] of Object.entries(message)) {
        if (key === "type" || key === "frameHost" || key === "frameOrigin") continue;
        if (["string", "number", "boolean"].includes(typeof value)) flat[key] = value;
      }
      nativeDiagnostic(String(message.stage || "unknown"), flat);
      return;
    }
    if (message.type !== "STREAM_CANDIDATE") return;
    candidateObserved = true;
    if (opaqueMseTimer) { clearTimeout(opaqueMseTimer); opaqueMseTimer = 0; }
    if (drmDetected) {
      nativeDiagnostic("CANDIDATE_SKIPPED", { decision: "not-eligible", reason: "drm-detected" });
      return;
    }
    try {
      nativePort.postMessage({ ...message, pageLoadId, frameUrl: location.href });
    } catch (error) { nativeDiagnostic("FORWARDED", { decision: "failed", reason: "native-candidate-post-failed",
      error: String(error && error.message || "unknown").slice(0, 100) }); }
  });
  nativePort.onMessage.addListener(message => {
    if (!message) return;
    if (message.type === "HANDOFF_HMAC_KEY") {
      try { port.postMessage({ type: "HANDOFF_HMAC_KEY", keyBase64: String(message.keyBase64 || ""),
        hmacComparisonActive: message.hmacComparisonActive === true,
        hmacComparisonWindowMs: Number(message.hmacComparisonWindowMs) || 0,
        vidsrcEndpointDiagnostics: message.vidsrcEndpointDiagnostics === true,
        providerId: String(message.providerId || "") }); } catch (_) {}
      return;
    }
    if (message.type === "CLEAR_HANDOFF_HMAC_KEY") {
      try { port.postMessage({ type: "CLEAR_HANDOFF_HMAC_KEY" }); } catch (_) {}
      return;
    }
    if (message.type === "PAUSE_WEB_MEDIA") {
      try { port.postMessage({ type: "HANDOFF_STATE", active: true }); } catch (_) {}
      const videos = Array.from(document.querySelectorAll("video"));
      let playing = 0;
      for (const video of videos) {
        if (!video.paused && !video.ended) playing++;
        try { video.pause(); } catch (_) {}
      }
      try { nativePort.postMessage({ type: "WEB_MEDIA_PAUSED", videoCount: videos.length, playingCount: playing }); } catch (_) {}
      return;
    }
    if (message.type === "RESUME_WEB_MEDIA") {
      if (message.hmacKeyBase64) {
        try { port.postMessage({ type: "HANDOFF_HMAC_KEY", keyBase64: String(message.hmacKeyBase64),
          hmacComparisonActive: message.hmacComparisonActive === true,
          hmacComparisonWindowMs: Number(message.hmacComparisonWindowMs) || 0,
          vidsrcEndpointDiagnostics: message.vidsrcEndpointDiagnostics === true,
          providerId: String(message.providerId || "") }); } catch (_) {}
      }
      const videos = Array.from(document.querySelectorAll("video"));
      Promise.all(videos.map(video => {
        if (video.ended || !video.currentSrc) return Promise.resolve(false);
        try { return Promise.resolve(video.play()).then(() => true, () => false); }
        catch (_) { return Promise.resolve(false); }
      })).then(results => {
        const resumedCount = results.filter(Boolean).length;
        try { port.postMessage({ type: "HANDOFF_STATE", active: false }); } catch (_) {}
        try { nativePort.postMessage({ type: "WEB_MEDIA_RESUMED", videoCount: videos.length, resumedCount }); } catch (_) {}
        publishState(true);
      });
    }
  });
  nativePort.postMessage({ type: "FRAME_CAPTURE_READY", frameUrl: location.href });
  document.addEventListener("encrypted", event => {
    drmDetected = true;
    nativeDiagnostic("DRM_DETECTED", { decision: "not-eligible", reason: "encrypted-media-event",
      initDataType: String(event && event.initDataType || "unknown").slice(0, 48) });
  }, true);
  try {
    const pageNavigator = window.wrappedJSObject && window.wrappedJSObject.navigator;
    const original = pageNavigator && pageNavigator.requestMediaKeySystemAccess;
    if (typeof exportFunction === "function" && typeof original === "function") {
      pageNavigator.requestMediaKeySystemAccess = exportFunction(function (keySystem, configurations) {
        nativeDiagnostic("DRM_DETECTED", { decision: "key-system-request", reason: "requestMediaKeySystemAccess",
          keySystem: String(keySystem || "unknown").slice(0, 80) });
        return original.call(this, keySystem, configurations);
      }, window);
    }
  } catch (_) {}
  port.onDisconnect.addListener(() => {
    if (opaqueMseTimer) clearTimeout(opaqueMseTimer);
    if (hlsSourceHookPoll) clearInterval(hlsSourceHookPoll);
    if (configHookPoll) clearInterval(configHookPoll);
    try { observer.disconnect(); } catch (_) {}
  });

  const observer = new MutationObserver(records => {
    publishState();
    if (records.some(record => record.type === "attributes" ||
        Array.from(record.addedNodes || []).some(node => node.nodeType === Node.ELEMENT_NODE &&
          (node.matches?.("video,source") || node.querySelector?.("video,source"))))) reportVideoSources();
  });
  function start() {
    if (document.documentElement) observer.observe(document.documentElement, {
      childList: true, subtree: true, attributes: true, attributeFilter: ["src"]
    });
    document.addEventListener("play", () => publishState(true), true);
    document.addEventListener("loadedmetadata", () => publishState(true), true);
    document.addEventListener("loadedmetadata", reportVideoSources, true);
    document.addEventListener("emptied", reportVideoSources, true);
    document.addEventListener("play", reportVideoSources, true);
    window.addEventListener("resize", () => publishState(true), { passive: true });
    publishState(true);
    hookMediaSourceBuffers();
    hookSourceBufferAppends();
    hookPageConfigResponses();
    if (!configHookAttached) {
      configHookPoll = setInterval(() => {
        configHookPolls++;
        if (hookPageConfigResponses()) {
          clearInterval(configHookPoll);
          configHookPoll = 0;
          return;
        }
        if (configHookPolls >= 120) {
          clearInterval(configHookPoll);
          configHookPoll = 0;
          nativeDiagnostic("PAGE_CONFIG_HOOK", { decision: "not-found", reason: "fetch-xhr-prototype-not-exposed-within-30s" });
        }
      }, 250);
    }
    hookHlsLoadSource();
    if (!hlsSourceHookAttached) {
      hlsSourceHookPoll = setInterval(() => {
        hlsSourceHookPolls++;
        if (hookHlsLoadSource()) return;
        if (hlsSourceHookPolls >= 120) {
          clearInterval(hlsSourceHookPoll);
          hlsSourceHookPoll = 0;
          nativeDiagnostic("HLSJS_HOOK", { decision: "not-found", reason: "Hls-global-not-exposed-within-30s" });
        }
      }, 250);
    }
    reportVideoSources();
    const poll = setInterval(() => publishState(), 1000);
    window.addEventListener("pagehide", () => {
      clearInterval(poll);
      if (hlsSourceHookPoll) clearInterval(hlsSourceHookPoll);
      if (configHookPoll) clearInterval(configHookPoll);
      if (opaqueMseTimer) clearTimeout(opaqueMseTimer);
      observer.disconnect();
    }, { once: true });
  }
  if (document.documentElement) start();
  else document.addEventListener("DOMContentLoaded", start, { once: true });
})();
