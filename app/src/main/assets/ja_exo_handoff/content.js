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

  function activePlayerFrame() {
    const videos = Array.from(document.querySelectorAll("video"));
    return videos.some(video => {
      const rect = video.getBoundingClientRect();
      const style = getComputedStyle(video);
      const visible = rect.width >= 240 && rect.height >= 135 &&
        rect.bottom > 0 && rect.right > 0 && rect.top < innerHeight && rect.left < innerWidth &&
        style.display !== "none" && style.visibility !== "hidden" && Number(style.opacity || 1) > 0;
      return visible && (video.videoWidth >= 240 || video.readyState > 0 || !!video.currentSrc);
    });
  }
  function publishState(force = false) {
    const active = activePlayerFrame();
    const at = Date.now();
    if (!force && active === lastState && at - lastSent < 2000) return;
    lastState = active;
    lastSent = at;
    try { port.postMessage({ type: "FRAME_STATE", active }); } catch (_) {}
  }
  port.onMessage.addListener(message => {
    if (!message || message.type !== "STREAM_CANDIDATE") return;
    try {
      nativePort.postMessage({ ...message, frameUrl: location.href });
    } catch (_) {}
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
