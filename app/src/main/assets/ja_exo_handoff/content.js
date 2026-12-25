/* Pair request capture with the visible player and report read-only media-source metadata. */
(() => {
  "use strict";
  if (globalThis.__jaExoHandoffStarted) return;
  globalThis.__jaExoHandoffStarted = true;
  let port;
  try { port = browser.runtime.connect({ name: "ja-exo-frame" }); } catch (_) { return; }
  let nativePort;
  try { nativePort = browser.runtime.connectNative("ja_exo_handoff"); } catch (_) { return; }
  let extensionTabId = -1;
  let extensionFrameId = -1;
  let lastState = null;
  let lastSent = 0;
  let drmDetected = false;
  let lastMediaSourceSignature = "";
  let mediaSourceLogCount = 0;
  let diagnosticsEnabled = false;
  let mediaAppendLogCount = 0;
  let mediaAppendLimitLogged = false;
  let mseHookPoll = 0;
  let mseHookPolls = 0;
  let mediaSourceHookAttached = false;
  let sourceBufferHookAttached = false;
  let candidateObserved = false;
  let opaqueMseTimer = 0;
  let hlsSourceHookPoll = 0;
  let hlsSourceHookPolls = 0;
  let hlsSourceHookAttached = false;
  let hlsSourceCount = 0;
  let hlsHookFailureLogged = false;
  let jwPlayerHookPoll = 0;
  let jwPlayerHookPolls = 0;
  let jwPlayerEventsHooked = false;
  let jwPlayerHookResultLogged = false;
  let jwPlayerEventCount = 0;
  let mediaLifecycleEventCount = 0;
  let playerPageStateCount = 0;
  let playerPageStatePoll = 0;
  let playerInteractionCount = 0;
  const reportedMediaSources = new Set();
  const pageLoadId = Array.from(crypto.getRandomValues(new Uint8Array(8)), byte => byte.toString(16).padStart(2, "0")).join("");
  const hookedMediaSourcePrototypes = new WeakSet();
  const hookedSourceBufferPrototypes = new WeakSet();
  // Use the page realm's WeakMap and unwrapped SourceBuffer identities. Gecko's
  // Xray wrappers can otherwise make the object returned by addSourceBuffer
  // differ from `this` observed by appendBuffer, leaving MIME as unknown.
  let sourceBufferMimeTypes = null;
  let sourceBufferCount = 0;
  const hookedHlsPrototypes = new WeakSet();
  const handoffMediaAudioState = new WeakMap();
  const mediaLifecycleLastAt = new WeakMap();
  let handoffMediaMuted = false;
  let daddyTraceEnabled = false;
  let daddyAttemptSeq = 0;
  let daddyHandoffId = "";
  let daddyProgressCount = 0;
  let daddyLastProgressAt = 0;
  let daddyDigestDrops = 0;
  let daddyAppendCount = 0;

  function nativeDiagnostic(stage, fields = {}) {
    const message = {
      type: "HANDOFF_DIAGNOSTIC", stage: String(stage || "unknown").slice(0, 32), pageLoadId,
      tabId: extensionTabId, frameId: extensionFrameId,
      frameHost: String(location.host || "unknown").slice(0, 180),
      frameOrigin: String(location.origin || "unknown").slice(0, 200),
      ...fields
    };
    try { nativePort.postMessage(message); }
    catch (error) { try { console.warn("[JA_EXO_DIAG] native-message-failed", String(error).slice(0, 100)); } catch (_) {} }
  }

  if (/^(www\.)?movy\.sc$/i.test(location.hostname)) {
    document.addEventListener("ja-movy-autostart", event => {
      const reason = typeof event.detail === "string" ? event.detail.slice(0, 80) : "";
      if (reason) nativeDiagnostic("MOVY_AUTOPLAY", { decision: "observed", reason });
    });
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
      if (/^(www\.)?movy\.sc$/i.test(location.hostname) && /^https?:/i.test(source) &&
          Number.isFinite(video.duration) && video.duration > 0) {
        try { port.postMessage({ type: "MOVY_MEDIA_DURATION", url: source, duration: video.duration, pageLoadId }); } catch (_) {}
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
  let binaryResponseSamples = 0;
  function observePlayerBinaryResponse(data, rawUrl, transport, status, mime) {
    if (!daddyTraceEnabled || daddyAttemptSeq <= 0 || binaryResponseSamples >= 24) return;
    try {
      const url = new URL(rawUrl, location.href);
      const buffer = data?.wrappedJSObject || data;
      const size = Number(buffer?.byteLength) || 0;
      if (!["http:", "https:"].includes(url.protocol) || size < 256 || !globalThis.crypto?.subtle) return;
      const raw = new Uint8Array(buffer, 0, 256);
      const prefix = Uint8Array.from(raw);
      const observedAt = Date.now();
      const handoffId = daddyHandoffId, attemptSeq = daddyAttemptSeq;
      binaryResponseSamples++;
      void crypto.subtle.digest("SHA-256", prefix).then(hash => {
        const prefixDigest = Array.from(new Uint8Array(hash), b => b.toString(16).padStart(2, "0")).join("");
        nativeDiagnostic("DTV_TRACE_PLAYER_RESPONSE", {
          handoffId, attemptSeq, observedAt, host: url.hostname, encodedRoutePath: url.pathname.slice(0, 4096),
          status: Number(status) || 0, prefixDigest, prefixBytes: 256,
          contentType: String(mime || "").split(";")[0].replace(/[^a-z0-9/+._-]/gi, "").slice(0, 64),
          context: transport + ",bytes=" + size
        });
      }).catch(() => {});
    } catch (_) {}
  }
  function hookPlayerBinaryResponses() {
    const page = window.wrappedJSObject;
    if (!page || typeof exportFunction !== "function") return;
    try {
      const proto = page.Response?.prototype;
      const original = proto?.arrayBuffer;
      if (typeof original === "function") {
        proto.arrayBuffer = exportFunction(function () {
          const result = original.call(this);
          if (daddyTraceEnabled && daddyAttemptSeq > 0) {
            try {
              const url = this.url, status = this.status, mime = this.headers.get("content-type");
              result.then(exportFunction(data => observePlayerBinaryResponse(data, url, "fetch-arraybuffer", status, mime), window),
                exportFunction(() => {}, window));
            } catch (_) {}
          }
          return result;
        }, window);
      }
    } catch (_) {}
    try {
      const proto = page.XMLHttpRequest?.prototype;
      const original = proto?.send;
      if (typeof original === "function") {
        proto.send = exportFunction(function (...args) {
          if (daddyTraceEnabled && daddyAttemptSeq > 0) {
            try {
              const xhr = this;
              xhr.addEventListener("load", exportFunction(() => {
                try {
                  if (xhr.responseType === "arraybuffer") observePlayerBinaryResponse(
                    xhr.response, xhr.responseURL, "xhr-arraybuffer", xhr.status, xhr.getResponseHeader("content-type"));
                } catch (_) {}
              }, window), true);
            } catch (_) {}
          }
          return original.apply(this, args);
        }, window);
      }
    } catch (_) {}
  }
  hookPlayerBinaryResponses();

  function hookMediaSourceBuffers() {
    try {
      const page = window.wrappedJSObject;
      const proto = page && page.MediaSource && page.MediaSource.prototype;
      const original = proto && proto.addSourceBuffer;
      if (typeof exportFunction !== "function" || typeof original !== "function" || hookedMediaSourcePrototypes.has(proto)) return;
      if (!sourceBufferMimeTypes && page && typeof page.WeakMap === "function") {
        sourceBufferMimeTypes = new page.WeakMap();
      }
      proto.addSourceBuffer = exportFunction(function (mime) {
        const sourceBuffer = original.call(this, mime);
        const sourceBufferIndex = ++sourceBufferCount;
        try {
          if (sourceBufferMimeTypes) {
            const pageBuffer = sourceBuffer && sourceBuffer.wrappedJSObject || sourceBuffer;
            sourceBufferMimeTypes.set(pageBuffer, { mime: String(mime || "unknown").slice(0, 120), sourceBufferIndex });
          }
        } catch (_) {}
        hookSourceBufferAppend();
        if (mediaSourceLogCount < 24) {
          mediaSourceLogCount++;
          nativeDiagnostic("MSE_SOURCE_BUFFER", { decision: "observed", reason: "addSourceBuffer",
            mime: String(mime || "unknown").slice(0, 120), sourceBufferIndex });
        }
        return sourceBuffer;
      }, window);
      hookedMediaSourcePrototypes.add(proto);
      mediaSourceHookAttached = true;
      hookSourceBufferAppend();
    } catch (_) {
      nativeDiagnostic("MSE_HOOK", { decision: "unavailable", reason: "page-context-hook-failed" });
    }
  }
  function mediaPrefixSignature(data) {
    try {
      let bytes;
      if (data instanceof ArrayBuffer) bytes = new Uint8Array(data, 0, Math.min(data.byteLength, 16));
      else if (ArrayBuffer.isView(data)) bytes = new Uint8Array(data.buffer, data.byteOffset, Math.min(data.byteLength, 16));
      else return "unknown";
      const ascii = (offset, value) => offset + value.length <= bytes.length &&
        value.split("").every((character, index) => bytes[offset + index] === character.charCodeAt(0));
      if (bytes.length >= 8 && ["ftyp", "moof", "styp", "moov"].some(value => ascii(4, value))) return "iso-bmff";
      if (bytes[0] === 0x47 && (bytes.length < 189 || bytes[188] === 0x47)) return "mpeg-ts";
      if (bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) return "jpeg";
      if (bytes[0] === 0x89 && ascii(1, "PNG")) return "png";
      if (ascii(0, "RIFF") && ascii(8, "WEBP")) return "webp";
      if (ascii(0, "ID3")) return "id3";
      if (bytes[0] === 0xff && (bytes[1] & 0xf6) === 0xf0) return "aac-adts";
      if (ascii(0, "#EXTM3U")) return "hls-text";
      if (ascii(0, "<MPD") || ascii(0, "<?xml")) return "xml-text";
      if (ascii(0, "<!DOCTYPE") || ascii(0, "<html")) return "html-text";
      if (ascii(0, "{")) return "json-text";
      return bytes.length ? "other" : "empty";
    } catch (_) { return "unknown"; }
  }
  function hookSourceBufferAppend() {
    try {
      const page = window.wrappedJSObject;
      const proto = page && page.SourceBuffer && page.SourceBuffer.prototype;
      const original = proto && proto.appendBuffer;
      if (!proto || typeof original !== "function" || typeof exportFunction !== "function" ||
          hookedSourceBufferPrototypes.has(proto)) return;
      proto.appendBuffer = exportFunction(function (data) {
        // Keep all diagnostic operations isolated from the page's append call.
        let tracePrefix = null;
        const traceActive = daddyTraceEnabled && daddyAttemptSeq > 0 && daddyAppendCount < 16;
        const traceId = daddyHandoffId, traceSeq = daddyAttemptSeq, observedAt = Date.now();
        const traceDrop = reason => {
          if (daddyDigestDrops++ < 4) nativeDiagnostic("DTV_TRACE_DROP", {
            handoffId: traceId, attemptSeq: traceSeq, reason, droppedNoDigest: daddyDigestDrops
          });
        };
        if (traceActive) {
          try {
            const unwrapped = data?.wrappedJSObject || data;
            const length = Number(unwrapped?.byteLength) || 0;
            if (length < 256) traceDrop("mse-buffer-short");
            else {
              const source = unwrapped.buffer || unwrapped;
              const raw = new Uint8Array(source, Number(unwrapped.byteOffset) || 0, 256);
              tracePrefix = new Uint8Array(256);
              for (let i = 0; i < 256; i++) tracePrefix[i] = raw[i];
            }
          } catch (_) { traceDrop("mse-buffer-copy-failed"); }
        }
        const result = original.call(this, data);
        if (tracePrefix) {
          const appendIndex = ++daddyAppendCount;
          let mime = "unknown";
          try {
            const pageBuffer = this && this.wrappedJSObject || this;
            mime = String(sourceBufferMimeTypes?.get(pageBuffer)?.mime || "unknown")
              .replace(/[^a-zA-Z0-9/;=., _-]/g, "").slice(0, 120);
          } catch (_) {}
          try {
            if (!globalThis.crypto?.subtle) traceDrop("mse-digest-unavailable");
            else void crypto.subtle.digest("SHA-256", tracePrefix).then(hash => {
              const digest = Array.from(new Uint8Array(hash), b => b.toString(16).padStart(2, "0")).join("");
              nativeDiagnostic("DTV_TRACE_MSE", { handoffId: traceId, attemptSeq: traceSeq, appendIndex, observedAt,
                mime, prefixBytes: 256, prefixDigest: digest });
            }).catch(() => traceDrop("mse-digest-rejected"));
          } catch (_) { traceDrop("mse-digest-failed"); }
        }
        if (diagnosticsEnabled && mediaAppendLogCount < 32) {
          try {
            const byteLength = Number(data && (data.byteLength ?? data.length)) || 0;
            const pageBuffer = this && this.wrappedJSObject || this;
            const sourceBufferInfo = sourceBufferMimeTypes && sourceBufferMimeTypes.get(pageBuffer);
            nativeDiagnostic("MSE_APPEND_BUFFER", { decision: "observed", reason: "appendBuffer",
              mime: sourceBufferInfo && sourceBufferInfo.mime || "unknown", byteLength,
              prefixSignature: mediaPrefixSignature(data),
              sourceBufferIndex: sourceBufferInfo?.sourceBufferIndex ?? -1,
              appendIndex: ++mediaAppendLogCount });
          } catch (_) {}
        } else if (diagnosticsEnabled && !mediaAppendLimitLogged) {
          mediaAppendLimitLogged = true;
          nativeDiagnostic("MSE_APPEND_LIMIT", { decision: "capped", reason: "per-frame-append-limit", limit: 32 });
        }
        return result;
      }, window);
      hookedSourceBufferPrototypes.add(proto);
      sourceBufferHookAttached = true;
    } catch (_) {
      if (diagnosticsEnabled) nativeDiagnostic("MSE_HOOK", { decision: "unavailable", reason: "append-buffer-hook-failed" });
    }
  }
  const tracedHlsInstances = new WeakSet();
  function traceHlsFragments(instance, events) {
    if ((!diagnosticsEnabled && !daddyTraceEnabled) || !events || !events.FRAG_LOADED || !events.BUFFER_APPENDING ||
        typeof instance.on !== "function" || tracedHlsInstances.has(instance)) return;
    const fragments = new Map();
    let remaining = 48;
    const keyOf = (level, sn) => Number.isInteger(level) && (Number.isInteger(sn) || sn === "initSegment")
      ? level + ":" + sn : "";
    const loaded = exportFunction(function (_, data) {
      try {
        const frag = data?.frag;
        const key = keyOf(frag?.level, frag?.sn);
        if (!key || !frag.url) return;
        fragments.set(key, { url: String(frag.url), bytes: Number(data.payload?.byteLength) || 0,
          finalUrl: String(data.networkDetails?.responseURL || data.networkDetails?.url || "") });
        if (fragments.size > 48) fragments.delete(fragments.keys().next().value);
      } catch (_) {}
    }, window);
    const appending = exportFunction(function (_, data) {
      try {
        if (!remaining) return;
        const key = keyOf(data?.chunkMeta?.level, data?.chunkMeta?.sn);
        const match = fragments.get(key);
        if (!match) return;
        remaining--;
        if (daddyTraceEnabled && daddyAttemptSeq > 0) {
          const resolved = new URL(match.finalUrl || match.url, location.href);
          if (resolved.protocol === "https:" || resolved.protocol === "http:") {
            nativeDiagnostic("DTV_TRACE_FRAGMENT_BUFFER", {
              handoffId: daddyHandoffId, attemptSeq: daddyAttemptSeq,
              host: resolved.hostname, encodedRoutePath: resolved.pathname.slice(0, 4096),
              context: "fragment=" + key + ",loaded-bytes=" + match.bytes +
                ",append-bytes=" + (Number(data.data?.byteLength) || 0)
            });
          }
        }
        if (!diagnosticsEnabled) return;
        port.postMessage({ type: "HLS_FRAGMENT_BUFFER_DIAGNOSTIC", pageLoadId,
          ...match, key, track: String(data.type || "unknown"),
          appendBytes: Number(data.data?.byteLength) || 0 });
      } catch (_) {}
    }, window);
    instance.on(events.FRAG_LOADED, loaded);
    instance.on(events.BUFFER_APPENDING, appending);
    tracedHlsInstances.add(instance);
    if (daddyTraceEnabled) nativeDiagnostic("DTV_TRACE_FRAGMENT_HOOK", { reason: "hls-fragment-events-attached" });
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
        try { traceHlsFragments(this, hls.Events); } catch (_) {}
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
  function mediaLifecycleState(event) {
    const media = event && event.target;
    if (!(media instanceof HTMLMediaElement)) return;
    const eventName = String(event.type || "unknown").toLowerCase().slice(0, 24);
    const at = Date.now();
    const previousAt = mediaLifecycleLastAt.get(media) || 0;
    if (eventName === "timeupdate" && at - previousAt < 10000) return;
    if (daddyTraceEnabled && daddyAttemptSeq > 0 && daddyProgressCount < 48 &&
        (eventName === "timeupdate" || eventName === "pause" || eventName === "playing") &&
        (eventName !== "timeupdate" || at - daddyLastProgressAt >= 1000)) {
      nativeDiagnostic("DTV_TRACE_PROGRESS", { handoffId: daddyHandoffId, attemptSeq: daddyAttemptSeq,
        reason: "html-media-" + eventName, currentTimeMs: Number.isFinite(media.currentTime) ? Math.round(media.currentTime * 1000) : -1,
        paused: !!media.paused });
      daddyProgressCount++; daddyLastProgressAt = at;
    }
    if (mediaLifecycleEventCount >= 64) return;
    mediaLifecycleLastAt.set(media, at);
    mediaLifecycleEventCount++;
    let scheme = "none", host = "unknown", pathSuffix = "unknown";
    try {
      const source = new URL(String(media.currentSrc || media.src || ""), location.href);
      scheme = source.protocol.replace(":", "").slice(0, 12) || "none";
      host = source.host.toLowerCase().slice(0, 120) || "unknown";
      const match = source.pathname.match(/\.([a-z0-9]{1,8})$/i);
      pathSuffix = match ? `.${match[1].toLowerCase()}` : "<no-extension>";
    } catch (_) {}
    const mediaErrorCode = Number(media.error && media.error.code) || 0;
    const state = eventName === "error" ? "error" : eventName === "waiting" || eventName === "stalled"
      ? "buffering" : eventName === "playing" ? "playing" : eventName === "play"
        ? "play-requested" : eventName === "pause" ? "paused" : eventName;
    nativeDiagnostic("MEDIA_LIFECYCLE", { decision: "observed", reason: `html-media-${eventName}`,
      mediaTag: String(media.tagName || "media").toLowerCase().slice(0, 8), playerState: state,
      scheme, host, pathSuffix, currentTimeMs: Number.isFinite(media.currentTime) ? Math.round(media.currentTime * 1000) : -1,
      durationMs: Number.isFinite(media.duration) ? Math.round(media.duration * 1000) : -1,
      paused: !!media.paused, ended: !!media.ended, readyState: Number(media.readyState) || 0,
      networkState: Number(media.networkState) || 0, width: Number(media.videoWidth) || 0,
      height: Number(media.videoHeight) || 0, errorCode: mediaErrorCode,
      mediaElementCount: document.querySelectorAll("video,audio").length, eventCount: mediaLifecycleEventCount });
  }
  function observeJwPlayer() {
    try {
      const page = window.wrappedJSObject;
      const jw = page && page.jwplayer;
      if (typeof jw !== "function" || typeof exportFunction !== "function") return false;
      const player = jw.call(page);
      if (!player || typeof player.on !== "function" || typeof player.getState !== "function") return false;
      if (jwPlayerEventsHooked) return true;
      const events = ["setupError", "ready", "play", "playing", "buffer", "error", "time", "idle", "complete", "firstFrame"];
      let attached = 0;
      for (const eventName of events) {
        const callback = exportFunction(function () {
          if (jwPlayerEventCount >= 48) return;
          jwPlayerEventCount++;
          let playerState = "unknown", positionMs = -1;
          try { playerState = String(player.getState() || "unknown").toLowerCase().slice(0, 24); } catch (_) {}
          try {
            const position = Number(player.getPosition());
            if (Number.isFinite(position)) positionMs = Math.round(position * 1000);
          } catch (_) {}
          if (["ready", "play", "playing", "buffer", "error", "firstFrame"].includes(eventName)) {
            try { port.postMessage({ type: "PLAYER_ACTIVITY", pageLoadId, playerEvent: eventName, playerState, positionMs }); } catch (_) {}
          }
          nativeDiagnostic("JWPLAYER_EVENT", { decision: "observed", reason: `jwplayer-${eventName}`,
            playerState, positionMs, eventCount: jwPlayerEventCount });
        }, window);
        try { player.on(eventName, callback); attached++; } catch (_) {}
      }
      if (attached) {
        jwPlayerEventsHooked = true;
        jwPlayerHookResultLogged = true;
        nativeDiagnostic("JWPLAYER_API", { decision: "attached", reason: "read-only-player-event-listeners",
          eventListeners: attached });
        if (jwPlayerHookPoll) { clearInterval(jwPlayerHookPoll); jwPlayerHookPoll = 0; }
        return true;
      }
    } catch (_) {}
    return false;
  }
  function reportPlayerPageState(reason) {
    if (playerPageStateCount >= 12 || candidateObserved) return;
    playerPageStateCount++;
    let jwPlayerPresent = false, jwPlayerApiReady = false, hlsGlobalPresent = false;
    try {
      const page = window.wrappedJSObject;
      jwPlayerPresent = typeof (page && page.jwplayer) === "function";
      hlsGlobalPresent = typeof (page && page.Hls) === "function";
      if (jwPlayerPresent) {
        const player = page.jwplayer.call(page);
        jwPlayerApiReady = !!(player && typeof player.getState === "function");
      }
    } catch (_) {}
    const media = handoffMediaElements();
    const video = media.find(element => element instanceof HTMLVideoElement);
    nativeDiagnostic("PLAYER_PAGE_STATE", { decision: "snapshot", reason: String(reason || "periodic").slice(0, 40),
      jwPlayerPresent, jwPlayerApiReady, hlsGlobalPresent, videoCount: document.querySelectorAll("video").length,
      audioCount: document.querySelectorAll("audio").length, mediaPaused: video ? !!video.paused : "na",
      readyState: video ? Number(video.readyState) || 0 : 0,
      currentTimeMs: video && Number.isFinite(video.currentTime) ? Math.round(video.currentTime * 1000) : -1,
      frameIsChallengeHost: /(?:^|\.)challenges\.cloudflare\.com$/i.test(location.hostname),
      snapshotCount: playerPageStateCount });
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
    if (message.type === "FRAME_CONTEXT") {
      extensionTabId = Number.isInteger(message.tabId) ? message.tabId : -1;
      extensionFrameId = Number.isInteger(message.frameId) ? message.frameId : -1;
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
      if (String(message.attribution || "").startsWith("unattributed_frame")) {
        flat.pageLoadId = "unattributed"; flat.frameHost = "unknown"; flat.frameOrigin = "unknown";
      } else if (message.attribution === "ambiguous-active-frames") {
        flat.pageLoadId = "ambiguous"; flat.frameHost = "unknown"; flat.frameOrigin = "unknown";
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
      diagnosticsEnabled = message.diagnosticsEnabled === true;
      daddyTraceEnabled = message.providerId === "daddylive";
      try { port.postMessage({ type: "HANDOFF_HMAC_KEY", keyBase64: String(message.keyBase64 || ""),
        hmacComparisonActive: message.hmacComparisonActive === true,
        hmacComparisonWindowMs: Number(message.hmacComparisonWindowMs) || 0,
        vidsrcEndpointDiagnostics: message.vidsrcEndpointDiagnostics === true,
        providerId: String(message.providerId || ""), diagnosticsEnabled: message.diagnosticsEnabled === true }); } catch (_) {}
      return;
    }
    if (message.type === "HANDOFF_ATTEMPT") {
      daddyTraceEnabled = message.providerId === "daddylive";
      daddyHandoffId = /^[a-f0-9]{1,48}$/i.test(String(message.handoffId || "")) ? String(message.handoffId) : "";
      daddyProgressCount = 0; daddyLastProgressAt = 0; daddyDigestDrops = 0;
      if (daddyAttemptSeq !== Number(message.sequence)) daddyAppendCount = 0;
      daddyAttemptSeq = Math.max(0, Number(message.sequence) || 0);
      nativeDiagnostic("DTV_TRACE_STATE", { handoffId: daddyHandoffId, attemptSeq: daddyAttemptSeq, context: "enabled=" + daddyTraceEnabled + ",mseHook=" + sourceBufferHookAttached + ",subtle=" + !!globalThis.crypto?.subtle });
      try { port.postMessage({ type: "HANDOFF_ATTEMPT", sequence: daddyAttemptSeq, handoffId: daddyHandoffId }); } catch (_) {}
      return;
    }
    if (message.type === "CLEAR_HANDOFF_HMAC_KEY") {
      daddyTraceEnabled = false;
      daddyAttemptSeq = 0;
      daddyHandoffId = "";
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
        diagnosticsEnabled = message.diagnosticsEnabled === true;
        daddyTraceEnabled = message.providerId === "daddylive";
        try { port.postMessage({ type: "HANDOFF_HMAC_KEY", keyBase64: String(message.hmacKeyBase64),
          hmacComparisonActive: message.hmacComparisonActive === true,
          hmacComparisonWindowMs: Number(message.hmacComparisonWindowMs) || 0,
          vidsrcEndpointDiagnostics: message.vidsrcEndpointDiagnostics === true,
        providerId: String(message.providerId || ""), diagnosticsEnabled: message.diagnosticsEnabled === true }); } catch (_) {}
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
    if (jwPlayerHookPoll) clearInterval(jwPlayerHookPoll);
    if (playerPageStatePoll) clearInterval(playerPageStatePoll);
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
    ["play", "playing", "waiting", "stalled", "error", "pause", "ended", "loadedmetadata", "timeupdate"]
      .forEach(eventName => document.addEventListener(eventName, mediaLifecycleState, true));
    document.addEventListener("click", event => {
      if (playerInteractionCount >= 12) return;
      let target = event.target;
      try { target = target && target.closest && target.closest(".jwplayer,video,[class*='player']"); } catch (_) { target = null; }
      if (!target) return;
      playerInteractionCount++;
      try { port.postMessage({ type: "PLAYER_INTERACTION", pageLoadId, interaction: "player-surface-click" }); } catch (_) {}
      nativeDiagnostic("PLAYER_INTERACTION", { decision: "observed", reason: "player-surface-click",
        surfaceTag: String(target.tagName || "unknown").toLowerCase().slice(0, 12),
        playerInteractionCount, trustedEvent: event.isTrusted === true });
    }, true);
    publishState(true);
    reportPlayerPageState("document-start");
    observeJwPlayer();
    if (!jwPlayerEventsHooked && !jwPlayerHookPoll) {
      jwPlayerHookPoll = setInterval(() => {
        jwPlayerHookPolls++;
        if (observeJwPlayer()) return;
        if (jwPlayerHookPolls >= 120) {
          clearInterval(jwPlayerHookPoll);
          jwPlayerHookPoll = 0;
          if (!jwPlayerHookResultLogged) {
            jwPlayerHookResultLogged = true;
            nativeDiagnostic("JWPLAYER_API", { decision: "not-found", reason: "jwplayer-api-not-ready-within-30s" });
          }
        }
      }, 250);
    }
    if (!playerPageStatePoll) {
      playerPageStatePoll = setInterval(() => {
        if (playerPageStateCount >= 12 || candidateObserved) {
          clearInterval(playerPageStatePoll);
          playerPageStatePoll = 0;
          return;
        }
        reportPlayerPageState("periodic");
      }, 3000);
    }
    hookMediaSourceBuffers();
    if (!mediaSourceHookAttached || !sourceBufferHookAttached) {
      mseHookPoll = setInterval(() => {
        mseHookPolls++;
        hookMediaSourceBuffers();
        hookSourceBufferAppend();
        if ((mediaSourceHookAttached && sourceBufferHookAttached) || mseHookPolls >= 120) {
          clearInterval(mseHookPoll);
          mseHookPoll = 0;
          if (diagnosticsEnabled && !(mediaSourceHookAttached && sourceBufferHookAttached))
            nativeDiagnostic("MSE_HOOK", { decision: "unavailable", reason: "page-constructors-not-exposed-within-30s" });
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
      if (mseHookPoll) clearInterval(mseHookPoll);
      if (jwPlayerHookPoll) clearInterval(jwPlayerHookPoll);
      if (playerPageStatePoll) clearInterval(playerPageStatePoll);
      if (opaqueMseTimer) clearTimeout(opaqueMseTimer);
      observer.disconnect();
    }, { once: true });
  }
  if (document.documentElement) start();
  else document.addEventListener("DOMContentLoaded", start, { once: true });
})();
