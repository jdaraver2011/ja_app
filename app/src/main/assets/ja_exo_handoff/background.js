/* Read-only webRequest capture. Data stays in memory and is forwarded only to
 * the content script in the same Gecko tab/frame that requested the resource. */
(() => {
  "use strict";
  const MAX_PENDING = 96;
  const MAX_RECENT_PER_FRAME = 8;
  const TTL_MS = 120000;
  const requests = new Map();
  const frames = new Map();
  const recent = new Map();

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
  }
  function sendCandidate(key, item) {
    const frame = frames.get(key);
    if (!frame || !frame.active) return false;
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
    frames.set(key, { port, active: false, at: now() });
    port.onMessage.addListener(message => {
      if (!message || message.type !== "FRAME_STATE") return;
      const frame = frames.get(key);
      if (!frame || frame.port !== port) return;
      frame.active = message.active === true;
      frame.at = now();
      if (frame.active) {
        const queued = recent.get(key) || [];
        for (const item of queued) sendCandidate(key, item);
        recent.delete(key);
      }
    });
    port.onDisconnect.addListener(() => {
      if (frames.get(key)?.port === port) frames.delete(key);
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
    requests.set(details.requestId, {
      at: now(), key, url: details.url, type: details.type,
      headers: (details.requestHeaders || []).map(h => ({ name: h.name, value: h.value || "" }))
    });
    trim(requests, MAX_PENDING);
  }, { urls: ["http://*/*", "https://*/*"] }, ["requestHeaders"]);

  browser.webRequest.onHeadersReceived.addListener(details => {
    const item = requests.get(details.requestId);
    if (!item || item.key !== frameKey(details.tabId, details.frameId)) return;
    requests.delete(details.requestId);
    const contentTypeHeader = (details.responseHeaders || []).find(h => String(h.name).toLowerCase() === "content-type");
    const contentType = contentTypeHeader && contentTypeHeader.value || "";
    const kind = classify(details.url, contentType, item.type, item.headers);
    if (!kind) return;
    const data = {
      url: details.url,
      kind,
      mimeType: contentType.split(";")[0].trim(),
      headers: item.headers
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
