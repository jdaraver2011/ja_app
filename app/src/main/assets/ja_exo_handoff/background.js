/* Read-only webRequest capture. Data stays in memory and is forwarded only to
 * the content script in the same Gecko tab/frame that requested the resource. */
(() => {
  "use strict";
  const MAX_PENDING = 96;
  const MAX_RECENT_PER_FRAME = 8;
  const MAX_MEDIA_HOSTS_PER_FRAME = 16;
  const MAX_HEADERS_PER_REQUEST = 40;
  const TTL_MS = 120000;
  const requests = new Map();
  const frames = new Map();
  const recent = new Map();
  const lastCandidate = new Map();
  const mediaHosts = new Map();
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
    if (!frame) return false;
    if (frame.handoffActive) return true;
    if (!frame.active) return false;
    let identity;
    try {
      const url = new URL(item.data.url);
      identity = `${item.data.kind}:${url.origin}${url.pathname}`;
    } catch (_) { return true; }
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
        now() - previous.at < 30000) return true;
    lastCandidate.set(key, { identity, requestSignature, at: now() });
    try { frame.port.postMessage({ type: "STREAM_CANDIDATE", ...item.data }); return true; }
    catch (_) { frames.delete(key); return false; }
  }
  function classify(url, contentType, resourceType, headers) {
    const path = (() => { try { return new URL(url).pathname.toLowerCase(); } catch (_) { return ""; } })();
    const type = String(contentType || "").split(";")[0].trim().toLowerCase();
    if (/\.m3u8$/i.test(path) || /mpegurl|vnd\.apple\.mpegurl/.test(type)) return "hls";
    if (/\.mpd$/i.test(path) || /dash\+xml/.test(type)) return "dash";
    const hasRange = (headers || []).some(h => String(h.name).toLowerCase() === "range");
    if (!hasRange && (/\.(mp4|m4v|webm|mov|mp3|m4a|aac|ogg|opus)$/i.test(path) ||
        (/^(video|audio)\/(mp4|webm|ogg|mpeg|aac|mp4a)/.test(type) && resourceType === "media"))) return "progressive";
    return null;
  }

  browser.runtime.onConnect.addListener(port => {
    if (port.name !== "ja-exo-frame") return;
    const sender = port.sender || {};
    const tabId = sender.tab && Number.isInteger(sender.tab.id) ? sender.tab.id : -1;
    const frameId = Number.isInteger(sender.frameId) ? sender.frameId : 0;
    if (tabId < 0) { try { port.disconnect(); } catch (_) {} return; }
    const key = frameKey(tabId, frameId);
    lastCandidate.delete(key);
    frames.set(key, { port, active: false, handoffActive: false, at: now(), tabId, frameId });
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
    if (details.tabId < 0 || !frames.has(key)) return;
    const pathHint = (() => {
      try { return /\.(m3u8|mpd|mp4|m4v|webm|mov|mp3|m4a|aac|ogg|opus)$/i.test(new URL(details.url).pathname); }
      catch (_) { return false; }
    })();
    if (!pathHint && details.type !== "media" && details.type !== "xmlhttprequest") return;
    const previous = requests.get(details.requestId);
    const redirects = previous && previous.key === key ? previous.redirects || 0 : 0;
    requests.set(details.requestId, {
      at: now(), key, url: details.url, type: details.type,
      headers: safeHeaders(details.requestHeaders), redirects
    });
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
    if (!item || item.key !== frameKey(details.tabId, details.frameId)) return;
    const contentTypeHeader = (details.responseHeaders || []).find(h => String(h.name).toLowerCase() === "content-type");
    const contentType = contentTypeHeader && contentTypeHeader.value || "";
    const status = Number(details.statusCode) || 0;
    // Keep the request paired across the redirect response; the final URL and
    // its own request headers are needed by an external native player.
    if (status >= 300 && status < 400) return;
    requests.delete(details.requestId);
    if ((status === 0 || status === 200 || status === 206) &&
        mediaResource(details.url, contentType, item.type)) {
      mediaHost(item.key, details.url, item.headers);
    }
    const kind = classify(details.url, contentType, item.type, item.headers);
    if (!kind) return;
    const data = {
      url: details.url,
      kind,
      tabId: details.tabId,
      frameId: details.frameId,
      mimeType: contentType.split(";")[0].trim(),
      headers: item.headers,
      hostHeaders: hostHeadersFor(item.key),
      redirectCount: item.redirects || 0,
      responseStatus: status
    };
    const queued = { at: now(), data };
    if (!sendCandidate(item.key, queued)) {
      const list = recent.get(item.key) || [];
      list.push(queued);
      while (list.length > MAX_RECENT_PER_FRAME) list.shift();
      recent.set(item.key, list);
      trim(recent, 24);
    }
  }, { urls: ["http://*/*", "https://*/*"] }, ["responseHeaders"]);
})();
