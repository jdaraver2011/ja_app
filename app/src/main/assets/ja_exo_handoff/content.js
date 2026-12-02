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
  let pageNetworkHookAttached = false;
  let pageNetworkHookPoll = 0;
  let pageNetworkHookPolls = 0;
  let pageNetworkEvents = 0;
  let pageNetworkTruncated = 0;
  let playerLibrariesReported = false;
  const reportedMediaSources = new Set();
  const pageLoadId = Array.from(crypto.getRandomValues(new Uint8Array(8)), byte => byte.toString(16).padStart(2, "0")).join("");
  const hookedMediaSourcePrototypes = new WeakSet();
  const hookedHlsPrototypes = new WeakSet();

  function reportPageNetworkHint(kind, rawUrl, method = "GET") {
    if (pageNetworkEvents >= 50) { pageNetworkTruncated++; return; }
    let resolved;
    try { resolved = new URL(String(rawUrl || ""), location.href); } catch (_) { return; }
    if (!/^https?:$/.test(resolved.protocol)) return;
    pageNetworkEvents++;
    const queryKeys = Array.from(new Set(Array.from(resolved.searchParams.keys()).slice(0, 12)))
      .map(name => name.replace(/[^a-zA-Z0-9_.-]/g, "_").slice(0, 32)).join(",") || "none";
    try { port.postMessage({ type: "PAGE_NETWORK_HINT", url: resolved.href, method: String(method || "GET").slice(0, 8), kind, pageLoadId }); } catch (_) {}
    nativeDiagnostic("PAGE_NETWORK_HOOK", { decision: "observed", reason: "page-context-request-hook",
      kind, method: String(method || "GET").slice(0, 8), scheme: resolved.protocol.slice(0, -1),
      host: resolved.host.slice(0, 180), pathSuffix: (resolved.pathname.match(/\.([a-z0-9]{1,8})$/i) || [])[0] || "<no-extension>",
      pathDepth: Math.min(resolved.pathname.split("/").filter(Boolean).length, 32), queryKeys, eventIndex: pageNetworkEvents });
  }

  function hookPageNetworkApis() {
    try {
      const page = window.wrappedJSObject;
      if (!page || typeof exportFunction !== "function") return false;
      let attached = false;
      const originalFetch = page.fetch;
      if (typeof originalFetch === "function" && !page.__jaHandoffFetchHook) {
        const fetchHook = exportFunction(function (input, init) {
          try { reportPageNetworkHint("fetch", typeof input === "string" ? input : input && input.url, init && init.method); } catch (_) {}
          return originalFetch.apply(this, arguments);
        }, window);
        Object.defineProperty(page, "fetch", { configurable: true, writable: true, value: fetchHook });
        Object.defineProperty(page, "__jaHandoffFetchHook", { configurable: true, value: true });
        attached = true;
      } else if (page.__jaHandoffFetchHook) {
        attached = true;
      }
      const xhr = page.XMLHttpRequest;
      const xhrProto = xhr && xhr.prototype;
      const originalOpen = xhrProto && xhrProto.open;
      if (typeof originalOpen === "function" && !xhrProto.__jaHandoffOpenHook) {
        xhrProto.open = exportFunction(function (method, url) {
          try { reportPageNetworkHint("xhr", url, method); } catch (_) {}
          return originalOpen.apply(this, arguments);
        }, window);
        Object.defineProperty(xhrProto, "__jaHandoffOpenHook", { configurable: true, value: true });
        attached = true;
      } else if (xhrProto && xhrProto.__jaHandoffOpenHook) {
        attached = true;
      }
      return attached;
    } catch (_) {
      nativeDiagnostic("PAGE_NETWORK_HOOK", { decision: "unavailable", reason: "page-context-fetch-xhr-hook-failed" });
      return false;
    }
  }

  function reportPlayerLibraries() {
    if (playerLibrariesReported) return;
    try {
      const page = window.wrappedJSObject;
      if (!page) return;
      const names = ["videojs", "shaka", "jwplayer", "Clappr", "Plyr", "Hls"];
      const found = names.filter(name => { try { return !!page[name]; } catch (_) { return false; } });
      if (!found.length) return;
      playerLibrariesReported = true;
      nativeDiagnostic("PLAYER_LIBRARIES", { decision: "observed", reason: "page-global-detection",
        libraries: found.join(",").slice(0, 80), frameHost: String(location.host || "unknown").slice(0, 180) });
    } catch (_) {}
  }

  function reportPageHookSummary(reason) {
    nativeDiagnostic("PAGE_HOOK_SUMMARY", { decision: "complete", reason,
      pageHookRequestCount: pageNetworkEvents, truncated: pageNetworkTruncated,
      workerAvailable: typeof (window.wrappedJSObject && window.wrappedJSObject.Worker) === "function",
      sharedWorkerAvailable: typeof (window.wrappedJSObject && window.wrappedJSObject.SharedWorker) === "function" });
  }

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
  port.onMessage.addListener(message => {
    if (!message) return;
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
        hmacComparisonWindowMs: Number(message.hmacComparisonWindowMs) || 0 }); } catch (_) {}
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
          hmacComparisonWindowMs: Number(message.hmacComparisonWindowMs) || 0 }); } catch (_) {}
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
    hookPageNetworkApis();
    reportPlayerLibraries();
    if (!pageNetworkHookAttached || !playerLibrariesReported) {
      pageNetworkHookPoll = setInterval(() => {
        pageNetworkHookPolls++;
        pageNetworkHookAttached = hookPageNetworkApis();
        reportPlayerLibraries();
        if ((pageNetworkHookAttached && playerLibrariesReported) || pageNetworkHookPolls >= 120) {
          clearInterval(pageNetworkHookPoll);
          pageNetworkHookPoll = 0;
          if (!pageNetworkHookAttached) nativeDiagnostic("PAGE_NETWORK_HOOK", {
            decision: "unavailable", reason: "page-apis-not-hookable-within-30s" });
          if (!playerLibrariesReported) nativeDiagnostic("PLAYER_LIBRARIES", {
            decision: "not-found", reason: "known-player-globals-not-exposed-within-30s", libraries: "none" });
          reportPageHookSummary("30-second-observation-window");
        }
      }, 250);
    }
    reportVideoSources();
    const poll = setInterval(() => publishState(), 1000);
    window.addEventListener("pagehide", () => {
      clearInterval(poll);
      if (hlsSourceHookPoll) clearInterval(hlsSourceHookPoll);
      if (pageNetworkHookPoll) clearInterval(pageNetworkHookPoll);
      if (opaqueMseTimer) clearTimeout(opaqueMseTimer);
      reportPageHookSummary("pagehide");
      observer.disconnect();
    }, { once: true });
  }
  if (document.documentElement) start();
  else document.addEventListener("DOMContentLoaded", start, { once: true });
})();
