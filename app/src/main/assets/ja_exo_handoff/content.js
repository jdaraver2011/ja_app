/* Pair the extension request capture with the visible video frame. No page
 * APIs are modified and no playback controls or quality settings are changed. */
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

  function nativeDiagnostic(stage, fields = {}) {
    const message = {
      type: "HANDOFF_DIAGNOSTIC", stage: String(stage || "unknown").slice(0, 32),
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
  function publishState(force = false) {
    const state = activePlayerFrame();
    const active = state.active;
    const at = Date.now();
    if (!force && active === lastState && at - lastSent < 2000) return;
    lastState = active;
    lastSent = at;
    try { port.postMessage({ type: "FRAME_STATE", active, reason: state.reason, videoCount: state.videoCount }); } catch (_) {}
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
    if (drmDetected) {
      nativeDiagnostic("CANDIDATE_SKIPPED", { decision: "not-eligible", reason: "drm-detected" });
      return;
    }
    try {
      nativePort.postMessage({ ...message, frameUrl: location.href });
    } catch (error) { nativeDiagnostic("FORWARDED", { decision: "failed", reason: "native-candidate-post-failed",
      error: String(error && error.message || "unknown").slice(0, 100) }); }
  });
  nativePort.onMessage.addListener(message => {
    if (!message) return;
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
  port.onDisconnect.addListener(() => { try { observer.disconnect(); } catch (_) {} });

  const observer = new MutationObserver(() => publishState());
  function start() {
    if (document.documentElement) observer.observe(document.documentElement, { childList: true, subtree: true });
    document.addEventListener("play", () => publishState(true), true);
    document.addEventListener("loadedmetadata", () => publishState(true), true);
    window.addEventListener("resize", () => publishState(true), { passive: true });
    publishState(true);
    const poll = setInterval(() => publishState(), 1000);
    window.addEventListener("pagehide", () => { clearInterval(poll); observer.disconnect(); }, { once: true });
  }
  if (document.documentElement) start();
  else document.addEventListener("DOMContentLoaded", start, { once: true });
})();
