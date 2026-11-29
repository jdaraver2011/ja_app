/* Read-only webRequest capture. Data stays in memory and is forwarded only to
 * the content script in the same Gecko tab/frame that requested the resource. */
(() => {
  "use strict";
  const MAX_PENDING = 96;
  const MAX_RECENT_PER_FRAME = 8;
  const MAX_MEDIA_HOSTS_PER_FRAME = 16;
  const MAX_HEADERS_PER_REQUEST = 40;
  const TTL_MS = 120000;
  const MAX_DIAGNOSTIC_REQUESTS_PER_TAB = 30;
  const MAX_FRAME_DIAGNOSTICS_PER_TAB = 12;
  const DIAGNOSTIC_WINDOW_MS = 180000;
  const requests = new Map();
  const frames = new Map();
  const recent = new Map();
  const lastCandidate = new Map();
  const mediaHosts = new Map();
  const diagnosticRequestCounts = new Map();
  const diagnosticFrameCounts = new Map();
  const REDACTED_OR_HOP_HEADERS = new Set([
    "host", "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
    "te", "trailer", "transfer-encoding", "upgrade", "content-length",
    "accept-encoding", "range", "if-range", "if-modified-since", "if-none-match"
  ]);
  const SAFE_BROWSER_HEADERS = new Set([
    "sec-fetch-site", "sec-fetch-mode", "sec-fetch-dest", "sec-fetch-user",
    "sec-ch-ua", "sec-ch-ua-mobile", "sec-ch-ua-platform"
  ]);

  const frameKey = (tabId, frameId) => `${tabId}:${frameId}`;
  const now = () => Date.now();
  function hostOf(url) {
    try { return new URL(url).host.toLowerCase().slice(0, 180); } catch (_) { return "unknown"; }
  }
  function originOf(url) {
    try { return new URL(url).origin.toLowerCase().slice(0, 200); } catch (_) { return "unknown"; }
  }
  function suffixOf(url) {
    try {
      const match = new URL(url).pathname.match(/\.([a-z0-9]{1,8})$/i);
      return match ? `.${match[1].toLowerCase()}` : "<no-extension>";
    } catch (_) { return "<invalid-url>"; }
  }
  function takeBudget(map, key, limit) {
    const at = now();
    let item = map.get(key);
    if (!item || at - item.at > DIAGNOSTIC_WINDOW_MS) item = { count: 0, at };
    item.at = at;
    if (item.count >= limit) { map.set(key, item); return false; }
    item.count++;
    map.set(key, item);
    return true;
  }
  function emitDiagnostic(tabId, frameId, stage, fields = {}) {
    const message = {
      type: "HANDOFF_DIAGNOSTIC", stage: String(stage).slice(0, 32),
      tabId: Number.isInteger(tabId) ? tabId : -1,
      frameId: Number.isInteger(frameId) ? frameId : -1,
      ...fields
    };
    const frame = frames.get(frameKey(message.tabId, message.frameId)) ||
      Array.from(frames.values()).find(candidate => candidate.tabId === message.tabId);
    if (frame && frame.port) {
      try { frame.port.postMessage(message); return true; }
      catch (_) { /* Log a bounded, URL-free fallback below. */ }
    }
    try { console.info("[JA_EXO_DIAG]", JSON.stringify(message)); } catch (_) {}
    return false;
  }
  function emitRequestDiagnostic(item, stage, fields = {}) {
    if (!item || !item.diagnostic) return;
    emitDiagnostic(item.tabId, item.frameId, stage, fields);
  }
  function trim(map, max) {
    while (map.size > max) map.delete(map.keys().next().value);
  }
  function expire() {
    const cutoff = now() - TTL_MS;
    for (const [id, item] of requests) if (item.at < cutoff) requests.delete(id);
    for (const [key, list] of recent) {
      const keep = list.filter(item => item.at >= cutoff);
      if (keep.length) recent.set(key, keep); else recent.delete(key);
    }
    for (const [key, hosts] of mediaHosts) {
      for (const [host, item] of hosts) if (item.at < cutoff) hosts.delete(host);
      if (!hosts.size) mediaHosts.delete(key);
    }
  }
  function safeHeaders(headers) {
    const safe = [];
    for (const header of headers || []) {
      const name = String(header.name || "").trim();
      const lower = name.toLowerCase();
      const value = String(header.value || "");
      if (!name || !value || value.length > 8192 || REDACTED_OR_HOP_HEADERS.has(lower) ||
          (lower.startsWith("sec-") && !SAFE_BROWSER_HEADERS.has(lower)) || lower.startsWith("proxy-")) continue;
      safe.push({ name, value });
      if (safe.length >= MAX_HEADERS_PER_REQUEST) break;
    }
    return safe;
  }
  function mediaHost(key, url, headers) {
    let host;
    try { host = new URL(url).hostname.toLowerCase(); } catch (_) { return; }
    if (!host) return;
    let hosts = mediaHosts.get(key);
    if (!hosts) { hosts = new Map(); mediaHosts.set(key, hosts); }
    hosts.set(host, { at: now(), headers: safeHeaders(headers) });
    trim(hosts, MAX_MEDIA_HOSTS_PER_FRAME);
  }
  function mediaResource(url, contentType, resourceType) {
    let path = "";
    try { path = new URL(url).pathname.toLowerCase(); } catch (_) {}
    const mime = String(contentType || "").split(";")[0].trim().toLowerCase();
    return /\.(m3u8|mpd|ts|m4s|mp4|m4v|webm|mov|aac|m4a|mp3|ogg|opus|key|vtt)$/i.test(path) ||
      /mpegurl|dash\+xml|^(video|audio)\//i.test(mime) || resourceType === "media";
  }
  function hostHeadersFor(key) {
    const hosts = mediaHosts.get(key);
    return hosts ? Array.from(hosts, ([host, item]) => ({ host, headers: item.headers })) : [];
  }
  function sendCandidate(key, item) {
    const frame = frames.get(key);
    if (!frame) return { sent: false, reason: "frame-port-missing" };
    if (frame.handoffActive) {
      emitRequestDiagnostic(item, "CANDIDATE_SKIPPED", { decision: "skip", reason: "handoff-already-active" });
      return { sent: true, reason: "handoff-already-active" };
    }
    if (!frame.active) return { sent: false, reason: "frame-not-active" };
    let identity;
    try {
      const url = new URL(item.data.url);
      identity = `${item.data.kind}:${url.origin}${url.pathname}`;
    } catch (_) { return { sent: true, reason: "invalid-candidate-url" }; }
    // A later playlist refresh can arrive after segment requests have revealed
    // additional CDN hosts and their required headers. Suppress unchanged
    // refreshes, but forward a candidate when its native-player request data
    // has become more complete.
    const requestSignature = JSON.stringify({
      headers: item.data.headers,
      hostHeaders: item.data.hostHeaders
    });
    const previous = lastCandidate.get(key);
    if (previous && previous.identity === identity && previous.requestSignature === requestSignature &&
        now() - previous.at < 30000) {
      emitRequestDiagnostic(item, "DEDUPED", { decision: "skip", reason: "same-url-and-request-context", kind: item.data.kind,
        host: hostOf(item.data.url) });
      return { sent: true, reason: "deduped" };
    }
    lastCandidate.set(key, { identity, requestSignature, at: now() });
    try {
      const { headers, hostHeaders, ...scalarData } = item.data;
      frame.port.postMessage({ type: "STREAM_CANDIDATE", ...scalarData,
        headersJson: JSON.stringify(headers || []), hostHeadersJson: JSON.stringify(hostHeaders || []) });
      emitRequestDiagnostic(item, "FORWARDED", { decision: "sent", reason: "candidate-posted-to-frame", kind: item.data.kind,
        host: hostOf(item.data.url), portState: "open" });
      return { sent: true, reason: "forwarded" };
    } catch (error) {
      emitRequestDiagnostic(item, "FORWARDED", { decision: "failed", reason: "post-message-threw",
        error: String(error && error.message || "unknown").slice(0, 100), portState: "failed" });
      frames.delete(key);
      return { sent: false, reason: "post-message-failed" };
    }
  }
  function classify(url, contentType, resourceType, headers) {
    const path = (() => { try { return new URL(url).pathname.toLowerCase(); } catch (_) { return ""; } })();
    const type = String(contentType || "").split(";")[0].trim().toLowerCase();
    if (/\.m3u8$/i.test(path)) return { kind: "hls", rule: "url-extension-m3u8", reason: "hls-manifest-path" };
    if (/mpegurl|vnd\.apple\.mpegurl/.test(type)) return { kind: "hls", rule: "content-type-mpegurl", reason: "hls-content-type" };
    if (/\.mpd$/i.test(path)) return { kind: "dash", rule: "url-extension-mpd", reason: "dash-manifest-path" };
    if (/dash\+xml/.test(type)) return { kind: "dash", rule: "content-type-dash", reason: "dash-content-type" };
    const hasRange = (headers || []).some(h => String(h.name).toLowerCase() === "range");
    if (!hasRange && /\.(mp4|m4v|webm|mov|mp3|m4a|aac|ogg|opus)$/i.test(path))
      return { kind: "progressive", rule: "url-extension-progressive", reason: "progressive-media-path" };
    if (!hasRange && /^(video|audio)\/(mp4|webm|ogg|mpeg|aac|mp4a)/.test(type) && resourceType === "media")
      return { kind: "progressive", rule: "content-type-media", reason: "progressive-media-content-type" };
    if (hasRange) return { kind: null, rule: "range-request", reason: "range-request-not-a-playable-entrypoint" };
    if (!path) return { kind: null, rule: "invalid-url", reason: "url-has-no-path" };
    return { kind: null, rule: "no-supported-marker", reason: "url-and-content-type-not-recognized" };
  }
  function likelyMediaRequest(details) {
    const type = String(details.type || "");
    if (type === "media" || type === "xmlhttprequest") return true;
    if (type !== "other") return false;
    try { return /\.(m3u8|mpd|mp4|m4v|webm|mov|mp3|m4a|aac|ogg|opus)$/i.test(new URL(details.url).pathname); }
    catch (_) { return false; }
  }

  browser.runtime.onConnect.addListener(port => {
    if (port.name !== "ja-exo-frame") return;
    const sender = port.sender || {};
    const tabId = sender.tab && Number.isInteger(sender.tab.id) ? sender.tab.id : -1;
    const frameId = Number.isInteger(sender.frameId) ? sender.frameId : 0;
    if (tabId < 0) {
      if (takeBudget(diagnosticFrameCounts, -1, MAX_FRAME_DIAGNOSTICS_PER_TAB))
        emitDiagnostic(-1, frameId, "FRAME", { decision: "rejected", reason: "extension-port-has-no-tab", origin: "unknown" });
      try { port.disconnect(); } catch (_) {}
      return;
    }
    const key = frameKey(tabId, frameId);
    lastCandidate.delete(key);
    const senderUrl = String(sender.url || "");
    frames.set(key, { port, active: false, reportedActive: null, handoffActive: false, at: now(), tabId, frameId, senderUrl });
    if (takeBudget(diagnosticFrameCounts, tabId, MAX_FRAME_DIAGNOSTICS_PER_TAB))
      emitDiagnostic(tabId, frameId, "FRAME", { decision: "connected", reason: "content-script-port-open",
        origin: originOf(senderUrl), active: false });
    port.onMessage.addListener(message => {
      const frame = frames.get(key);
      if (!frame || frame.port !== port) return;
      if (message?.type === "HANDOFF_STATE") {
        frame.handoffActive = message.active === true;
        frame.active = !frame.handoffActive;
        frame.at = now();
        if (frame.handoffActive) recent.delete(key);
        else lastCandidate.delete(key);
        return;
      }
      if (!message || message.type !== "FRAME_STATE") return;
      frame.active = message.active === true && !frame.handoffActive;
      frame.at = now();
      if (frame.reportedActive !== frame.active && takeBudget(diagnosticFrameCounts, tabId, MAX_FRAME_DIAGNOSTICS_PER_TAB)) {
        frame.reportedActive = frame.active;
        emitDiagnostic(tabId, frameId, "FRAME", { decision: frame.active ? "accepted" : "rejected",
          reason: String(message.reason || (frame.active ? "visible-video-eligible" : "no-eligible-video" )).slice(0, 80),
          origin: originOf(senderUrl), active: frame.active, videoCount: Number(message.videoCount) || 0 });
      }
      if (frame.active) {
        const queued = recent.get(key) || [];
        for (const item of queued) sendCandidate(key, item);
        recent.delete(key);
      }
    });
    port.onDisconnect.addListener(() => {
      if (frames.get(key)?.port === port) frames.delete(key);
      lastCandidate.delete(key);
      mediaHosts.delete(key);
      recent.delete(key);
    });
  });

  browser.webRequest.onSendHeaders.addListener(details => {
    expire();
    const key = frameKey(details.tabId, details.frameId);
    const pathHint = (() => {
      try { return /\.(m3u8|mpd|mp4|m4v|webm|mov|mp3|m4a|aac|ogg|opus)$/i.test(new URL(details.url).pathname); }
      catch (_) { return false; }
    })();
    if (!pathHint && !likelyMediaRequest(details)) return;
    const diagnostic = takeBudget(diagnosticRequestCounts, details.tabId, MAX_DIAGNOSTIC_REQUESTS_PER_TAB);
    const internalRequest = (details.requestHeaders || []).some(header =>
      String(header.name || "").toLowerCase() === "x-ja-handoff" && String(header.value || "") === "1");
    if (internalRequest) {
      if (diagnostic) emitDiagnostic(details.tabId, details.frameId, "REQ_SEEN", {
        decision: "ignored", reason: "ja-exoplayer-gecko-request", host: hostOf(details.url),
        pathSuffix: suffixOf(details.url), resourceType: String(details.type || "unknown").slice(0, 24),
        status: "pending", contentType: "unknown", fromCache: "unknown"
      });
      return;
    }
    const frame = frames.get(key);
    const entry = {
      at: now(), key, url: details.url, type: details.type,
      headers: safeHeaders(details.requestHeaders), redirects: 0,
      tabId: details.tabId, frameId: details.frameId, diagnostic
    };
    if (diagnostic) emitDiagnostic(details.tabId, details.frameId, "REQ_SEEN", {
      decision: frame ? "observed" : "no-frame-port", reason: frame ? (pathHint ? "media-url-extension" : "media-like-request-type") : "frame-not-connected",
      host: hostOf(details.url), pathSuffix: suffixOf(details.url), resourceType: String(details.type || "unknown").slice(0, 24),
      status: "pending", contentType: "unknown", fromCache: "unknown"
    });
    if (details.tabId < 0 || !frame) return;
    const previous = requests.get(details.requestId);
    if (previous && previous.key === key) entry.redirects = previous.redirects || 0;
    requests.set(details.requestId, entry);
    trim(requests, MAX_PENDING);
  }, { urls: ["http://*/*", "https://*/*"] }, ["requestHeaders"]);

  browser.webRequest.onBeforeRedirect.addListener(details => {
    const item = requests.get(details.requestId);
    if (!item || item.key !== frameKey(details.tabId, details.frameId)) return;
    item.redirects = Math.min((item.redirects || 0) + 1, 12);
    item.at = now();
  }, { urls: ["http://*/*", "https://*/*"] });

  browser.webRequest.onHeadersReceived.addListener(details => {
    const item = requests.get(details.requestId);
    if (!item || item.key !== frameKey(details.tabId, details.frameId)) {
      if (likelyMediaRequest(details) &&
          takeBudget(diagnosticRequestCounts, details.tabId, MAX_DIAGNOSTIC_REQUESTS_PER_TAB)) {
        const headers = details.responseHeaders || [];
        const contentType = (headers.find(h => String(h.name).toLowerCase() === "content-type") || {}).value || "";
        emitDiagnostic(details.tabId, details.frameId, "CLASSIFY", { decision: "reject", reason: "request-not-tracked-at-send-headers",
          rule: "missing-request-record", host: hostOf(details.url), pathSuffix: suffixOf(details.url),
          resourceType: String(details.type || "unknown").slice(0, 24), status: Number(details.statusCode) || 0,
          contentType: String(contentType).split(";")[0].slice(0, 80), fromCache: String(details.fromCache === true) });
      }
      return;
    }
    const contentTypeHeader = (details.responseHeaders || []).find(h => String(h.name).toLowerCase() === "content-type");
    const contentType = contentTypeHeader && contentTypeHeader.value || "";
    const status = Number(details.statusCode) || 0;
    emitRequestDiagnostic(item, "REQ_RESPONSE", { decision: "received", reason: status >= 300 && status < 400 ? "redirect-response" : "final-response",
      host: hostOf(details.url), pathSuffix: suffixOf(details.url), resourceType: String(item.type || "unknown").slice(0, 24),
      status, contentType: String(contentType).split(";")[0].slice(0, 80),
      fromCache: typeof details.fromCache === "boolean" ? String(details.fromCache) : "unknown" });
    // Keep the request paired across the redirect response; the final URL and
    // its own request headers are needed by an external native player.
    if (status >= 300 && status < 400) return;
    if ((status === 0 || status === 200 || status === 206) &&
        mediaResource(details.url, contentType, item.type)) {
      mediaHost(item.key, details.url, item.headers);
    }
    const classification = classify(details.url, contentType, item.type, item.headers);
    emitRequestDiagnostic(item, "CLASSIFY", { decision: classification.kind || "reject", kind: classification.kind || "none",
      reason: classification.reason, rule: classification.rule, host: hostOf(details.url), pathSuffix: suffixOf(details.url),
      status, contentType: String(contentType).split(";")[0].slice(0, 80),
      fromCache: typeof details.fromCache === "boolean" ? String(details.fromCache) : "unknown" });
    if (!classification.kind) return;
    const data = {
      url: details.url,
      kind: classification.kind,
      tabId: details.tabId,
      frameId: details.frameId,
      mimeType: contentType.split(";")[0].trim(),
      headers: item.headers,
      hostHeaders: hostHeadersFor(item.key),
      redirectCount: item.redirects || 0,
      responseStatus: status
    };
    const queued = { at: now(), data, diagnostic: item.diagnostic, tabId: item.tabId, frameId: item.frameId };
    const result = sendCandidate(item.key, queued);
    if (!result.sent) {
      emitRequestDiagnostic(queued, "CANDIDATE_QUEUED", { decision: "queued", reason: result.reason,
        kind: classification.kind, host: hostOf(details.url) });
      const list = recent.get(item.key) || [];
      list.push(queued);
      while (list.length > MAX_RECENT_PER_FRAME) list.shift();
      recent.set(item.key, list);
      trim(recent, 24);
    }
  }, { urls: ["http://*/*", "https://*/*"] }, ["responseHeaders"]);

  browser.webRequest.onResponseStarted.addListener(details => {
    const item = requests.get(details.requestId);
    if (!item || item.key !== frameKey(details.tabId, details.frameId)) return;
    emitRequestDiagnostic(item, "RESPONSE_STARTED", { decision: "started", reason: "response-body-started",
      host: hostOf(details.url), pathSuffix: suffixOf(details.url), status: Number(details.statusCode) || 0,
      fromCache: typeof details.fromCache === "boolean" ? String(details.fromCache) : "unknown" });
    if (!(Number(details.statusCode) >= 300 && Number(details.statusCode) < 400)) requests.delete(details.requestId);
  }, { urls: ["http://*/*", "https://*/*"] });
})();
