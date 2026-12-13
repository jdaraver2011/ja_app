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
  const reportedMediaSources = new Set();
  const pageLoadId = Array.from(crypto.getRandomValues(new Uint8Array(8)), byte => byte.toString(16).padStart(2, "0")).join("");
  const hookedMediaSourcePrototypes = new WeakSet();
  const hookedHlsPrototypes = new WeakSet();
  const handoffMediaAudioState = new WeakMap();
  let handoffMediaMuted = false;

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

  function handoffMediaElements() {
    try { return Array.from(document.querySelectorAll("video,audio")).slice(0, 32); }
    catch (_) { return []; }
  }

  function rememberHandoffMediaAudioState(media) {
    if (!media || handoffMediaAudioState.has(media)) return;
    try {
      handoffMediaAudioState.set(media, {
        muted: !!media.muted,
        volume: Number.isFinite(media.volume) ? media.volume : 1,
        paused: !!media.paused
      });
    } catch (_) {}
  }

  function enforceHandoffMediaMute(media) {
    if (!handoffMediaMuted || !(media instanceof HTMLMediaElement)) return;
    rememberHandoffMediaAudioState(media);
    try {
      if (!media.muted) media.muted = true;
      if (media.volume !== 0) media.volume = 0;
    } catch (_) {}
  }

  // A player can recreate or restart its media element while Exo is taking
  // over. Keep that page-side media silent until a Gecko fallback is requested.
  document.addEventListener("play", event => enforceHandoffMediaMute(event.target), true);
  document.addEventListener("volumechange", event => enforceHandoffMediaMute(event.target), true);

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
      handoffMediaMuted = true;
      const media = handoffMediaElements();
      const videos = media.filter(element => element instanceof HTMLVideoElement);
      const audio = media.filter(element => element instanceof HTMLAudioElement);
      let playing = 0, muted = 0;
      for (const element of media) {
        if (!element.paused && !element.ended) playing++;
        rememberHandoffMediaAudioState(element);
        try {
          element.muted = true;
          element.volume = 0;
          if (!element.paused && !element.ended) element.pause();
          if (element.muted && element.volume === 0) muted++;
        } catch (_) {}
      }
      try { nativePort.postMessage({ type: "WEB_MEDIA_PAUSED", videoCount: videos.length,
        audioCount: audio.length, mediaCount: media.length, playingCount: playing, mutedCount: muted }); } catch (_) {}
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
      const media = handoffMediaElements();
      const videos = media.filter(element => element instanceof HTMLVideoElement);
      const audio = media.filter(element => element instanceof HTMLAudioElement);
      let restored = 0;
      handoffMediaMuted = false;
      Promise.all(media.map(element => {
        const previous = handoffMediaAudioState.get(element);
        if (previous) {
          try {
            element.volume = previous.volume;
            element.muted = previous.muted;
            restored++;
          } catch (_) {}
          handoffMediaAudioState.delete(element);
        }
        const shouldResume = previous ? !previous.paused :
          (element instanceof HTMLVideoElement && !!element.currentSrc);
        if (element.ended || !element.currentSrc || !shouldResume) return Promise.resolve(false);
        try { return Promise.resolve(element.play()).then(() => true, () => false); }
        catch (_) { return Promise.resolve(false); }
      })).then(results => {
        const resumedCount = results.filter(Boolean).length;
        try { port.postMessage({ type: "HANDOFF_STATE", active: false }); } catch (_) {}
        try { nativePort.postMessage({ type: "WEB_MEDIA_RESUMED", videoCount: videos.length,
          audioCount: audio.length, mediaCount: media.length, resumedCount, restoredCount: restored }); } catch (_) {}
        publishState(true);
      });
    }
  });
  nativePort.postMessage({ type: "FRAME_CAPTURE_READY", frameUrl: location.href });
  function isActiveMediaElement(element) {
    try {
      return element instanceof HTMLVideoElement &&
        (element.currentSrc || element.src) && (element.readyState > 0 || !element.paused);
    } catch (_) { return false; }
  }
  function markActiveVideoEncrypted(video, reason, initDataType) {
    if (!isActiveMediaElement(video)) {
      nativeDiagnostic("DRM_SIGNAL_IGNORED", { decision: "not-page-wide", reason,
        evidence: "not-active-video" });
      return;
    }
    drmDetected = true;
    nativeDiagnostic("DRM_DETECTED", { decision: "not-eligible", reason,
      initDataType: String(initDataType || "unknown").slice(0, 48) });
  }
  document.addEventListener("encrypted", event => {
    markActiveVideoEncrypted(event && event.target, "active-video-encrypted-event",
      event && event.initDataType);
  }, true);
  try {
    const page = window.wrappedJSObject;
    const pageNavigator = page && page.navigator;
    const originalKeySystemCheck = pageNavigator && pageNavigator.requestMediaKeySystemAccess;
    if (typeof exportFunction === "function" && typeof originalKeySystemCheck === "function") {
      pageNavigator.requestMediaKeySystemAccess = exportFunction(function (keySystem, configurations) {
        nativeDiagnostic("DRM_CAPABILITY_CHECK", { decision: "observed-only", reason: "requestMediaKeySystemAccess",
          keySystem: String(keySystem || "unknown").slice(0, 80) });
        return originalKeySystemCheck.call(this, keySystem, configurations);
      }, window);
    }
    const mediaProto = page && page.HTMLMediaElement && page.HTMLMediaElement.prototype;
    const originalSetMediaKeys = mediaProto && mediaProto.setMediaKeys;
    if (typeof exportFunction === "function" && typeof originalSetMediaKeys === "function") {
      mediaProto.setMediaKeys = exportFunction(function (keys) {
        if (keys) markActiveVideoEncrypted(this, "active-video-set-media-keys", "setMediaKeys");
        return originalSetMediaKeys.call(this, keys);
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
    reportVideoSources();
    const poll = setInterval(() => publishState(), 1000);
    window.addEventListener("pagehide", () => {
      clearInterval(poll);
      if (hlsSourceHookPoll) clearInterval(hlsSourceHookPoll);
      if (opaqueMseTimer) clearTimeout(opaqueMseTimer);
      observer.disconnect();
    }, { once: true });
  }
  if (document.documentElement) start();
  else document.addEventListener("DOMContentLoaded", start, { once: true });
})();
