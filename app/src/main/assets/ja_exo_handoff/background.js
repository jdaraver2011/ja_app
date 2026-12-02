/* Read-only webRequest capture. Data stays in memory and is forwarded only to
 * the content script in the same Gecko tab/frame that requested the resource. */
(() => {
  "use strict";
  const MAX_PENDING = 96;
  const MAX_RECENT_PER_FRAME = 8;
  const MAX_MEDIA_HOSTS_PER_FRAME = 16;
  const MAX_HEADERS_PER_REQUEST = 40;
  const MAX_CAPTURED_POST_BODY_BYTES = 32 * 1024;
  const TTL_MS = 120000;
  const MAX_DIAGNOSTIC_REQUESTS_PER_TAB = 30;
  const MAX_BODY_INSPECTIONS_PER_TAB = 60;
  const MAX_ACTIVE_BODY_INSPECTIONS_PER_TAB = 6;
  const MAX_BODY_SNIFF_SKIP_DIAGNOSTICS_PER_TAB = 12;
  const MAX_BODY_BYTES = 256 * 1024;
  const MAX_FRAME_DIAGNOSTICS_PER_TAB = 12;
  const MAX_SUCCESS_PROFILES_PER_TAB = 24;
  const MAX_HLS_REFERENCES_PER_FRAME = 96;
  const MAX_CONFIG_SOURCE_REFERENCES_PER_FRAME = 24;
  const DIAGNOSTIC_WINDOW_MS = 180000;
  const requests = new Map();
  const requestBodies = new Map();
  const frames = new Map();
  const hlsSources = new Map();
  const pageNetworkHints = new Map();
  const pendingHandoffCandidates = new Map();
  const observedHlsChildren = new Map();
  const bodyInspectionRequests = new Map();
  const mediaElementSources = new Map();
  const recent = new Map();
  const lastCandidate = new Map();
  const mediaHosts = new Map();
  const diagnosticRequestCounts = new Map();
  const successfulProfileCounts = new Map();
  const diagnosticFrameCounts = new Map();
  const bodyInspectionCounts = new Map();
  const jsonShapeCounts = new Map();
  const activeBodyInspections = new Map();
  const bodySniffSkipDiagnosticCounts = new Map();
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
      eventAtMs: now(),
      tabId: Number.isInteger(tabId) ? tabId : -1,
      frameId: Number.isInteger(frameId) ? frameId : -1,
      ...fields
    };
    const frame = frames.get(frameKey(message.tabId, message.frameId)) ||
      Array.from(frames.values()).find(candidate => candidate.tabId === message.tabId);
    if (frame && frame.pageLoadId && !message.pageLoadId) message.pageLoadId = frame.pageLoadId;
    if (frame && frame.port) {
      try { frame.port.postMessage(message); return true; }
      catch (_) { /* Log a bounded, URL-free fallback below. */ }
    }
    try { console.info("[JA_EXO_DIAG]", JSON.stringify(message)); } catch (_) {}
    return false;
  }
  function emitRequestDiagnostic(item, stage, fields = {}) {
    if (!item || !item.diagnostic) return;
    emitDiagnostic(item.tabId, item.frameId, stage, {
      requestId: String(item.traceRequestId || "na").slice(0, 80), ...fields
    });
  }
  function trim(map, max) {
    while (map.size > max) map.delete(map.keys().next().value);
  }
  function expire() {
    const cutoff = now() - TTL_MS;
    for (const [id, item] of requests) if (item.at < cutoff) requests.delete(id);
    for (const [id, item] of requestBodies) if (item.at < cutoff) requestBodies.delete(id);
    for (const [key, list] of recent) {
      const keep = list.filter(item => item.at >= cutoff);
      if (keep.length) recent.set(key, keep); else recent.delete(key);
    }
    for (const [key, list] of hlsSources) {
      const keep = list.filter(item => item.at >= cutoff);
      if (keep.length) hlsSources.set(key, keep); else hlsSources.delete(key);
    }
    for (const [key, list] of mediaElementSources) {
      const keep = list.filter(item => item.at >= cutoff);
      if (keep.length) mediaElementSources.set(key, keep); else mediaElementSources.delete(key);
    }
    for (const [key, list] of pageNetworkHints) {
      const keep = list.filter(item => item.at >= cutoff);
      if (keep.length) pageNetworkHints.set(key, keep); else pageNetworkHints.delete(key);
    }
    for (const [key, list] of observedHlsChildren) {
      const keep = list.filter(item => item.at >= cutoff);
      if (keep.length) observedHlsChildren.set(key, keep); else observedHlsChildren.delete(key);
    }
    for (const [key, hosts] of mediaHosts) {
      for (const [host, item] of hosts) if (item.at < cutoff) hosts.delete(host);
      if (!hosts.size) mediaHosts.delete(key);
    }
  }
  function canonicalRequestUrl(rawUrl) {
    try {
      const url = new URL(rawUrl);
      if (!/^https?:$/.test(url.protocol)) return "";
      url.hash = "";
      return url.href;
    } catch (_) { return ""; }
  }
  function rememberHlsSource(key, rawUrl) {
    const url = canonicalRequestUrl(rawUrl);
    if (!url) return false;
    const list = hlsSources.get(key) || [];
    const previous = list.findIndex(item => item.url === url);
    if (previous >= 0) list.splice(previous, 1);
    list.push({ url, at: now() });
    while (list.length > 8) list.shift();
    hlsSources.set(key, list);
    return true;
  }
  function consumeHlsSource(key, rawUrl) {
    const url = canonicalRequestUrl(rawUrl);
    const list = hlsSources.get(key);
    if (!url || !list) return false;
    const index = list.findIndex(item => item.url === url && now() - item.at <= TTL_MS);
    if (index < 0) return false;
    list.splice(index, 1);
    if (list.length) hlsSources.set(key, list); else hlsSources.delete(key);
    return true;
  }
  function rememberMediaElementSource(key, rawUrl) {
    const url = canonicalRequestUrl(rawUrl);
    if (!url) return false;
    const list = mediaElementSources.get(key) || [];
    const previous = list.findIndex(item => item.url === url);
    if (previous >= 0) list.splice(previous, 1);
    list.push({ url, at: now() });
    while (list.length > 8) list.shift();
    mediaElementSources.set(key, list);
    return true;
  }
  function isReportedMediaElementSource(key, rawUrl) {
    const url = canonicalRequestUrl(rawUrl);
    const list = mediaElementSources.get(key);
    return !!url && !!list && list.some(item => item.url === url && now() - item.at <= TTL_MS);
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
    let parsed;
    try { parsed = new URL(url); } catch (_) { return; }
    const host = parsed.hostname.toLowerCase();
    const origin = parsed.origin.toLowerCase();
    if (!host || !origin) return;
    let hosts = mediaHosts.get(key);
    if (!hosts) { hosts = new Map(); mediaHosts.set(key, hosts); }
    // Keep separate HTTP/HTTPS and non-standard-port profiles. A host-only key
    // can otherwise apply the wrong browser context to a CDN endpoint.
    hosts.set(origin, { at: now(), host, origin, headers: safeHeaders(headers) });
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
    return hosts ? Array.from(hosts.values(), item => ({
      host: item.host, origin: item.origin, headers: item.headers
    })) : [];
  }

  async function hmacTag(frame, value) {
    if (!frame || !frame.hmacKeyPromise || typeof value !== "string") return "na";
    try {
      const key = await frame.hmacKeyPromise;
      const signature = new Uint8Array(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(value)));
      return Array.from(signature.subarray(0, 6), byte => byte.toString(16).padStart(2, "0")).join("");
    } catch (_) { return "err"; }
  }
  async function routeFingerprint(frame, url) {
    try {
      const parsed = new URL(url);
      const path = parsed.pathname;
      const suffix = path.split("/").pop() || "";
      const ext = (suffix.match(/\.([a-z0-9]{1,8})$/i) || [])[1] || "noext";
      return `${ext.toLowerCase()}-${await hmacTag(frame, `path:${path}`)}`;
    } catch (_) { return "unknown"; }
  }
  function requestRole(url, contentType, resourceType, referenceRole = "") {
    let path = "";
    try { path = new URL(url).pathname.toLowerCase(); } catch (_) {}
    const mime = String(contentType || "").toLowerCase();
    if (/\.m3u8$/i.test(path) || /mpegurl|vnd\.apple\.mpegurl/.test(mime)) return "playlist";
    if (/\.mpd$/i.test(path) || /dash\+xml/.test(mime)) return "manifest";
    if (/\.(key|m4s|ts|mp4|aac|m4a|mp3|webm|vtt|srt)$/i.test(path)) return "media-or-sidecar";
    if (referenceRole) return referenceRole;
    return resourceType === "media" ? "media-unknown-route" : "unknown";
  }
  function resourceReferenceKey(rawUrl) {
    try {
      const url = new URL(rawUrl);
      if (!/^https?:$/.test(url.protocol)) return "";
      return `${url.origin.toLowerCase()}${url.pathname}`;
    } catch (_) { return ""; }
  }
  function rememberPageNetworkHint(key, rawUrl, kind, method) {
    const routeKey = resourceReferenceKey(rawUrl);
    if (!routeKey) return false;
    const list = pageNetworkHints.get(key) || [];
    list.push({ routeKey, kind: String(kind || "unknown").slice(0, 16),
      method: String(method || "GET").slice(0, 8), at: now() });
    while (list.length > 64) list.shift();
    pageNetworkHints.set(key, list);
    return true;
  }
  function pageNetworkHintFor(key, rawUrl) {
    const routeKey = resourceReferenceKey(rawUrl);
    const list = pageNetworkHints.get(key) || [];
    return routeKey ? [...list].reverse().find(item => item.routeKey === routeKey && now() - item.at <= TTL_MS) || null : null;
  }
  function hlsReferenceFor(frame, rawUrl) {
    const key = resourceReferenceKey(rawUrl);
    const reference = key && frame && frame.hlsReferences && frame.hlsReferences.get(key);
    return reference && now() - reference.at <= TTL_MS ? reference : null;
  }
  function configSourceFor(frame, rawUrl) {
    const key = resourceReferenceKey(rawUrl);
    const reference = key && frame && frame.configSourceReferences && frame.configSourceReferences.get(key);
    return reference && now() - reference.at <= TTL_MS ? reference : null;
  }
  function collectHlsReferences(text, baseUrl) {
    const found = new Map();
    let nextLineRole = "media-segment";
    const add = (raw, role) => {
      try {
        const resolved = new URL(String(raw || "").trim(), baseUrl);
        if (!/^https?:$/.test(resolved.protocol)) return;
        const key = resourceReferenceKey(resolved.href);
        if (key && !found.has(key)) found.set(key, { url: resolved.href, role });
      } catch (_) {}
    };
    for (const rawLine of String(text || "").split(/\r?\n/).slice(0, 4096)) {
      const line = rawLine.trim();
      if (!line) continue;
      if (line.startsWith("#EXT-X-STREAM-INF:")) { nextLineRole = "child-playlist"; continue; }
      if (line.startsWith("#EXT-X-I-FRAME-STREAM-INF:")) {
        const uri = line.match(/\bURI="([^"]+)"/i)?.[1];
        if (uri) add(uri, "iframe-playlist");
        continue;
      }
      if (line.startsWith("#EXT-X-MEDIA:")) {
        const uri = line.match(/\bURI="([^"]+)"/i)?.[1];
        if (uri) add(uri, "alternate-playlist");
        continue;
      }
      if (line.startsWith("#EXT-X-KEY:") || line.startsWith("#EXT-X-SESSION-KEY:")) {
        const uri = line.match(/\bURI="([^"]+)"/i)?.[1];
        if (uri) add(uri, "key");
        continue;
      }
      if (line.startsWith("#EXT-X-MAP:")) {
        const uri = line.match(/\bURI="([^"]+)"/i)?.[1];
        if (uri) add(uri, "init-segment");
        continue;
      }
      if (line.startsWith("#EXT-X-PART:") || line.startsWith("#EXT-X-PRELOAD-HINT:")) {
        const uri = line.match(/\bURI="([^"]+)"/i)?.[1];
        if (uri) add(uri, "partial-segment");
        continue;
      }
      if (line.startsWith("#")) continue;
      add(line, nextLineRole);
      nextLineRole = "media-segment";
    }
    return Array.from(found.values()).slice(0, MAX_HLS_REFERENCES_PER_FRAME);
  }
  function collectConfigSourceReferences(text, baseUrl) {
    const normalized = String(text || "").slice(0, MAX_BODY_BYTES)
      .replace(/\\\//g, "/").replace(/\\u002[fF]/g, "/").replace(/&amp;/gi, "&");
    const preferred = /^(file|src|source|sources|hls|playlist|url|manifest|dash)$/i;
    const found = new Map();
    const add = (raw, field) => {
      try {
        const resolved = new URL(String(raw || "").trim(), baseUrl);
        if (!/^https?:$/.test(resolved.protocol)) return;
        const key = resourceReferenceKey(resolved.href);
        if (key && !found.has(key)) found.set(key, { url: resolved.href, field: String(field || "source").slice(0, 32) });
      } catch (_) {}
    };
    try {
      const json = JSON.parse(normalized);
      const visit = (value, key = "", depth = 0) => {
        if (depth > 8 || found.size >= MAX_CONFIG_SOURCE_REFERENCES_PER_FRAME || value == null) return;
        if (typeof value === "string") {
          if (preferred.test(key) && (/^(?:https?:)?\/\//i.test(value.trim()) || /^(?:\/|\.\.?\/)[^\s"']{1,2048}$/.test(value.trim()))) add(value, key);
        } else if (Array.isArray(value)) {
          value.slice(0, 32).forEach(item => visit(item, key, depth + 1));
        } else if (typeof value === "object") {
          Object.entries(value).slice(0, 64).forEach(([childKey, child]) => visit(child, childKey, depth + 1));
        }
      };
      visit(json);
    } catch (_) { /* Manifest references are handled by the existing scanner. */ }
    return Array.from(found.values()).slice(0, MAX_CONFIG_SOURCE_REFERENCES_PER_FRAME);
  }
  async function emitFailedCandidateGeckoRequest(item, url, status, contentType, fromCache) {
    const frame = frames.get(item.key);
    if (!frame || !frame.hmacKeyPromise || status < 400) return;
    try {
      const parsed = new URL(url);
      const manifestReference = hlsReferenceFor(frame, url);
      if ((!manifestReference && (!frame.candidateOrigin || parsed.origin.toLowerCase() !== frame.candidateOrigin ||
          parsed.pathname === frame.candidatePath)) ||
          (!["xmlhttprequest", "media", "other"].includes(String(item.type || "")) && !manifestReference) ||
          !takeBudget(successfulProfileCounts, item.tabId, MAX_SUCCESS_PROFILES_PER_TAB)) return;
      const entries = Array.from(parsed.searchParams.entries()).slice(0, 12);
      const queryKeys = Array.from(new Set(entries.map(([name]) => name.replace(/[^a-zA-Z0-9_.-]/g, "_").slice(0, 32)))).join(",") || "none";
      const queryTags = (await Promise.all(entries.map(async ([name, value]) =>
        `${name.replace(/[^a-zA-Z0-9_.-]/g, "_").slice(0, 32)}:${await hmacTag(frame, value)}`))).sort().join(",") || "none";
      const headers = item.headers || [];
      const headerNames = Array.from(new Set(headers.map(header =>
        String(header.name || "").toLowerCase().replace(/[^a-z0-9_.-]/g, "_").slice(0, 32)))).sort().join(",") || "none";
      const sensitive = headers.filter(header => /^(cookie|authorization|proxy-authorization|referer|origin|user-agent)$/i.test(header.name) ||
        /(token|auth|session|signature|csrf|api[-_]?key)/i.test(header.name)).slice(0, 16);
      const headerTags = (await Promise.all(sensitive.map(async header =>
        `${header.name.toLowerCase().replace(/[^a-z0-9_.-]/g, "_").slice(0, 32)}:${await hmacTag(frame, header.value)}`))).sort().join(",") || "none";
      const candidateRoute = frame.candidatePath
        ? await routeFingerprint(frame, `${parsed.origin}${frame.candidatePath}`) : "unknown";
      emitDiagnostic(item.tabId, item.frameId, "GECKO_CANDIDATE_REQUEST_FAILED", {
        decision: "failed", reason: "gecko-page-request-for-candidate-origin-failed",
        requestId: String(item.traceRequestId || "na").slice(0, 80),
        scheme: parsed.protocol.replace(":", "").toLowerCase(), host: parsed.host.toLowerCase().slice(0, 180),
          role: requestRole(url, contentType, item.type, hlsReferenceFor(frame, url)?.role), route: await routeFingerprint(frame, url),
        requestedRoute: await routeFingerprint(frame, item.requestedUrl || item.url || url),
        candidateRoute, candidateRouteMatch: await routeFingerprint(frame, url) === candidateRoute,
        manifestReference: manifestReference ? "true" : "false", referenceRole: manifestReference?.role || "none",
        redirects: Math.min(Number(item.redirects) || 0, 12), status,
        contentType: String(contentType || "").split(";")[0].slice(0, 80),
        fromCache: typeof fromCache === "boolean" ? String(fromCache) : "unknown",
        resourceType: String(item.type || "unknown").slice(0, 24), method: String(item.method || "GET").slice(0, 8),
        queryKeys, queryTags, headerNames, headerTags
      });
    } catch (_) { /* Diagnostics must not affect page requests. */ }
  }

  async function emitSuccessfulGeckoProfile(item, url, status, reason, contentType, fromCache) {
    const frame = frames.get(item.key);
    if (!frame || !frame.hmacKeyPromise ||
        !takeBudget(successfulProfileCounts, item.tabId, MAX_SUCCESS_PROFILES_PER_TAB)) return;
    try {
      const parsed = new URL(url);
      const entries = Array.from(parsed.searchParams.entries()).slice(0, 12);
      const queryKeys = Array.from(new Set(entries.map(([name]) => name.replace(/[^a-zA-Z0-9_.-]/g, "_").slice(0, 32)))).join(",") || "none";
      const queryTags = (await Promise.all(entries.map(async ([name, value]) =>
        `${name.replace(/[^a-zA-Z0-9_.-]/g, "_").slice(0, 32)}:${await hmacTag(frame, value)}`))).sort().join(",") || "none";
      const headers = item.headers || [];
      const headerNames = Array.from(new Set(headers.map(header =>
        String(header.name || "").toLowerCase().replace(/[^a-z0-9_.-]/g, "_").slice(0, 32)))).sort().join(",") || "none";
      const sensitive = (item.headers || []).filter(header => /^(cookie|authorization|proxy-authorization|referer|origin|user-agent)$/i.test(header.name) ||
        /(token|auth|session|signature|csrf|api[-_]?key)/i.test(header.name)).slice(0, 16);
      const headerTags = (await Promise.all(sensitive.map(async header =>
        `${header.name.toLowerCase().replace(/[^a-z0-9_.-]/g, "_").slice(0, 32)}:${await hmacTag(frame, header.value)}`))).sort().join(",") || "none";
      const route = await routeFingerprint(frame, url);
      const requestedRoute = await routeFingerprint(frame, item.requestedUrl || item.url || url);
      const candidateRoute = frame.candidatePath
        ? await routeFingerprint(frame, `${parsed.origin}${frame.candidatePath}`) : "unknown";
      emitDiagnostic(item.tabId, item.frameId, "GECKO_SUCCESS_PROFILE", {
        decision: "observed", reason,
        requestId: String(item.traceRequestId || "na").slice(0, 80),
        scheme: parsed.protocol.replace(":", "").toLowerCase(),
        host: parsed.host.toLowerCase().slice(0, 180), route, requestedRoute, candidateRoute,
        candidateRouteMatch: route === candidateRoute,
        role: requestRole(url, contentType, item.type, hlsReferenceFor(frame, url)?.role),
        redirects: Math.min(Number(item.redirects) || 0, 12), status,
        contentType: String(contentType || "").split(";")[0].slice(0, 80),
        fromCache: typeof fromCache === "boolean" ? String(fromCache) : "unknown",
        resourceType: String(item.type || "unknown").slice(0, 24), method: String(item.method || "GET").slice(0, 8),
        queryKeys, queryTags, headerNames, headerTags
      });
      const manifestReference = hlsReferenceFor(frame, url);
      const isChildPath = frame.hmacComparisonActive && frame.candidatePageLoadId === frame.pageLoadId &&
        frame.candidatePath && (manifestReference || parsed.origin.toLowerCase() === frame.candidateOrigin) &&
        parsed.pathname !== frame.candidatePath && (mediaResource(url, "", item.type) || !!manifestReference);
      if (isChildPath) {
        if (!frame.hmacStartedAt) {
          frame.hmacStartedAt = now();
          const windowMs = 180000;
          frame.hmacExpiresAt = frame.hmacStartedAt + windowMs;
          emitDiagnostic(item.tabId, item.frameId, "HMAC_COMPARE_STARTED", {
            decision: "started", reason: "first-successful-post-fallback-media-request",
            pageLoadId: frame.pageLoadId, windowMs
          });
          frame.hmacClearTimer = setTimeout(() => completeHmacComparison(
            item.tabId, item.frameId, frame, "three-minute-window-expired"), windowMs);
        }
        frame.hmacSuccessfulChildCount++;
        if (frame.hmacSuccessfulChildCount >= 3) completeHmacComparison(item.tabId, item.frameId, frame, "three-successful-child-requests");
      }
    } catch (_) { /* Diagnostics must never change playback behavior. */ }
  }
  function completeHmacComparison(tabId, frameId, frame, reason) {
    if (!frame || !frame.hmacComparisonActive) return;
    const profiles = frame.hmacSuccessfulChildCount;
    frame.hmacComparisonActive = false;
    frame.hmacKeyPromise = null;
    frame.hmacExpiresAt = 0;
    frame.hmacSuccessfulChildCount = 0;
    frame.hmacStartedAt = 0;
    if (frame.hmacClearTimer) clearTimeout(frame.hmacClearTimer);
    frame.hmacClearTimer = 0;
    emitDiagnostic(tabId, frameId, "HMAC_COMPARE_COMPLETE", {
      decision: "complete", reason, profiles, pageLoadId: frame.pageLoadId || "unknown"
    });
  }

  function responseContext(headers) {
    const values = new Map((headers || []).map(header => [String(header.name || "").toLowerCase(), String(header.value || "")]));
    return {
      responseContentEncoding: (values.get("content-encoding") || "").slice(0, 40),
      responseAcceptRanges: (values.get("accept-ranges") || "").slice(0, 40),
      responseContentRange: (values.get("content-range") || "").slice(0, 100)
    };
  }
  function capturePostBody(details) {
    const requestBody = details && details.requestBody;
    if (!requestBody) return { mode: "empty", bytes: 0 };
    if (Array.isArray(requestBody.raw) && requestBody.raw.length) {
      const chunks = [];
      let total = 0;
      for (const part of requestBody.raw) {
        if (!part || !part.bytes) continue;
        const bytes = new Uint8Array(part.bytes);
        total += bytes.byteLength;
        if (total > MAX_CAPTURED_POST_BODY_BYTES) return { mode: "unsupported", bytes: total };
        chunks.push(bytes);
      }
      if (!total) return { mode: "empty", bytes: 0 };
      const merged = new Uint8Array(total);
      let offset = 0;
      for (const chunk of chunks) { merged.set(chunk, offset); offset += chunk.byteLength; }
      let binary = "";
      for (let start = 0; start < merged.length; start += 8192) {
        binary += String.fromCharCode(...merged.subarray(start, Math.min(start + 8192, merged.length)));
      }
      return { mode: "base64", body: btoa(binary), bytes: total };
    }
    if (requestBody.formData && typeof requestBody.formData === "object") {
      const pairs = [];
      for (const [name, values] of Object.entries(requestBody.formData)) {
        for (const value of Array.isArray(values) ? values : [values]) {
          if (typeof value !== "string") return { mode: "unsupported", bytes: 0 };
          pairs.push([name, value]);
        }
      }
      const body = new URLSearchParams(pairs).toString();
      const bytes = new TextEncoder().encode(body).byteLength;
      return bytes <= MAX_CAPTURED_POST_BODY_BYTES
        ? { mode: "form-urlencoded", body, bytes }
        : { mode: "unsupported", bytes };
    }
    return { mode: "unsupported", bytes: 0 };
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
      hostHeaders: item.data.hostHeaders,
      requestMethod: item.data.requestMethod,
      requestBodyMode: item.data.requestBodyMode,
      requestBody: item.data.requestBodyBase64 || item.data.requestBodyText || ""
    });
    const previous = lastCandidate.get(key);
    if (previous && previous.identity === identity && previous.requestSignature === requestSignature &&
        now() - previous.at < 30000) {
      emitRequestDiagnostic(item, "DEDUPED", { decision: "skip", reason: "same-url-and-request-context", kind: item.data.kind,
        host: hostOf(item.data.url) });
      return { sent: true, reason: "deduped" };
    }
    frame.candidateOrigin = (() => { try { return new URL(item.data.url).origin.toLowerCase(); } catch (_) { return ""; } })();
    frame.candidatePath = (() => { try { return new URL(item.data.url).pathname; } catch (_) { return ""; } })();
    frame.candidatePageLoadId = frame.pageLoadId;
    lastCandidate.set(key, { identity, requestSignature, at: now() });
    try {
      const { headers, hostHeaders, ...scalarData } = item.data;
      frame.port.postMessage({ type: "STREAM_CANDIDATE", ...scalarData,
        pageLoadId: frame.pageLoadId || "unknown",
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
  function extensionlessChildrenFor(frame, manifestUrl) {
    const manifestKey = resourceReferenceKey(manifestUrl);
    if (!manifestKey || !frame?.hlsReferences) return [];
    return Array.from(frame.hlsReferences.values()).filter(reference => {
      if (resourceReferenceKey(reference.manifestUrl) !== manifestKey) return false;
      try { return suffixOf(reference.url) === "<no-extension>"; } catch (_) { return false; }
    });
  }
  function needsChildConfirmation(frame, item) {
    if (!item || item.data?.kind !== "hls") return false;
    return extensionlessChildrenFor(frame, item.data.url).length > 0;
  }
  function dispatchCandidate(key, item) {
    const frame = frames.get(key);
    if (!frame) return { sent: false, reason: "frame-port-missing" };
    if (frame.handoffActive || !needsChildConfirmation(frame, item)) return sendCandidate(key, item);
    const candidateKey = resourceReferenceKey(item.data.url);
    const priorChild = (observedHlsChildren.get(key) || []).find(observed =>
      resourceReferenceKey(observed.reference.manifestUrl) === candidateKey &&
      resourceReferenceKey(observed.url) === resourceReferenceKey(observed.reference.url) && now() - observed.at <= 60000);
    if (priorChild) {
      emitRequestDiagnostic(item, "CANDIDATE_CHILD_CONFIRMATION", { decision: "confirmed", outcome: "confirmed",
        reason: "listed-child-request-observed-before-candidate", role: priorChild.reference.role,
        lateConfirmed: false, hold_ms: 0 });
      item.data.hostHeaders = hostHeadersFor(key);
      return sendCandidate(key, item);
    }
    const queue = pendingHandoffCandidates.get(key) || [];
    const existing = queue.find(entry => resourceReferenceKey(entry.item.data.url) === resourceReferenceKey(item.data.url));
    if (existing) {
      existing.item = item;
    } else {
      const entry = { item, at: now(), unconfirmed: false, timer: 0, expiryTimer: 0 };
      entry.timer = setTimeout(() => {
        const current = pendingHandoffCandidates.get(key) || [];
        if (!current.includes(entry)) return;
        entry.unconfirmed = true;
        emitRequestDiagnostic(entry.item, "CANDIDATE_GATE", { decision: "unconfirmed", outcome: "unconfirmed",
          reason: "listed-extensionless-child-not-observed-within-window", kind: "hls", hold_ms: now() - entry.at });
      }, 4500);
      entry.expiryTimer = setTimeout(() => {
        const current = pendingHandoffCandidates.get(key) || [];
        const remaining = current.filter(candidate => candidate !== entry);
        if (remaining.length) pendingHandoffCandidates.set(key, remaining);
        else pendingHandoffCandidates.delete(key);
        emitRequestDiagnostic(entry.item, "CANDIDATE_GATE", { decision: "expired", outcome: "no-match",
          reason: "no-listed-child-observed-within-60s", kind: "hls", hold_ms: now() - entry.at });
      }, 60000);
      queue.push(entry);
      while (queue.length > 8) {
        const removed = queue.shift();
        if (removed.timer) clearTimeout(removed.timer);
        if (removed.expiryTimer) clearTimeout(removed.expiryTimer);
        emitRequestDiagnostic(removed.item, "CANDIDATE_GATE", { decision: "expired", outcome: "no-match",
          reason: "pending-candidate-cap-reached", kind: "hls", hold_ms: now() - removed.at, truncated: 1 });
      }
      pendingHandoffCandidates.set(key, queue);
    }
    emitRequestDiagnostic(item, "CANDIDATE_GATE", { decision: "waiting", reason: "extensionless-hls-needs-child-confirmation",
      kind: "hls", host: hostOf(item.data.url), pathSuffix: suffixOf(item.data.url), hold_ms: 4500,
      extensionlessChildCount: extensionlessChildrenFor(frame, item.data.url).length });
    return { sent: true, reason: "awaiting-child-confirmation" };
  }
  function releaseDeferredCandidate(inspection, reason) {
    const item = inspection && inspection.waitingCandidate;
    if (!item) return;
    if (inspection.waitTimer) clearTimeout(inspection.waitTimer);
    inspection.waitTimer = 0;
    inspection.waitingCandidate = null;
    emitRequestDiagnostic(item, "CANDIDATE_BODY_WAIT", { decision: "released", reason,
      kind: "hls", host: hostOf(item.data.url), pathSuffix: suffixOf(item.data.url) });
    dispatchCandidate(inspection.key, item);
  }
  function matchCandidateChild(frame, candidateUrl, requestUrl) {
    let candidate, request;
    try { candidate = new URL(candidateUrl); request = new URL(requestUrl); } catch (_) { return null; }
    const refs = frame && frame.hlsReferences;
    if (!refs) return null;
    const candidateKey = resourceReferenceKey(candidate.href);
    const requestKey = resourceReferenceKey(request.href);
    const refsForCandidate = Array.from(refs.values()).filter(ref => resourceReferenceKey(ref.manifestUrl) === candidateKey);
    const exact = refsForCandidate.find(ref => resourceReferenceKey(ref.url) === requestKey);
    if (exact) return { kind: "exact", role: exact.role };
    const basename = request.pathname.split("/").filter(Boolean).pop();
    if (!basename) return null;
    const rewritten = refsForCandidate.find(ref => {
      try { const u = new URL(ref.url); return u.pathname.split("/").filter(Boolean).pop() === basename; }
      catch (_) { return false; }
    });
    return rewritten ? { kind: "rewrite", role: rewritten.role, listedUrl: rewritten.url } : null;
  }
  function confirmPendingCandidateForChild(key, requestUrl) {
    const frame = frames.get(key);
    const queue = pendingHandoffCandidates.get(key) || [];
    if (!frame || !queue.length) return;
    for (const entry of [...queue]) {
      const match = matchCandidateChild(frame, entry.item.data.url, requestUrl);
      if (!match) continue;
      clearTimeout(entry.timer);
      clearTimeout(entry.expiryTimer);
      const remaining = (pendingHandoffCandidates.get(key) || []).filter(candidate => candidate !== entry);
      if (remaining.length) pendingHandoffCandidates.set(key, remaining);
      else pendingHandoffCandidates.delete(key);
      void Promise.all([routeFingerprint(frame, requestUrl), match.listedUrl
        ? routeFingerprint(frame, match.listedUrl) : Promise.resolve("exact")]).then(([requestRoute, listedChildRoute]) =>
        emitRequestDiagnostic(entry.item, "CANDIDATE_CHILD_CONFIRMATION", {
          decision: match.kind === "exact" ? "confirmed" : "rewrite",
          reason: match.kind === "exact" ? "gecko-request-matches-master-child" : "same-last-path-segment-different-route-prefix",
          role: match.role, requestRoute, listedChildRoute, outcome: match.kind === "exact" ? "confirmed" : "rewrite",
          lateConfirmed: entry.unconfirmed, hold_ms: now() - entry.at
        }));
      if (match.kind === "exact") {
        entry.item.data.hostHeaders = hostHeadersFor(key);
        const result = sendCandidate(key, entry.item);
        if (!result.sent && ["frame-not-active", "frame-port-missing"].includes(result.reason)) {
          const recentCandidates = recent.get(key) || [];
          recentCandidates.push(entry.item);
          while (recentCandidates.length > MAX_RECENT_PER_FRAME) recentCandidates.shift();
          recent.set(key, recentCandidates);
          trim(recent, 24);
        }
      }
    }
  }
  function classify(url, contentType, resourceType, headers, reportedPlayerSource = false) {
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
    // An exact URL reported by a media element or player config is strong
    // evidence for opaque routes; unrelated requests are never promoted.
    if (reportedPlayerSource && ["media", "other", "xmlhttprequest"].includes(resourceType) &&
        !/^(text\/html|image\/|application\/(json|javascript|xml))/.test(type))
      return { kind: "progressive", rule: "observed-player-source-request", reason: "reported-player-source-with-opaque-route" };
    if (hasRange) return { kind: null, rule: "range-request", reason: "range-request-not-a-playable-entrypoint" };
    if (!path) return { kind: null, rule: "invalid-url", reason: "url-has-no-path" };
    return { kind: null, rule: "no-supported-marker", reason: "url-and-content-type-not-recognized" };
  }
  function likelyMediaRequest(details, frame) {
    const type = String(details.type || "");
    if (type === "media" || type === "xmlhttprequest") return true;
    if (type !== "other") return false;
    try { return /\.(m3u8|mpd|mp4|m4v|webm|mov|mp3|m4a|aac|ogg|opus)$/i.test(new URL(details.url).pathname) ||
      !!hlsReferenceFor(frame, details.url) || !!configSourceFor(frame, details.url); }
    catch (_) { return false; }
  }

  function manifestKind(url) {
    try {
      const path = new URL(url).pathname.toLowerCase();
      if (/\.m3u8$/.test(path)) return "hls";
      if (/\.mpd$/.test(path)) return "dash";
    } catch (_) {}
    return null;
  }
  function collectManifestReferences(text, baseUrl) {
    const normalized = String(text || "").slice(0, MAX_BODY_BYTES)
      .replace(/\\\//g, "/").replace(/\\u002[fF]/g, "/").replace(/&amp;/gi, "&");
    const found = new Map();
    const add = raw => {
      const value = String(raw || "").trim().replace(/[\\"'<>),;]+$/g, "");
      if (!value) return;
      try {
        const resolved = new URL(value, baseUrl);
        if (!/^https?:$/.test(resolved.protocol)) return;
        const kind = manifestKind(resolved.href);
        if (kind) found.set(resolved.href, kind);
      } catch (_) {}
    };
    const urlPattern = /(?:https?:)?\/\/[^\s"'<>\\]+?\.(?:m3u8|mpd)(?:\?[^\s"'<>\\]*)?|(?:\.\.?\/|\/)?[^\s"'<>\\]*?\.(?:m3u8|mpd)(?:\?[^\s"'<>\\]*)?/gi;
    for (const match of normalized.matchAll(urlPattern)) add(match[0]);
    try {
      const json = JSON.parse(normalized);
      const preferred = /^(file|src|source|sources|hls|playlist|url|manifest|dash)$/i;
      const visit = (value, key = "", depth = 0) => {
        if (depth > 8 || found.size >= 12 || value == null) return;
        if (typeof value === "string") {
          if (preferred.test(key) || /\.(?:m3u8|mpd)(?:\?|$)/i.test(value)) add(value);
        } else if (Array.isArray(value)) value.slice(0, 32).forEach(item => visit(item, key, depth + 1));
        else if (typeof value === "object") Object.entries(value).slice(0, 64)
          .forEach(([childKey, child]) => visit(child, childKey, depth + 1));
      };
      visit(json);
    } catch (_) { /* HTML / plain text is handled by the bounded URL scan above. */ }
    return Array.from(found, ([url, kind]) => ({ url, kind })).slice(0, 12);
  }
  function collectSubtitleReferences(text, baseUrl) {
    const normalized = String(text || "").slice(0, MAX_BODY_BYTES)
      .replace(/\\\//g, "/").replace(/\\u002[fF]/g, "/").replace(/&amp;/gi, "&");
    const found = new Map();
    const add = (raw, language = "", label = "") => {
      try {
        const uri = new URL(String(raw || "").trim(), baseUrl);
        if (!/^https?:$/.test(uri.protocol) || !/\.(vtt|srt)$/i.test(uri.pathname)) return;
        found.set(uri.href, { url: uri.href, language: String(language || "").slice(0, 32),
          label: String(label || "").slice(0, 64) });
      } catch (_) {}
    };
    const subtitleUrlPattern = /(?:https?:)?\/\/[^\s"'<>\\]+?\.(?:vtt|srt)(?:\?[^\s"'<>\\]*)?|(?:\.\.?\/|\/)?[^\s"'<>\\]*?\.(?:vtt|srt)(?:\?[^\s"'<>\\]*)?/gi;
    for (const match of normalized.matchAll(subtitleUrlPattern)) add(match[0]);
    try {
      const visit = (value, depth = 0) => {
        if (depth > 8 || found.size >= 8 || !value || typeof value !== "object") return;
        if (Array.isArray(value)) { value.slice(0, 32).forEach(item => visit(item, depth + 1)); return; }
        const url = value.file || value.src || value.url;
        if (typeof url === "string") add(url, value.language || value.lang || value.srclang, value.label || value.name);
        Object.values(value).slice(0, 64).forEach(item => visit(item, depth + 1));
      };
      visit(JSON.parse(normalized));
    } catch (_) {}
    return Array.from(found.values()).slice(0, 8);
  }
  function recordHlsReferences(item, text, baseUrl) {
    const frame = item && frames.get(item.key);
    if (!frame) return;
    const references = collectHlsReferences(text, baseUrl);
    if (!frame.hlsReferences) frame.hlsReferences = new Map();
    for (const reference of references) {
      const key = resourceReferenceKey(reference.url);
      if (key) frame.hlsReferences.set(key, { role: reference.role, at: now(), manifestUrl: baseUrl });
    }
    while (frame.hlsReferences.size > MAX_HLS_REFERENCES_PER_FRAME)
      frame.hlsReferences.delete(frame.hlsReferences.keys().next().value);
    emitRequestDiagnostic(item, "HLS_REFERENCE_SUMMARY", { decision: "captured", reason: "bounded-read-only-playlist-parse",
      host: hostOf(baseUrl), referenceCount: references.length,
      extensionlessCount: references.filter(reference => suffixOf(reference.url) === "<no-extension>").length });
    for (const reference of references.slice(0, 20)) {
      const parsed = new URL(reference.url);
      const queryKeys = Array.from(new Set(Array.from(parsed.searchParams.keys()).slice(0, 12)
        .map(name => name.replace(/[^a-zA-Z0-9_.-]/g, "_").slice(0, 32)))).join(",") || "none";
      void routeFingerprint(frame, reference.url).then(route => emitRequestDiagnostic(item, "HLS_REFERENCE", {
        decision: "recorded", reason: "resolved-from-page-playlist", role: reference.role,
        scheme: parsed.protocol.slice(0, -1), host: parsed.host.toLowerCase().slice(0, 180),
        pathSuffix: suffixOf(reference.url), route, queryKeys
      }));
    }
  }
  function recordConfigSourceReferences(item, references) {
    const frame = item && frames.get(item.key);
    if (!frame || !references.length) return;
    if (!frame.configSourceReferences) frame.configSourceReferences = new Map();
    for (const reference of references) {
      const key = resourceReferenceKey(reference.url);
      if (key) frame.configSourceReferences.set(key, { field: reference.field, at: now() });
    }
    while (frame.configSourceReferences.size > MAX_CONFIG_SOURCE_REFERENCES_PER_FRAME)
      frame.configSourceReferences.delete(frame.configSourceReferences.keys().next().value);
    for (const reference of references.slice(0, 12)) {
      const parsed = new URL(reference.url);
      const queryKeys = Array.from(new Set(Array.from(parsed.searchParams.keys()).slice(0, 12)
        .map(name => name.replace(/[^a-zA-Z0-9_.-]/g, "_").slice(0, 32)))).join(",") || "none";
      void routeFingerprint(frame, reference.url).then(route => emitRequestDiagnostic(item, "CONFIG_SOURCE_REFERENCE", {
        decision: "observed", reason: "await-network-response-before-handoff", field: reference.field,
        scheme: parsed.protocol.slice(0, -1), host: parsed.host.toLowerCase().slice(0, 180),
        pathSuffix: suffixOf(reference.url), route, queryKeys
      }));
    }
  }
  async function reportJsonStructure(item, text, responseUrl) {
    const frame = item && frames.get(item.key);
    if (!frame || !item.diagnostic || !takeBudget(jsonShapeCounts, item.tabId, 10) ||
        !/^[\s\uFEFF]*[\[{]/.test(String(text || ""))) return;
    let root;
    try { root = JSON.parse(text); } catch (_) { return; }
    const interesting = /(?:file|src|source|stream|hls|playlist|manifest|dash|base|prefix|proxy|cdn|host|path|segment|token|auth)/i;
    const entries = [];
    const urls = [];
    let visited = 0;
    const walk = (value, path, depth) => {
      if (depth > 7 || visited++ >= 180 || entries.length >= 24 || value == null) return;
      if (typeof value === "string") {
        const key = path.split(".").pop() || "value";
        if (!interesting.test(key)) return;
        let shape = `string(len=${Math.min(value.length, 99999)})`;
        const urlLike = /^(?:https?:)?\/\//i.test(value.trim()) || /^(?:\/|\.\.?\/)/.test(value.trim()) ||
          /\.(?:m3u8|mpd)(?:[?#]|$)/i.test(value.trim());
        if (urlLike) try {
          const u = new URL(value, responseUrl);
          if (/^https?:$/.test(u.protocol)) {
            shape = `url(host=${u.host.toLowerCase()},depth=${Math.min(u.pathname.split("/").filter(Boolean).length, 32)},suffix=${suffixOf(u.href)},queryKeys=${Array.from(new Set(Array.from(u.searchParams.keys()).slice(0, 8))).join("+") || "none"})`;
            urls.push({ path: path.slice(0, 100), url: u.href });
          }
        } catch (_) {}
        entries.push(`${path.slice(0, 100)}:${shape}`);
      } else if (Array.isArray(value)) {
        if (interesting.test(path.split(".").pop() || "")) entries.push(`${path.slice(0, 100)}:array(len=${Math.min(value.length, 9999)})`);
        value.slice(0, 32).forEach((child, index) => walk(child, `${path}[${index}]`, depth + 1));
      } else if (typeof value === "object") {
        const keys = Object.keys(value).slice(0, 64);
        if (interesting.test(path.split(".").pop() || "")) entries.push(`${path.slice(0, 100)}:object(keys=${keys.length})`);
        for (const key of keys) walk(value[key], path ? `${path}.${key}` : key, depth + 1);
      }
    };
    walk(root, "", 0);
    if (!entries.length) return;
    emitRequestDiagnostic(item, "JSON_SHAPE", { decision: "summarized", reason: "bounded-json-structure-no-values",
      host: hostOf(responseUrl), pathSuffix: suffixOf(responseUrl), fields: entries.slice(0, 24).join("; ").slice(0, 1800),
      urlsFound: urls.length, visitedNodes: visited });
    for (const entry of urls.slice(0, 12)) {
      const route = await routeFingerprint(frame, entry.url);
      emitRequestDiagnostic(item, "JSON_URL_SHAPE", { decision: "observed", reason: "url-shape-only-no-value",
        field: entry.path, host: hostOf(entry.url), pathSuffix: suffixOf(entry.url), route });
    }
  }
  function inspectResponseBody(details, filter) {
    const key = frameKey(details.tabId, details.frameId);
    const inspection = bodyInspectionRequests.get(details.requestId);
    const chunks = [];
    let captured = 0;
    let finished = false;
    const finish = () => {
      if (finished) return;
      finished = true;
      bodyInspectionRequests.delete(details.requestId);
      activeBodyInspections.set(details.tabId, Math.max(0, (activeBodyInspections.get(details.tabId) || 1) - 1));
      if ((activeBodyInspections.get(details.tabId) || 0) === 0) activeBodyInspections.delete(details.tabId);
    };
    filter.ondata = event => {
      try {
        filter.write(event.data); // Preserve the response byte-for-byte for the page.
        if (captured < MAX_BODY_BYTES) {
          const take = Math.min(event.data.byteLength, MAX_BODY_BYTES - captured);
          chunks.push(new Uint8Array(event.data.slice(0, take)));
          captured += take;
        }
      } catch (_) {
        try { filter.disconnect(); } catch (_) {}
        finish();
        releaseDeferredCandidate(inspection, "body-inspection-error-existing-candidate-released");
      }
    };
    filter.onerror = () => {
      try { filter.disconnect(); } catch (_) {}
      finish();
      releaseDeferredCandidate(inspection, "body-inspection-error-existing-candidate-released");
    };
    filter.onstop = () => {
      try { filter.close(); } catch (_) { try { filter.disconnect(); } catch (_) {} }
      finish();
      if (!chunks.length) {
        const request = requests.get(details.requestId);
        if (request && request.key === key) emitRequestDiagnostic(request, "BODY_SNIFF_COMPLETE", {
          decision: "empty", reason: "response-body-had-no-readable-bytes", host: hostOf(details.url),
          pathSuffix: suffixOf(details.url), resourceType: String(details.type || "unknown").slice(0, 24),
          bodyBytesInspected: 0, bodyTruncated: false
        });
        releaseDeferredCandidate(inspection, "empty-body-existing-candidate-released");
        return;
      }
      const bytes = new Uint8Array(captured);
      let offset = 0;
      for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.length; }
      const text = new TextDecoder("utf-8", { fatal: false }).decode(bytes);
      const trimmed = text.replace(/^\uFEFF/, "").trimStart();
      const request = requests.get(details.requestId);
      const responseUrl = request && request.key === key ? request.url : details.url;
      const item = request && request.key === key ? { ...request, diagnostic: true } : {
        key, url: responseUrl, type: details.type, headers: [], redirects: 0,
        tabId: details.tabId, frameId: details.frameId,
        diagnostic: takeBudget(diagnosticRequestCounts, details.tabId, MAX_DIAGNOSTIC_REQUESTS_PER_TAB)
      };
      const bodyKind = trimmed.startsWith("#EXTM3U") ? "hls" :
        /^<\?xml[\s\S]{0,200}?<MPD[\s>]/i.test(trimmed.slice(0, 512)) || /^<MPD[\s>]/i.test(trimmed) ? "dash" : null;
      if (bodyKind) {
        if (bodyKind === "hls") recordHlsReferences(item, text, responseUrl);
        emitRequestDiagnostic(item, "BODY_CLASSIFY", { decision: bodyKind, reason: "response-body-is-manifest",
          rule: "manifest-signature", host: hostOf(responseUrl), pathSuffix: suffixOf(responseUrl),
          resourceType: String(details.type || "unknown").slice(0, 24), bodyBytesInspected: captured,
          bodyTruncated: captured >= MAX_BODY_BYTES });
        if (bodyKind === "hls" && inspection && inspection.waitingCandidate) {
          releaseDeferredCandidate(inspection, "playlist-body-analyzed");
        } else {
          queueBodyCandidate(item, responseUrl, bodyKind, "body");
        }
        return;
      }
      void reportJsonStructure(item, text, responseUrl);
      if (item.hlsJsSource === true && [200, 206].includes(Number(item.statusCode)) &&
          String(item.method || "GET").toUpperCase() === "GET") {
        if (inspection && inspection.waitingCandidate) releaseDeferredCandidate(inspection, "hlsjs-source-body-analyzed");
        else queueBodyCandidate(item, responseUrl, "hls", "hlsjs-source-confirmed");
      }
      const references = collectManifestReferences(text, responseUrl);
      const sourceReferences = collectConfigSourceReferences(text, responseUrl);
      emitRequestDiagnostic(item, "BODY_CLASSIFY", { decision: references.length ? "referenced-manifest" : "reject",
        reason: references.length ? "config-references-playlist" : (sourceReferences.length ? "config-source-awaiting-confirmation" : "no-manifest-signature-or-reference"),
        rule: references.length ? "bounded-json-html-url-scan" : (sourceReferences.length ? "bounded-json-source-field-scan" : "body-scan"), host: hostOf(responseUrl),
        pathSuffix: suffixOf(responseUrl), resourceType: String(details.type || "unknown").slice(0, 24),
        referenceCount: references.length, sourceReferenceCount: sourceReferences.length,
        bodyBytesInspected: captured, bodyTruncated: captured >= MAX_BODY_BYTES });
      recordConfigSourceReferences(item, sourceReferences);
      const subtitles = collectSubtitleReferences(text, responseUrl);
      for (const ref of references) queueBodyCandidate(item, ref.url, ref.kind, "referenced", subtitles);
      releaseDeferredCandidate(inspection, "response-body-analyzed-existing-candidate-released");
    };
  }
  function queueBodyCandidate(item, url, kind, via, subtitles = []) {
    if (!item || !item.key) return;
    const requestMethod = via === "referenced" ? "GET" : String(item.method || "GET").toUpperCase();
    const postBodySupported = ["base64", "form-urlencoded", "empty"].includes(item.requestBodyMode || "");
    if (requestMethod !== "GET" && !(requestMethod === "POST" && postBodySupported)) {
      emitRequestDiagnostic(item, "HANDOFF_INELIGIBLE", { decision: "not-eligible",
        reason: requestMethod === "POST" ? "post-body-not-captured-or-unsupported" : "request-method-not-supported", kind, method: requestMethod,
        host: hostOf(url), pathSuffix: suffixOf(url) });
      return;
    }
    const candidate = {
      at: now(), diagnostic: item.diagnostic, tabId: item.tabId, frameId: item.frameId,
      data: { url, kind, tabId: item.tabId, frameId: item.frameId,
        mimeType: kind === "hls" ? "application/vnd.apple.mpegurl" : "application/dash+xml",
        headers: safeHeaders(item.headers), hostHeaders: hostHeadersFor(item.key),
        redirectCount: item.redirects || 0, responseStatus: Number(item.statusCode) || 0,
        requestMethod, requestType: item.type || "unknown",
        requestBodyMode: via === "referenced" ? "none" : (item.requestBodyMode || "none"),
        requestBodyBase64: via === "referenced" ? "" : (item.requestBodyMode === "base64" ? item.requestBody || "" : ""),
        requestBodyText: via === "referenced" ? "" : (item.requestBodyMode === "form-urlencoded" ? item.requestBody || "" : ""),
        requestBodyBytes: via === "referenced" ? 0 : (Number(item.requestBodyBytes) || 0),
        ...item.responseContext,
        detectionVia: via, subtitlesJson: JSON.stringify(subtitles) }
    };
    emitRequestDiagnostic(candidate, "BODY_CANDIDATE", { decision: "candidate", reason: via === "body" ? "manifest-body" : "config-reference",
      kind, via, host: hostOf(url), pathSuffix: suffixOf(url) });
    const result = dispatchCandidate(item.key, candidate);
    if (!result.sent && ["frame-not-active", "frame-port-missing"].includes(result.reason)) {
      const list = recent.get(item.key) || [];
      list.push(candidate);
      while (list.length > MAX_RECENT_PER_FRAME) list.shift();
      recent.set(item.key, list);
      trim(recent, 24);
    }
  }

  let bodySniffAvailable = typeof browser.webRequest.filterResponseData === "function";
  function reportBodySniffSkip(details, reason, activeCount, inspectionCount) {
    if (!takeBudget(bodySniffSkipDiagnosticCounts, details.tabId, MAX_BODY_SNIFF_SKIP_DIAGNOSTICS_PER_TAB)) return;
    emitDiagnostic(details.tabId, details.frameId, "BODY_SNIFF_SKIPPED", {
      decision: "skipped", reason, host: hostOf(details.url), pathSuffix: suffixOf(details.url),
      resourceType: String(details.type || "unknown").slice(0, 24),
      activeInspections: activeCount, inspectionCount
    });
  }
  try {
    browser.webRequest.onBeforeRequest.addListener(details => {
      if (details.tabId < 0 || String(details.method || "GET").toUpperCase() !== "POST" ||
          !frames.has(frameKey(details.tabId, details.frameId))) return;
      const captured = capturePostBody(details);
      requestBodies.set(details.requestId, { at: now(), ...captured });
      trim(requestBodies, MAX_PENDING);
    }, { urls: ["http://*/*", "https://*/*"] }, ["requestBody"]);
  } catch (error) {
    console.warn("[JA_EXO_DIAG] request-body capture unavailable", String(error && error.name || "listener-registration-failed").slice(0, 64));
  }
  if (bodySniffAvailable) {
    try {
    browser.webRequest.onBeforeRequest.addListener(details => {
      const resourceType = String(details.type || "");
      if (details.tabId < 0 || !["xmlhttprequest", "other", "main_frame", "sub_frame"].includes(resourceType) ||
          (!frames.has(frameKey(details.tabId, details.frameId)) && !["main_frame", "sub_frame"].includes(resourceType))) return;
      const activeCount = activeBodyInspections.get(details.tabId) || 0;
      const inspectionCount = bodyInspectionCounts.get(details.tabId)?.count || 0;
      if (activeCount >= MAX_ACTIVE_BODY_INSPECTIONS_PER_TAB) {
        reportBodySniffSkip(details, "active-inspection-limit", activeCount, inspectionCount);
        return;
      }
      if (!takeBudget(bodyInspectionCounts, details.tabId, MAX_BODY_INSPECTIONS_PER_TAB)) {
        reportBodySniffSkip(details, "per-tab-inspection-budget-exhausted", activeCount, inspectionCount);
        return;
      }
      try {
        const filter = browser.webRequest.filterResponseData(details.requestId);
        activeBodyInspections.set(details.tabId, (activeBodyInspections.get(details.tabId) || 0) + 1);
        bodyInspectionRequests.set(details.requestId, {
          key: frameKey(details.tabId, details.frameId), at: now(), waitingCandidate: null, waitTimer: 0
        });
        const request = requests.get(details.requestId);
        if (request && request.key === frameKey(details.tabId, details.frameId))
          emitRequestDiagnostic(request, "BODY_SNIFF_STARTED", { decision: "inspect", reason: "bounded-response-body-inspection",
            host: hostOf(details.url), pathSuffix: suffixOf(details.url), resourceType: String(details.type || "unknown").slice(0, 24),
            activeInspections: (activeBodyInspections.get(details.tabId) || 0),
            inspectionCount: bodyInspectionCounts.get(details.tabId)?.count || 0 });
        inspectResponseBody(details, filter);
      } catch (error) {
        emitDiagnostic(details.tabId, details.frameId, "BODY_SNIFF", { decision: "unavailable",
          reason: String(error && error.name || "filter-creation-failed").slice(0, 64),
          resourceType: String(details.type || "unknown").slice(0, 24) });
      }
    }, { urls: ["http://*/*", "https://*/*"], types: ["xmlhttprequest", "other", "main_frame", "sub_frame"] }, ["blocking"]);
    } catch (error) {
      bodySniffAvailable = false;
      console.warn("[JA_EXO_DIAG] response-body inspection unavailable", String(error && error.name || "listener-registration-failed").slice(0, 64));
    }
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
    frames.set(key, { port, active: false, reportedActive: null, handoffActive: false, at: now(), tabId, frameId, senderUrl,
      hmacKeyPromise: null, hmacKeySetAt: 0, hmacKeyBase64: "", hmacComparisonActive: false, hmacExpiresAt: 0,
      hmacSuccessfulChildCount: 0, hmacStartedAt: 0, hmacClearTimer: 0, candidateOrigin: "", candidatePath: "",
      candidatePageLoadId: "", pageLoadId: "" });
    emitDiagnostic(tabId, frameId, "BODY_SNIFF", { decision: bodySniffAvailable ? "available" : "unavailable",
      reason: bodySniffAvailable ? "response-filter-listener-registered" : "filter-response-data-or-permission-missing" });
    if (takeBudget(diagnosticFrameCounts, tabId, MAX_FRAME_DIAGNOSTICS_PER_TAB))
      emitDiagnostic(tabId, frameId, "FRAME", { decision: "connected", reason: "content-script-port-open",
        origin: originOf(senderUrl), active: false });
    port.onMessage.addListener(message => {
      const frame = frames.get(key);
      if (!frame || frame.port !== port) return;
      if (message?.type === "HANDOFF_HMAC_KEY") {
        try {
          const keyBase64 = String(message.keyBase64 || "");
          const raw = Uint8Array.from(atob(keyBase64), ch => ch.charCodeAt(0));
          if (raw.byteLength !== 32 || !globalThis.crypto?.subtle) throw new Error("invalid-key");
          if (keyBase64 !== frame.hmacKeyBase64) {
            if (frame.hmacClearTimer) clearTimeout(frame.hmacClearTimer);
            frame.hmacKeyPromise = crypto.subtle.importKey("raw", raw, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
            frame.hmacKeyBase64 = keyBase64;
            frame.hmacStartedAt = 0;
            frame.hmacSuccessfulChildCount = 0;
          }
          frame.hmacKeySetAt = now();
          frame.hmacComparisonActive = message.hmacComparisonActive === true;
          if (!frame.hmacComparisonActive) {
            if (frame.hmacClearTimer) clearTimeout(frame.hmacClearTimer);
            frame.hmacClearTimer = 0;
            frame.hmacExpiresAt = 0;
            frame.hmacStartedAt = 0;
            frame.hmacSuccessfulChildCount = 0;
          } else if (frame.hmacStartedAt) {
            const remainingMs = Math.max(0, frame.hmacExpiresAt - now());
            if (!remainingMs) completeHmacComparison(tabId, frameId, frame, "three-minute-window-expired");
          }
          emitDiagnostic(tabId, frameId, "HMAC_CONTEXT", { decision: "ready", reason: "ephemeral-key-installed" });
        } catch (_) {
          frame.hmacKeyPromise = null;
          frame.hmacKeySetAt = 0;
          frame.hmacComparisonActive = false;
          frame.hmacExpiresAt = 0;
          emitDiagnostic(tabId, frameId, "HMAC_CONTEXT", { decision: "unavailable", reason: "invalid-or-unsupported-key" });
        }
        return;
      }
      if (message?.type === "CLEAR_HANDOFF_HMAC_KEY") {
        frame.hmacKeyPromise = null;
        frame.hmacKeySetAt = 0;
        frame.hmacComparisonActive = false;
        frame.hmacExpiresAt = 0;
        frame.hmacKeyBase64 = "";
        frame.hmacSuccessfulChildCount = 0;
        frame.hmacStartedAt = 0;
        if (frame.hmacClearTimer) clearTimeout(frame.hmacClearTimer);
        frame.hmacClearTimer = 0;
        emitDiagnostic(tabId, frameId, "HMAC_CONTEXT", { decision: "cleared", reason: "comparison-window-ended" });
        return;
      }
      if (message?.type === "MEDIA_ELEMENT_SOURCE") {
        const sourceUrl = String(message.url || "").slice(0, 8192);
        const parsed = canonicalRequestUrl(sourceUrl);
        if (typeof message.pageLoadId === "string" && message.pageLoadId.length <= 48) frame.pageLoadId = message.pageLoadId;
        if (!parsed || !rememberMediaElementSource(key, parsed)) {
          emitDiagnostic(tabId, frameId, "MEDIA_SOURCE_HINT", { decision: "rejected", reason: "invalid-or-non-http-source" });
          return;
        }
        emitDiagnostic(tabId, frameId, "MEDIA_SOURCE_HINT", { decision: "observed", reason: "video-current-src",
          scheme: new URL(parsed).protocol.slice(0, -1), host: hostOf(parsed), pathSuffix: suffixOf(parsed), via: "video-element" });
        return;
      }
      if (message?.type === "PAGE_NETWORK_HINT") {
        const rawUrl = String(message.url || "").slice(0, 8192);
        if (typeof message.pageLoadId === "string" && message.pageLoadId.length <= 48) frame.pageLoadId = message.pageLoadId;
        const parsed = canonicalRequestUrl(rawUrl);
        if (!parsed || !rememberPageNetworkHint(key, parsed, message.kind, message.method)) return;
        const u = new URL(parsed);
        void routeFingerprint(frame, parsed).then(route => emitDiagnostic(tabId, frameId, "PAGE_REQUEST_ROUTE", {
          decision: "observed", reason: "page-fetch-or-xhr-request", kind: String(message.kind || "unknown").slice(0, 16),
          method: String(message.method || "GET").slice(0, 8), scheme: u.protocol.slice(0, -1), host: u.host.toLowerCase().slice(0, 180),
          pathSuffix: suffixOf(parsed), pathDepth: Math.min(u.pathname.split("/").filter(Boolean).length, 32), route,
          queryKeys: Array.from(new Set(Array.from(u.searchParams.keys()).slice(0, 12))).join(",") || "none"
        }));
        return;
      }
      if (message?.type === "HLSJS_LOAD_SOURCE") {
        const sourceUrl = String(message.url || "").slice(0, 8192);
        const parsed = canonicalRequestUrl(sourceUrl);
        if (typeof message.pageLoadId === "string" && message.pageLoadId.length <= 48) frame.pageLoadId = message.pageLoadId;
        if (!parsed || !rememberHlsSource(key, parsed)) {
          emitDiagnostic(tabId, frameId, "HLSJS_SOURCE", { decision: "rejected", reason: "invalid-or-non-http-source",
            via: "hls-loadSource" });
          return;
        }
        const parsedUrl = new URL(parsed);
        const queryKeys = Array.from(new Set(Array.from(parsedUrl.searchParams.keys()).slice(0, 12)
          .map(name => name.replace(/[^a-zA-Z0-9_.-]/g, "_").slice(0, 32)))).join(",") || "none";
        void routeFingerprint(frame, parsed).then(route => emitDiagnostic(tabId, frameId, "HLSJS_SOURCE", {
          decision: "observed", reason: "awaiting-matching-gecko-request", kind: "hls",
          scheme: parsedUrl.protocol.slice(0, -1), host: parsedUrl.host.toLowerCase().slice(0, 180),
          pathSuffix: suffixOf(parsed), route, queryKeys, via: "hls-loadSource"
        }));
        return;
      }
      if (message?.type === "HANDOFF_STATE") {
        frame.handoffActive = message.active === true;
        frame.active = !frame.handoffActive;
        frame.at = now();
        if (frame.handoffActive) recent.delete(key);
        else lastCandidate.delete(key);
        return;
      }
      if (!message || message.type !== "FRAME_STATE") return;
      if (typeof message.pageLoadId === "string" && message.pageLoadId.length <= 48) frame.pageLoadId = message.pageLoadId;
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
      hlsSources.delete(key);
      mediaElementSources.delete(key);
      pageNetworkHints.delete(key);
      observedHlsChildren.delete(key);
      recent.delete(key);
      for (const entry of pendingHandoffCandidates.get(key) || []) if (entry.timer) clearTimeout(entry.timer);
      pendingHandoffCandidates.delete(key);
    });
  });

  browser.webRequest.onSendHeaders.addListener(details => {
    expire();
    const key = frameKey(details.tabId, details.frameId);
    const frame = frames.get(key);
    const pathHint = (() => {
      try { return /\.(m3u8|mpd|mp4|m4v|webm|mov|mp3|m4a|aac|ogg|opus)$/i.test(new URL(details.url).pathname); }
      catch (_) { return false; }
    })();
    const frameDocument = details.type === "main_frame" || details.type === "sub_frame";
    if (!pathHint && !likelyMediaRequest(details, frame) && !frameDocument) return;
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
    const requestBody = requestBodies.get(details.requestId);
    requestBodies.delete(details.requestId);
    const requestHeaders = safeHeaders(details.requestHeaders);
    let bodyMode = requestBody && requestBody.mode || "none";
    if (bodyMode === "form-urlencoded") {
      const contentType = requestHeaders.find(header => header.name.toLowerCase() === "content-type")?.value || "";
      if (!/^application\/x-www-form-urlencoded(?:\s*;|$)/i.test(contentType)) bodyMode = "unsupported";
    }
    const previous = requests.get(details.requestId);
    const entry = {
      at: now(), key, url: details.url, type: details.type, method: String(details.method || "GET").toUpperCase(),
      headers: requestHeaders, requestBodyMode: bodyMode,
      traceRequestId: String(details.requestId || "na").slice(0, 80),
      requestBody: requestBody && requestBody.body || "", requestBodyBytes: requestBody && requestBody.bytes || 0,
      requestedUrl: previous && previous.key === key ? previous.requestedUrl || previous.url : details.url,
      redirects: 0, hlsJsSource: consumeHlsSource(key, details.url),
      reportedMediaElementSource: isReportedMediaElementSource(key, details.url) ||
        !!(previous && previous.key === key && previous.reportedMediaElementSource),
      pageNetworkHint: pageNetworkHintFor(key, details.url),
      tabId: details.tabId, frameId: details.frameId, diagnostic
    };
    if (diagnostic) emitDiagnostic(details.tabId, details.frameId, "REQ_SEEN", {
      decision: frame ? "observed" : "no-frame-port", reason: frame ? (pathHint ? "media-url-extension" :
        (hlsReferenceFor(frame, details.url) ? "referenced-by-observed-hls-playlist" :
          (configSourceFor(frame, details.url) ? "referenced-by-player-source-config" : "media-like-request-type"))) : "frame-not-connected",
      host: hostOf(details.url), pathSuffix: suffixOf(details.url), resourceType: String(details.type || "unknown").slice(0, 24),
      status: "pending", contentType: "unknown", fromCache: "unknown",
      pageHookMatch: entry.pageNetworkHint ? "true" : "false", pageHookKind: entry.pageNetworkHint?.kind || "none"
    });
    const hlsChildReference = hlsReferenceFor(frame, details.url);
    if (hlsChildReference) {
      const observed = observedHlsChildren.get(key) || [];
      observed.push({ url: details.url, reference: hlsChildReference, at: now() });
      while (observed.length > 64) observed.shift();
      observedHlsChildren.set(key, observed);
    }
    if (diagnostic && hlsChildReference) {
      void routeFingerprint(frame, details.url).then(route => emitDiagnostic(details.tabId, details.frameId, "HLS_CHILD_REQUEST_MATCH", {
        decision: "confirmed", reason: "gecko-request-matches-listed-playlist-child", role: hlsChildReference.role,
        host: hostOf(details.url), pathSuffix: suffixOf(details.url), route,
        pageHookMatch: entry.pageNetworkHint ? "true" : "false", pageHookKind: entry.pageNetworkHint?.kind || "none"
      }));
    }
    confirmPendingCandidateForChild(key, details.url);
    if (details.tabId < 0 || (!frame && !frameDocument)) return;
    if (previous && previous.key === key) {
      entry.redirects = previous.redirects || 0;
      entry.hlsJsSource = entry.hlsJsSource || previous.hlsJsSource === true;
      entry.reportedMediaElementSource = entry.reportedMediaElementSource ||
        previous.reportedMediaElementSource === true || isReportedMediaElementSource(key, previous.url);
      // Preserve POST context across redirects that keep POST semantics (307/308).
      if (entry.method === "POST" && previous.method === "POST" && entry.requestBodyMode === "none") {
        entry.requestBodyMode = previous.requestBodyMode;
        entry.requestBody = previous.requestBody;
        entry.requestBodyBytes = previous.requestBodyBytes;
      }
    }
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
      if (likelyMediaRequest(details, frames.get(frameKey(details.tabId, details.frameId))) &&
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
    item.statusCode = status;
    item.responseContext = responseContext(details.responseHeaders);
    emitRequestDiagnostic(item, "REQ_RESPONSE", { decision: "received", reason: status >= 300 && status < 400 ? "redirect-response" : "final-response",
      host: hostOf(details.url), pathSuffix: suffixOf(details.url), resourceType: String(item.type || "unknown").slice(0, 24),
      status, contentType: String(contentType).split(";")[0].slice(0, 80),
      fromCache: typeof details.fromCache === "boolean" ? String(details.fromCache) : "unknown" });
    // Keep the request paired across the redirect response; the final URL and
    // its own request headers are needed by an external native player.
    if (status >= 300 && status < 400) return;
    const frame = frames.get(item.key);
    const manifestReference = hlsReferenceFor(frame, details.url);
    const manifestReferencedRequest = !!manifestReference &&
      ["xmlhttprequest", "media", "other"].includes(String(item.type || ""));
    if (status >= 400) void emitFailedCandidateGeckoRequest(item, details.url, status, contentType, details.fromCache);
    if ((status === 0 || status === 200 || status === 206) &&
        (mediaResource(details.url, contentType, item.type) || manifestReferencedRequest)) {
      mediaHost(item.key, details.url, item.headers);
      if (status === 200 || status === 206) void emitSuccessfulGeckoProfile(item, details.url, status,
        manifestReferencedRequest ? "observed-hls-playlist-reference-request" : "successful-page-media-request",
        contentType, details.fromCache);
    }
    const reportedPlayerSource = item.reportedMediaElementSource === true || !!configSourceFor(frame, details.url) ||
      isReportedMediaElementSource(item.key, details.url) || isReportedMediaElementSource(item.key, item.requestedUrl);
    let classification = classify(details.url, contentType, item.type, item.headers,
      reportedPlayerSource && [200, 206].includes(status));
    if (!classification.kind && item.hlsJsSource === true) {
      if ([200, 206].includes(status) && String(item.method || "GET").toUpperCase() === "GET") {
        classification = { kind: "hls", rule: "hlsjs-loadSource-matched-request", reason: "hlsjs-source-request-confirmed" };
      } else {
        emitRequestDiagnostic(item, "HANDOFF_INELIGIBLE", { decision: "not-eligible",
          reason: "hlsjs-source-response-not-successful-get", kind: "hls", method: item.method,
          host: hostOf(details.url), pathSuffix: suffixOf(details.url), status });
      }
    }
    emitRequestDiagnostic(item, "CLASSIFY", { decision: classification.kind || "reject", kind: classification.kind || "none",
      reason: classification.reason, rule: classification.rule, host: hostOf(details.url), pathSuffix: suffixOf(details.url),
      status, contentType: String(contentType).split(";")[0].slice(0, 80),
      fromCache: typeof details.fromCache === "boolean" ? String(details.fromCache) : "unknown",
      via: item.hlsJsSource === true ? "hls-loadSource" : "webRequest" });
    if (!classification.kind) return;
    if (classification.rule === "observed-player-source-request") {
      emitRequestDiagnostic(item, "MEDIA_SOURCE_MATCH", { decision: "accepted", reason: classification.reason,
        rule: classification.rule, via: item.reportedMediaElementSource || isReportedMediaElementSource(item.key, details.url)
          ? "video-current-src" : "player-config-source",
        host: hostOf(details.url), pathSuffix: suffixOf(details.url), status,
        resourceType: String(item.type || "unknown").slice(0, 24) });
    }
    const requestMethod = String(item.method || "GET").toUpperCase();
    const postBodySupported = ["base64", "form-urlencoded", "empty"].includes(item.requestBodyMode || "");
    if (requestMethod !== "GET" && !(requestMethod === "POST" && postBodySupported)) {
      emitRequestDiagnostic(item, "HANDOFF_INELIGIBLE", { decision: "not-eligible",
        reason: requestMethod === "POST" ? "post-body-not-captured-or-unsupported" : "request-method-not-supported", kind: classification.kind, method: requestMethod,
        host: hostOf(details.url), pathSuffix: suffixOf(details.url) });
      return;
    }
    const data = {
      url: details.url,
      kind: classification.kind,
      tabId: details.tabId,
      frameId: details.frameId,
      mimeType: classification.kind === "hls" && item.hlsJsSource === true
        ? "application/vnd.apple.mpegurl" : contentType.split(";")[0].trim(),
      headers: item.headers,
      hostHeaders: hostHeadersFor(item.key),
      redirectCount: item.redirects || 0,
      requestMethod: item.method || "GET",
      requestType: item.type || "unknown",
      requestBodyMode: item.requestBodyMode || "none",
      requestBodyBase64: item.requestBodyMode === "base64" ? item.requestBody || "" : "",
      requestBodyText: item.requestBodyMode === "form-urlencoded" ? item.requestBody || "" : "",
      requestBodyBytes: Number(item.requestBodyBytes) || 0,
      detectionVia: item.hlsJsSource === true ? "hlsjs-loadSource" : "webRequest",
      ...item.responseContext,
      responseStatus: status
    };
    const queued = { at: now(), data, diagnostic: item.diagnostic, tabId: item.tabId, frameId: item.frameId };
    const inspection = bodyInspectionRequests.get(details.requestId);
    if (classification.kind === "hls" && inspection) {
      inspection.waitingCandidate = queued;
      inspection.waitTimer = setTimeout(() => {
        if (!inspection.waitingCandidate) return;
        const waiting = inspection.waitingCandidate;
        inspection.waitingCandidate = null;
        inspection.waitTimer = 0;
        emitRequestDiagnostic(waiting, "CANDIDATE_BODY_WAIT", { decision: "stay-on-gecko", outcome: "unconfirmed",
          reason: "playlist-body-not-analyzed-within-4500ms", kind: "hls", hold_ms: 4500 });
      }, 4500);
      emitRequestDiagnostic(queued, "CANDIDATE_BODY_WAIT", { decision: "deferred", reason: "awaiting-playlist-body-child-analysis",
        kind: "hls", host: hostOf(details.url), pathSuffix: suffixOf(details.url) });
      return;
    }
    const result = dispatchCandidate(item.key, queued);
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
