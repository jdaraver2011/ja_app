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
  // Keep a separate cap for child-route diagnostics so noisy page traffic cannot
  // consume the records needed to compare Gecko routes with Exo responses.
  const MAX_HLS_ROUTE_DIAGNOSTICS_PER_TAB = 48;
  // Inspection allowance resets on each new frame document; concurrent
  // response buffering remains globally limited per tab below.
  const MAX_BODY_INSPECTIONS_PER_FRAME = 240;
  const MAX_ACTIVE_BODY_INSPECTIONS_PER_TAB = 12;
  // Keep ordinary page traffic from occupying the slots needed by manifests
  // and player configuration. Priority requests may use all 12 slots.
  const MAX_ACTIVE_NON_HLS_BODY_INSPECTIONS_PER_TAB = 4;
  // Disguised or extensionless media requests are inspected only a small
  // number of times per active player frame, while sharing the existing
  // per-tab concurrency and byte ceilings.
  const MAX_OPAQUE_MEDIA_BODY_INSPECTIONS_PER_FRAME = 16;
  const MAX_ACTIVE_OPAQUE_MEDIA_INSPECTIONS_PER_TAB = 4;
  const MAX_BODY_SNIFF_SKIP_DIAGNOSTICS_PER_TAB = 12;
  const MAX_BODY_BYTES = 256 * 1024;
  const MIN_PROGRESSIVE_MP4_BYTES = 64 * 1024;
  const MAX_FRAME_DIAGNOSTICS_PER_TAB = 12;
  const MAX_SUCCESS_PROFILES_PER_TAB = 24;
  const MAX_EXO_WIRE_REQUESTS_PER_TAB = 24;
  // Short-lived, redacted network tracing for active playback pages. This is
  // independent of candidate inspection so generic/extensionless child routes
  // remain visible without increasing body buffering or changing requests.
  const MAX_RAW_NETWORK_EVENTS_PER_TAB = 180;
  const MAX_RAW_NETWORK_EVENTS_UNATTRIBUTED = 48;
  const MAX_RAW_NETWORK_PENDING = 512;
  const MAX_VIDSRC_ENDPOINT_DIAGNOSTICS_PER_FRAME = 12;
  const VIDSRC_HOOK_ASSOCIATION_MS = 30000;
  const MAX_HLS_REFERENCES_PER_FRAME = 96;
  const MAX_CONFIG_SOURCE_REFERENCES_PER_FRAME = 24;
  const DIAGNOSTIC_WINDOW_MS = 180000;
  const RAW_TRACE_CAPTURE_MS = 180000;
  const requests = new Map();
  const requestBodies = new Map();
  const frames = new Map();
  const hlsSources = new Map();
  const mediaElementSources = new Map();
  const recent = new Map();
  const lastCandidate = new Map();
  const mediaHosts = new Map();
  const diagnosticRequestCounts = new Map();
  const hlsRouteDiagnosticCounts = new Map();
  const exoWireRequestCounts = new Map();
  const rawNetworkEventCounts = new Map();
  const rawNetworkRequests = new Map();
  // Explicit short-lived capture windows begin when a candidate is handed to
  // native playback. This keeps child traffic observable even if lifecycle
  // timestamps expire or the request comes from a different frame in the tab.
  const rawTraceCapturesByTab = new Map();
  const daddyTraceRequests = new Map();
  const executorRequests = new Map();
  const successfulProfileCounts = new Map();
  const diagnosticFrameCounts = new Map();
  const bodyInspectionCounts = new Map();
  const activeBodyInspections = new Map();
  const activePriorityBodyInspections = new Map();
  const activeOpaqueMediaInspections = new Map();
  const opaqueMediaInspectionCounts = new Map();
  const bodySniffSkipDiagnosticCounts = new Map();
  const vidsrcEndpointDiagnosticCounts = new Map();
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
  function updateFramePageLoadId(frame, rawPageLoadId) {
    if (!frame || typeof rawPageLoadId !== "string" || rawPageLoadId.length > 48) return;
    if (frame.pageLoadId && frame.pageLoadId !== rawPageLoadId) {
      frame.hlsReferences?.clear();
      frame.configSourceReferences?.clear();
      frame.verifiedMediaEvidence?.clear();
    }
    frame.pageLoadId = rawPageLoadId;
  }
  function hostOf(url) {
    try { return new URL(url).host.toLowerCase().slice(0, 180); } catch (_) { return "unknown"; }
  }
  function originOf(url) {
    try { return new URL(url).origin.toLowerCase().slice(0, 200); } catch (_) { return "unknown"; }
  }
  function vidsrcEndpointAssociated(frame, url, resourceType) {
    if (!frame || frame.vidsrcEndpointDiagnostics !== true ||
        String(frame.providerId || "").toLowerCase() !== "vidsrc" || !frame.hlsHookAt ||
        now() - frame.hlsHookAt > VIDSRC_HOOK_ASSOCIATION_MS ||
        !["xmlhttprequest", "media", "other"].includes(String(resourceType || ""))) return false;
    return !!frame.hlsHookHost && hostOf(url) === frame.hlsHookHost &&
      (!frame.hlsHookPageLoadId || !frame.pageLoadId || frame.hlsHookPageLoadId === frame.pageLoadId);
  }
  function vidsrcAcaoStatus(requestHeaders, responseHeaders) {
    const requestOrigin = (requestHeaders || []).find(header => String(header.name || "").toLowerCase() === "origin")?.value || "";
    const acao = (responseHeaders || []).find(header => String(header.name || "").toLowerCase() === "access-control-allow-origin")?.value?.trim() || "";
    if (!requestOrigin) return "request-origin-unknown";
    if (!acao) return "missing";
    if (acao === "*") return "wildcard";
    return acao.replace(/\/$/, "").toLowerCase() === String(requestOrigin).replace(/\/$/, "").toLowerCase()
      ? "origin-match" : "origin-mismatch";
  }
  function emitVidSrcEndpointDiagnostic(details, item, frame, status, responseHeaders, reason) {
    if (!vidsrcEndpointAssociated(frame, details.url, details.type || (item && item.type))) return;
    const acaoStatus = vidsrcAcaoStatus(item && item.headers, responseHeaders);
    const failedStatus = status >= 400;
    const corsFailure = status >= 200 && status < 400 && ["missing", "origin-mismatch"].includes(acaoStatus);
    if (!failedStatus && !corsFailure && reason !== "network-error") return;
    const key = frameKey(details.tabId, details.frameId);
    if (!takeBudget(vidsrcEndpointDiagnosticCounts, key, MAX_VIDSRC_ENDPOINT_DIAGNOSTICS_PER_FRAME)) return;
    const headers = responseHeaders || [];
    const responseBytes = responseTotalBytes(headers, status);
    void routeFingerprint(frame, details.url).then(route => emitDiagnostic(details.tabId, details.frameId, "VIDSRC_ENDPOINT", {
      decision: reason === "network-error" ? "network-error" : failedStatus ? "http-failure" : "cors-failure",
      reason: reason || (failedStatus ? "vidsrc-hls-endpoint-http-error" : "vidsrc-hls-endpoint-cors-response"),
      provider: "vidsrc", route, host: hostOf(details.url), pathSuffix: suffixOf(details.url),
      resourceType: String(details.type || (item && item.type) || "unknown").slice(0, 24),
      status: Number(status) || 0, acaoStatus,
      cfRayPresent: String(headers.some(header => String(header.name || "").toLowerCase() === "cf-ray")),
      retryAfterPresent: String(headers.some(header => String(header.name || "").toLowerCase() === "retry-after")),
      contentType: String((headers.find(header => String(header.name || "").toLowerCase() === "content-type") || {}).value || "")
        .split(";")[0].slice(0, 80),
      responseBytesTotal: responseBytes == null ? "unknown" : responseBytes,
      fromCache: typeof details.fromCache === "boolean" ? String(details.fromCache) : "unknown",
      redirects: String(item && item.redirects || 0),
      requestId: String(details.requestId || "na").slice(0, 80)
    }));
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
    const attributedFrame = frames.get(frameKey(message.tabId, message.frameId)) ||
      Array.from(frames.values()).find(candidate => candidate.tabId === message.tabId);
    const frame = attributedFrame || (message.tabId < 0
      ? Array.from(frames.values()).find(candidate => rawPlaybackFrame(candidate)) : null);
    const unattributed = String(message.attribution || "").startsWith("unattributed_frame") ||
      message.attribution === "ambiguous-active-frames";
    if (frame && frame.pageLoadId && !message.pageLoadId && !unattributed) message.pageLoadId = frame.pageLoadId;
    if (frame && frame.port) {
      try { frame.port.postMessage(message); return true; }
      catch (_) { /* Log a bounded, URL-free fallback below. */ }
    }
    // The transient path is only for native hashing. Never send it to the console.
    delete message.encodedRoutePath;
    try { console.info("[JA_EXO_DIAG]", JSON.stringify(message)); } catch (_) {}
    return false;
  }
  function emitRequestDiagnostic(item, stage, fields = {}, url = item && item.url) {
    if (!item || !item.diagnostic) return;
    const frame = frames.get(item.key);
    void routeFingerprint(frame, String(url || "")).then(route => emitDiagnostic(item.tabId, item.frameId, stage, {
      requestId: String(item.traceRequestId || "na").slice(0, 80), route,
      captureSide: "gecko-page", fingerprintType: "ephemeral-hmac-canonical-path", ...fields
    }));
  }
  function emitHlsRouteDiagnostic(item, stage, fields = {}, url = item && item.url) {
    if (!item || !item.hlsRouteDiagnostic) return;
    const frame = frames.get(item.key);
    void routeFingerprint(frame, String(url || "")).then(route => emitDiagnostic(item.tabId, item.frameId, stage, {
      requestId: String(item.traceRequestId || "na").slice(0, 80), route,
      captureSide: "gecko-page", fingerprintType: "ephemeral-hmac-canonical-path",
      role: String(item.hlsReferenceRole || "unknown").slice(0, 24),
      resourceType: String(item.type || "unknown").slice(0, 24),
      method: String(item.method || "GET").toUpperCase().slice(0, 8),
      ...fields
    }));
  }
  async function requestCredentialContext(frame, headers) {
    const values = requestHeaderValues(headers);
    const cookie = (values.get("cookie") || []).join("\n");
    const authorization = (values.get("authorization") || []).join("\n");
    return {
      cookiePresent: String(!!cookie),
      authorizationPresent: String(!!authorization),
      cookieTag: cookie ? await hmacTag(frame, cookie) : "missing",
      authorizationTag: authorization ? await hmacTag(frame, authorization) : "missing"
    };
  }
  function trim(map, max) {
    while (map.size > max) map.delete(map.keys().next().value);
  }
  function expire() {
    const cutoff = now() - TTL_MS;
    for (const [id, item] of requests) if (item.at < cutoff) requests.delete(id);
    for (const [id, item] of executorRequests) if (item.at < cutoff) executorRequests.delete(id);
    for (const [id, item] of rawNetworkRequests) if (item.at < cutoff) rawNetworkRequests.delete(id);
    for (const [tabId, item] of rawTraceCapturesByTab)
      if (!item || item.until < now()) rawTraceCapturesByTab.delete(tabId);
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
    const at = now();
    let index = list.findIndex(item => item.url === url && at - item.at <= TTL_MS);
    let match = "exact";
    if (index < 0) {
      // Player libraries may add or refresh signed query values between
      // loadSource() and the matching request. Correlate only when scheme,
      // host, and path match; never promote a different route.
      let routeKey = "";
      try {
        const parsed = new URL(url);
        routeKey = `${parsed.origin.toLowerCase()}${parsed.pathname}`;
      } catch (_) {}
      if (routeKey) {
        index = list.findIndex(item => {
          if (at - item.at > TTL_MS) return false;
          try {
            const parsed = new URL(item.url);
            return `${parsed.origin.toLowerCase()}${parsed.pathname}` === routeKey;
          } catch (_) { return false; }
        });
        match = "same-origin-path-query-variant";
      }
    }
    if (index < 0) return false;
    list.splice(index, 1);
    if (list.length) hlsSources.set(key, list); else hlsSources.delete(key);
    return match;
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
  function requestHeaderValues(headers) {
    const values = new Map();
    for (const header of headers || []) {
      const name = String(header.name || "").trim().toLowerCase();
      const value = String(header.value || "");
      if (!name || !value) continue;
      const existing = values.get(name) || [];
      if (existing.length < 4) existing.push(value);
      values.set(name, existing);
    }
    return values;
  }
  async function emitExecutorWireRequest(details, key, frame, entry) {
    try {
      const headers = details.requestHeaders || [];
      const values = requestHeaderValues(headers);
      const frameState = frames.get(key) || frame ||
        Array.from(frames.values()).find(candidate => candidate.tabId === details.tabId);
      const get = name => (values.get(name.toLowerCase()) || []).join("\n");
      const originValue = get("origin");
      const refererValue = get("referer");
      const sensitiveNames = ["origin", "referer", "user-agent", "cookie", "authorization"];
      const headerTags = (await Promise.all(sensitiveNames.map(async name => {
        const value = get(name);
        return value ? `${name}:${await hmacTag(frameState, value)}` : `${name}:missing`;
      }))).join(",");
      const headerNames = Array.from(new Set(headers.map(header =>
        String(header.name || "").trim().toLowerCase().replace(/[^a-z0-9_.-]/g, "_").slice(0, 32)).filter(Boolean))).sort();
      const parsed = new URL(details.url);
      const route = frameState ? await routeFingerprint(frameState, details.url) : "unavailable";
      emitDiagnostic(details.tabId, details.frameId, "EXO_WIRE_REQUEST", {
        decision: "observed", reason: "x-ja-handoff-on-send-headers",
        captureSide: "gecko-executor", attribution: "known-handoff-marker",
        fingerprintType: "ephemeral-hmac-canonical-path",
        requestId: String(details.requestId || "na").slice(0, 80),
        scheme: parsed.protocol.replace(":", "").toLowerCase(), host: parsed.host.toLowerCase().slice(0, 180),
        route, pathSuffix: suffixOf(details.url), resourceType: String(details.type || "unknown").slice(0, 24),
        method: String(details.method || "GET").toUpperCase().slice(0, 8), status: "pending",
        redirects: String(entry.redirects || 0), wireHeaderNames: headerNames.join(",").slice(0, 360),
        headerPresence: ["cookie", "origin", "referer", "user-agent"]
          .map(name => name + ":" + values.has(name)).join(","),
        wireOrigin: originValue === "null" ? "null" : originValue ? originOf(originValue) : "missing",
        wireRefererOrigin: refererValue ? originOf(refererValue) : "missing",
        wireSecFetchSite: get("sec-fetch-site").slice(0, 24) || "missing",
        wireSecFetchMode: get("sec-fetch-mode").slice(0, 24) || "missing",
        wireSecFetchDest: get("sec-fetch-dest").slice(0, 24) || "missing",
        headerTags
      });
    } catch (_) { /* Wire diagnostics must never affect playback requests. */ }
  }
  async function emitExecutorWireResponse(details, entry) {
    try {
      const responseHeaders = details.responseHeaders || [];
      const contentType = responseHeaders.find(header => String(header.name || "").toLowerCase() === "content-type")?.value || "";
      const status = Number(details.statusCode) || 0;
      const frame = frames.get(entry.key);
      const [route, requestedRoute] = await Promise.all([
        routeFingerprint(frame, details.url), routeFingerprint(frame, entry.requestedUrl)
      ]);
      emitDiagnostic(details.tabId, details.frameId, "EXO_WIRE_RESPONSE", {
        decision: status >= 300 && status < 400 ? "redirect-response" : "received",
        reason: status >= 300 && status < 400 ? "executor-response-redirect" : "executor-final-response",
        captureSide: "gecko-executor", attribution: "known-handoff-marker",
        fingerprintType: "ephemeral-hmac-canonical-path",
        requestId: String(details.requestId || "na").slice(0, 80),
        host: hostOf(details.url), scheme: (() => { try { return new URL(details.url).protocol.replace(":", ""); } catch (_) { return "unknown"; } })(),
        route, requestedRoute, pathSuffix: suffixOf(details.url),
        resourceType: String(details.type || "unknown").slice(0, 24),
        method: String(details.method || "GET").toUpperCase().slice(0, 8), status,
        contentType: String(contentType).split(";")[0].slice(0, 80),
        fromCache: typeof details.fromCache === "boolean" ? String(details.fromCache) : "unknown",
        redirects: String(entry.redirects || 0), redirectHost: entry.redirectHost || "none"
      });
    } catch (_) { /* Wire diagnostics must never affect playback requests. */ }
  }
  function canonicalRoutePath(path) {
    let result = "";
    const hex = byte => byte.toString(16).toUpperCase().padStart(2, "0");
    const unreserved = byte => byte >= 0x41 && byte <= 0x5A || byte >= 0x61 && byte <= 0x7A ||
      byte >= 0x30 && byte <= 0x39 || byte === 0x2D || byte === 0x2E || byte === 0x5F || byte === 0x7E;
    const allowedAscii = /^[A-Za-z0-9._~!$&'()*+,;=:@/-]$/;
    const encodeText = value => {
      for (const byte of new TextEncoder().encode(value)) result += `%${hex(byte)}`;
    };
    const value = String(path || "");
    for (let index = 0; index < value.length;) {
      if (value[index] === "%" && /^[0-9a-f]{2}$/i.test(value.slice(index + 1, index + 3))) {
        const byte = Number.parseInt(value.slice(index + 1, index + 3), 16);
        result += unreserved(byte) ? String.fromCharCode(byte) : `%${hex(byte)}`;
        index += 3;
        continue;
      }
      const point = value.codePointAt(index);
      const character = String.fromCodePoint(point);
      if (point < 0x80 && allowedAscii.test(character)) result += character;
      else encodeText(character);
      index += character.length;
    }
    return result;
  }
  async function routeFingerprint(frame, url) {
    try {
      const parsed = new URL(url);
      const path = parsed.pathname;
      const canonicalPath = canonicalRoutePath(path);
      const suffix = canonicalPath.split("/").pop() || "";
      const ext = (suffix.match(/\.([a-z0-9]{1,8})$/i) || [])[1] || "noext";
      const tag = await hmacTag(frame, `path:${canonicalPath}`);
      return tag === "na" || tag === "err" ? "unavailable" : `${ext.toLowerCase()}-${tag}`;
    } catch (_) { return "unknown"; }
  }
  function requestRole(url, contentType, resourceType, referenceRole = "") {
    let path = "";
    try { path = new URL(url).pathname.toLowerCase(); } catch (_) {}
    const mime = String(contentType || "").toLowerCase();
    // The playlist's declared role is more precise than a filename suffix.
    // Some HLS proxies use .mp4/.ts names for segments or extensionless child playlists.
    if (referenceRole) return referenceRole;
    if (/\.m3u8$/i.test(path) || /mpegurl|vnd\.apple\.mpegurl/.test(mime)) return "playlist";
    if (/\.mpd$/i.test(path) || /dash\+xml/.test(mime)) return "manifest";
    if (/\.(key|m4s|ts|mp4|aac|m4a|mp3|webm|vtt|srt)$/i.test(path)) return "media-or-sidecar";
    return resourceType === "media" ? "media-unknown-route" : "unknown";
  }
  function resourceReferenceKey(rawUrl) {
    try {
      const url = new URL(rawUrl);
      if (!/^https?:$/.test(url.protocol)) return "";
      return `${url.origin.toLowerCase()}${url.pathname}`;
    } catch (_) { return ""; }
  }
  function hlsReferenceFor(frame, rawUrl) {
    const key = resourceReferenceKey(rawUrl);
    const reference = key && frame && frame.hlsReferences && frame.hlsReferences.get(key);
    return reference && now() - reference.at <= TTL_MS ? reference : null;
  }
  function hlsReferenceMatchFor(frame, rawUrl) {
    const exact = hlsReferenceFor(frame, rawUrl);
    if (exact) return { ...exact, matchMode: "exact" };
    if (!frame || !frame.hlsReferences) return null;
    try {
      const actual = new URL(rawUrl);
      if (!/^https?:$/.test(actual.protocol)) return null;
      const basename = actual.pathname.split("/").filter(Boolean).pop() || "";
      if (!basename) return null;
      const matches = [];
      for (const reference of frame.hlsReferences.values()) {
        if (!reference || now() - reference.at > TTL_MS || !reference.url) continue;
        const expected = new URL(reference.url);
        if (expected.origin.toLowerCase() !== actual.origin.toLowerCase()) continue;
        if ((expected.pathname.split("/").filter(Boolean).pop() || "") !== basename) continue;
        matches.push(reference);
        if (matches.length > 1) return null;
      }
      return matches.length === 1 ? { ...matches[0], matchMode: "same-origin-basename" } : null;
    } catch (_) { return null; }
  }
  function hlsReferenceMatchReason(frame, rawUrl) {
    if (!frame || !frame.hlsReferences || !frame.hlsReferences.size) return "no-recent-playlist-references";
    try {
      const actual = new URL(rawUrl);
      if (!/^https?:$/.test(actual.protocol)) return "unsupported-request-scheme";
      const basename = actual.pathname.split("/").filter(Boolean).pop() || "";
      if (!basename) return "empty-path-basename";
      let sameOriginMatches = 0, otherOriginMatches = 0;
      for (const reference of frame.hlsReferences.values()) {
        if (!reference || now() - reference.at > TTL_MS || !reference.url) continue;
        const expected = new URL(reference.url);
        if ((expected.pathname.split("/").filter(Boolean).pop() || "") !== basename) continue;
        if (expected.origin.toLowerCase() === actual.origin.toLowerCase()) sameOriginMatches++;
        else otherOriginMatches++;
      }
      if (sameOriginMatches > 1) return "ambiguous-same-origin-basename";
      if (sameOriginMatches === 1) return "unique-same-origin-basename";
      if (otherOriginMatches) return "basename-match-cross-origin-rejected";
      return "no-basename-match";
    } catch (_) { return "invalid-request-url"; }
  }
  function hasRecentHlsReferences(frame) {
    if (!frame || !frame.hlsReferences) return false;
    for (const reference of frame.hlsReferences.values())
      if (reference && now() - reference.at <= TTL_MS) return true;
    return false;
  }
  function rawPlaybackFrame(frame) {
    return !!frame && ((frame.lastPlayerActivityAt > 0 && now() - frame.lastPlayerActivityAt <= DIAGNOSTIC_WINDOW_MS) ||
      (frame.lastPlaySignalAt > 0 && now() - frame.lastPlaySignalAt <= DIAGNOSTIC_WINDOW_MS) ||
      hasRecentHlsReferences(frame));
  }
  function rawNetworkContext(details) {
    const allActive = Array.from(frames.values()).filter(rawPlaybackFrame);
    const requestTabId = Number.isInteger(details.tabId) && details.tabId >= 0 ? details.tabId : -1;
    const tabCapture = requestTabId >= 0 ? rawTraceCapturesByTab.get(requestTabId) : null;
    const captureActive = !!tabCapture && tabCapture.until >= now();
    if (!allActive.length && !captureActive) return null;
    let candidates = Number.isInteger(details.tabId) && details.tabId >= 0
      ? allActive.filter(frame => frame.tabId === details.tabId) : allActive;
    const exact = Number.isInteger(details.tabId) && details.tabId >= 0 && Number.isInteger(details.frameId)
      ? frames.get(frameKey(details.tabId, details.frameId)) : null;
    if (rawPlaybackFrame(exact) || (captureActive && exact))
      return { frame: exact, attribution: "exact-frame", candidateCount: 1,
        captureTabId: requestTabId, capturePageLoadId: tabCapture && tabCapture.pageLoadId || exact.pageLoadId || "" };
    if (captureActive) {
      const captureFrame = frames.get(frameKey(requestTabId, tabCapture.frameId));
      if (captureFrame) {
        const sameTabFrame = Number.isInteger(details.frameId) && details.frameId >= 0
          ? frames.get(frameKey(requestTabId, details.frameId)) : null;
        if (sameTabFrame) return { frame: sameTabFrame, attribution: "candidate-tab-frame", candidateCount: 1,
          captureTabId: requestTabId, capturePageLoadId: tabCapture.pageLoadId || "" };
        return { frame: captureFrame, attribution: "candidate-tab-unmatched-frame", candidateCount: 1,
          captureTabId: requestTabId, capturePageLoadId: tabCapture.pageLoadId || "" };
      }
    }
    const documentOrigin = originOf(details.documentUrl || details.originUrl || details.initiator || "");
    if (documentOrigin !== "unknown") {
      const originMatches = candidates.filter(frame => originOf(frame.senderUrl) === documentOrigin);
      if (originMatches.length) candidates = originMatches;
    }
    if (candidates.length === 1) return { frame: candidates[0], attribution: "inferred-unique-active-frame",
      candidateCount: 1, captureTabId: requestTabId };
    if (candidates.length > 1) return { frame: candidates[0], attribution: "ambiguous-active-frames",
      candidateCount: candidates.length, captureTabId: requestTabId };
    return { frame: null, attribution: captureActive ? "unattributed_frame_candidate_tab" :
      (requestTabId >= 0 ? "unattributed_frame_active_tab" : "unattributed_frame_active_window"),
      candidateCount: 0, captureTabId: requestTabId };
  }
  function rawNetworkBudgetKey(details) {
    return Number.isInteger(details.tabId) && details.tabId >= 0 ? `tab:${details.tabId}` : "unattributed";
  }
  async function emitRawNetworkDiagnostic(details, stage, context, extra = {}) {
    try {
      const frame = context && context.frame;
      const route = !context || !frame ? "unavailable" : context.attribution === "ambiguous-active-frames"
        ? "ambiguous" : await routeFingerprint(frame, details.url);
      // Keep delivery on the candidate frame's native port even for worker,
      // ambiguous, or unmatched child-frame requests. requestFrameId below
      // remains the actual WebRequest frame id for correlation.
      const deliveryFrame = frame || (Number.isInteger(context && context.captureTabId)
        ? Array.from(frames.values()).find(candidate => candidate.tabId === context.captureTabId && candidate.port) : null);
      const targetTabId = deliveryFrame ? deliveryFrame.tabId : -1;
      const targetFrameId = deliveryFrame ? deliveryFrame.frameId : -1;
      emitDiagnostic(targetTabId, targetFrameId, stage, {
        decision: "observed", reason: String(extra.reason || "bounded-raw-webrequest-trace").slice(0, 72),
        requestId: String(details.requestId || "na").slice(0, 80),
        requestTabId: Number.isInteger(details.tabId) ? details.tabId : -1,
        requestFrameId: Number.isInteger(details.frameId) ? details.frameId : -1,
        captureTabId: Number.isInteger(context && context.captureTabId) ? context.captureTabId : -1,
        capturePageLoadId: String(context && context.capturePageLoadId || "").slice(0, 48),
        attribution: context ? context.attribution : "unattributed",
        activeFrameCandidates: context ? context.candidateCount : 0,
        captureSide: "gecko-page-raw", fingerprintType: route === "unavailable" || route === "ambiguous"
          ? "unavailable" : "ephemeral-hmac-canonical-path",
        route, scheme: (() => { try { return new URL(details.url).protocol.replace(":", "").slice(0, 12); } catch (_) { return "unknown"; } })(),
        host: hostOf(details.url), pathSuffix: suffixOf(details.url),
        resourceType: String(details.type || "unknown").slice(0, 24),
        method: String(details.method || "GET").toUpperCase().slice(0, 8),
        ...extra
      });
    } catch (_) { /* Diagnostic transport must never affect browser requests. */ }
  }
  function emitHlsRouteObservation(item, actualUrl, status) {
    if (!item || !["exact", "same-origin-basename"].includes(item.hlsRouteMatchMode) || status < 200 || status >= 300 ||
        !item.hlsReferenceUrl || !actualUrl) return false;
    const frame = frames.get(item.key);
    if (!frame || !frame.port || !frame.pageLoadId) return false;
    try {
      const expected = new URL(item.hlsReferenceUrl);
      const actual = new URL(actualUrl);
      const redirected = Number(item.redirects) > 0;
      const sameOrigin = expected.origin.toLowerCase() === actual.origin.toLowerCase();
      if ((!sameOrigin && !redirected) || (sameOrigin && expected.pathname === actual.pathname)) return false;
      frame.port.postMessage({ type: "HLS_ROUTE_OBSERVATION", pageLoadId: frame.pageLoadId,
        expectedUrl: expected.href, actualUrl: actual.href, role: String(item.hlsReferenceRole || "unknown").slice(0, 24),
        status: Number(status) || 0, redirects: Math.min(Number(item.redirects) || 0, 12) });
      return true;
    } catch (_) { return false; }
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
    frame.hmacKeyBase64 = "";
    frame.hmacKeySetAt = 0;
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
      responseContentRange: (values.get("content-range") || "").slice(0, 100),
      responseContentLength: (/^\d{1,16}$/.test(values.get("content-length") || "") ? values.get("content-length") : "")
    };
  }
  function responseTotalBytes(headers, status) {
    const values = new Map((headers || []).map(header => [String(header.name || "").toLowerCase(), String(header.value || "").trim()]));
    const contentRange = values.get("content-range") || "";
    if (status === 206) {
      const rangeMatch = contentRange.match(/^bytes\s+\d+-\d+\/(\d+)$/i);
      return rangeMatch ? Number(rangeMatch[1]) : null;
    }
    if (status !== 200 || contentRange || /(?:^|,)\s*chunked\s*(?:,|$)/i.test(values.get("transfer-encoding") || "")) return null;
    const length = values.get("content-length") || "";
    return /^\d{1,16}$/.test(length) ? Number(length) : null;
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
    // VidRock can expose manifest bodies before the request record is complete.
    // Wait for a successful response with its captured request context.
    let vidRockFrame = false;
    try { vidRockFrame = /(^|\.)vidrock\.net$/i.test(new URL(frame.senderUrl).hostname); } catch (_) {}
    if (vidRockFrame && item.data.kind === "hls" && ![200, 206].includes(item.data.responseStatus)) {
      emitRequestDiagnostic(item, "CANDIDATE_SKIPPED", { decision: "skip", reason: "vidrock-manifest-response-unconfirmed" });
      return { sent: true, reason: "vidrock-manifest-response-unconfirmed" };
    }
    if (frame.handoffActive) {
      emitRequestDiagnostic(item, "CANDIDATE_SKIPPED", { decision: "skip", reason: "handoff-already-active" });
      return { sent: true, reason: "handoff-already-active" };
    }
    if (item.data.kind === "progressive" && frame.movyMediaDurations) {
      const duration = frame.movyMediaDurations.get(canonicalRequestUrl(item.data.url));
      if (duration > 0 && duration < 15) {
        emitRequestDiagnostic(item, "CANDIDATE_SKIPPED", {
          decision: "skip", reason: "movy-preview-duration", kind: "progressive"
        });
        return { sent: true, reason: "movy-preview-duration" };
      }
    }
    if (!frame.active) return { sent: false, reason: "frame-not-active" };
    let identity;
    try {
      const url = new URL(item.data.url);
      identity = `${item.data.kind}:${url.origin}${url.pathname}`;
      if (item.data.kind === "hls") {
        const manifestKey = resourceReferenceKey(item.data.url);
        const playlistEvidence = Array.from(frame.hlsReferences?.values() || [])
          .filter(reference => reference && reference.route && reference.route !== "unknown" && now() - reference.at <= TTL_MS &&
            resourceReferenceKey(reference.manifestUrl || "") === manifestKey)
          .map(reference => `${String(reference.role || "unknown").slice(0, 24)}:${reference.route}`)
          .sort();
        const mediaEvidence = Array.from(frame.verifiedMediaEvidence || [])
          .filter(([, evidence]) => evidence && now() - evidence.at <= TTL_MS)
          .map(([tag]) => `verified-media:${tag}`);
        item.data.hlsRouteEvidence = [...new Set([...playlistEvidence, ...mediaEvidence])]
          .sort().slice(0, 48).join("|").slice(0, 4096);
      }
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
      requestBody: item.data.requestBodyBase64 || item.data.requestBodyText || "",
      candidateUrl: item.data.url,
      hlsRouteEvidence: item.data.hlsRouteEvidence || ""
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
    rawTraceCapturesByTab.set(frame.tabId, { until: now() + RAW_TRACE_CAPTURE_MS,
      frameId: frame.frameId, pageLoadId: String(frame.pageLoadId || "unknown").slice(0, 48) });
    trim(rawTraceCapturesByTab, 16);
    lastCandidate.set(key, { identity, requestSignature, at: now() });
    try {
      const { headers, hostHeaders, ...scalarData } = item.data;
      frame.port.postMessage({ type: "STREAM_CANDIDATE", ...scalarData,
        pageLoadId: frame.pageLoadId || "unknown",
        headersJson: JSON.stringify(headers || []), hostHeadersJson: JSON.stringify(hostHeaders || []) });
      emitRequestDiagnostic(item, "FORWARDED", { decision: "sent", reason: "candidate-posted-to-frame", kind: item.data.kind,
        host: hostOf(item.data.url), portState: "open", capturePhase: item.data.capturePhase || "unknown",
        detectionVia: item.data.detectionVia || "webRequest", hlsSourceMatch: item.data.hlsSourceMatch || "none" });
      return { sent: true, reason: "forwarded" };
    } catch (error) {
      emitRequestDiagnostic(item, "FORWARDED", { decision: "failed", reason: "post-message-threw",
        error: String(error && error.message || "unknown").slice(0, 100), portState: "failed" });
      frames.delete(key);
      return { sent: false, reason: "post-message-failed" };
    }
  }
  function classify(url, contentType, resourceType, headers, reportedPlayerSource = false,
      referenceRole = "", hlsJsMatchMode = "", successfulResponse = false, getRequest = false) {
    const path = (() => { try { return new URL(url).pathname.toLowerCase(); } catch (_) { return ""; } })();
    const type = String(contentType || "").split(";")[0].trim().toLowerCase();
    if (hlsJsMatchMode && successfulResponse && getRequest)
      return { kind: "hls", rule: "hlsjs-loadSource-matched-request",
        reason: hlsJsMatchMode === "exact" ? "hlsjs-source-request-confirmed" : "hlsjs-source-route-query-variant-confirmed" };
    if (["child-playlist", "iframe-playlist", "alternate-playlist"].includes(referenceRole))
      return { kind: "hls", rule: "hls-playlist-reference", reason: `referenced-${referenceRole}` };
    if (["key", "init-segment", "partial-segment", "media-segment"].includes(referenceRole))
      return { kind: null, rule: "hls-resource-reference", reason: `referenced-${referenceRole}-not-entrypoint` };
    if (/\.m3u8$/i.test(path)) return { kind: "hls", rule: "url-extension-m3u8", reason: "hls-manifest-path" };
    if (/mpegurl|vnd\.apple\.mpegurl/.test(type)) return { kind: "hls", rule: "content-type-mpegurl", reason: "hls-content-type" };
    if (/\.mpd$/i.test(path)) return { kind: "dash", rule: "url-extension-mpd", reason: "dash-manifest-path" };
    if (/dash\+xml/.test(type)) return { kind: "dash", rule: "content-type-dash", reason: "dash-content-type" };
    const hasRange = (headers || []).some(h => String(h.name).toLowerCase() === "range");
    if (!hasRange && /\.(mp4|m4v|webm|mov|mp3|m4a|aac|ogg|opus)$/i.test(path) &&
        (resourceType === "media" || reportedPlayerSource))
      return { kind: "progressive", rule: "url-extension-progressive-media-request", reason: "progressive-media-path-with-media-evidence" };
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
      if (key) frame.hlsReferences.set(key, { role: reference.role, at: now(), manifestUrl: baseUrl, url: reference.url });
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
      void routeFingerprint(frame, reference.url).then(route => {
        const key = resourceReferenceKey(reference.url);
        const stored = key && frame.hlsReferences.get(key);
        if (stored && stored.url === reference.url) stored.route = route;
        emitRequestDiagnostic(item, "HLS_REFERENCE", {
          decision: "recorded", reason: "resolved-from-page-playlist", role: reference.role,
          scheme: parsed.protocol.slice(0, -1), host: parsed.host.toLowerCase().slice(0, 180),
          pathSuffix: suffixOf(reference.url), route, queryKeys
        });
      });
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
  function findTsPayloadOffset(bytes) {
    const end = Math.min(bytes.length, 64 * 1024);
    for (let offset = 0; offset + 4 * 188 < end; offset++) {
      let valid = true;
      for (let packet = 0; packet < 5; packet++) {
        if (bytes[offset + packet * 188] !== 0x47) { valid = false; break; }
      }
      if (valid) return offset;
    }
    return -1;
  }
  function opaqueMediaSignature(bytes) {
    const has = (offset, text) => offset >= 0 && offset + text.length <= bytes.length &&
      Array.from(text).every((char, index) => bytes[offset + index] === char.charCodeAt(0));
    if (bytes.length >= 8 && (has(4, "ftyp") || has(4, "moof") || has(4, "styp"))) return { container: "iso-bmff", offset: 0 };
    if (bytes.length >= 4 && bytes[0] === 0x1a && bytes[1] === 0x45 && bytes[2] === 0xdf && bytes[3] === 0xa3)
      return { container: "webm", offset: 0 };
    if (bytes.length >= 3 && has(0, "ID3")) return { container: "mp3-id3", offset: 0 };
    if (bytes.length >= 2 && bytes[0] === 0xff && (bytes[1] & 0xf6) === 0xf0)
      return { container: "aac-adts", offset: 0 };
    const tsOffset = findTsPayloadOffset(bytes);
    if (tsOffset >= 0) {
      const jpeg = bytes.length >= 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff;
      let jpegEnd = -1;
      if (jpeg) for (let i = 3; i + 1 < Math.min(tsOffset, bytes.length); i++) {
        if (bytes[i] === 0xff && bytes[i + 1] === 0xd9) { jpegEnd = i + 2; break; }
      }
      return { container: jpegEnd >= 0 && jpegEnd <= tsOffset ? "jpeg-wrapped-mpeg-ts" : "mpeg-ts",
        offset: tsOffset, jpegEnd };
    }
    return null;
  }
  function snapshotDaddyFilter(trace) {
    if (!trace?.filter) return "status-unavailable";
    try {
      const status = String(trace.filter.status || "unknown").replace(/[^a-z-]/gi, "").slice(0, 32);
      const error = /invalid|redirect|abort|disconnect/i.exec(String(trace.filter.error || ""))?.[0];
      return status + ":" + (error?.toLowerCase() || (trace.filter.error ? "other-error" : "no-error"));
    } catch (_) { return "status-read-failed"; }
  }
  function recordDaddyFilterOutcome(trace, outcome) {
    if (!trace) return;
    trace.filterOutcome = outcome;
    trace.filterSnapshot = snapshotDaddyFilter(trace);
  }
  function recordDaddyFilterState(details, trace, reason) {
    if (!trace) return;
    emitDiagnostic(trace.frame.tabId, trace.frame.frameId, "DTV_TRACE_FILTER", {
      handoffId: trace.handoffId, pageLoadId: trace.frame.pageLoadId, attemptSeq: trace.sequence,
      requestId: String(details.requestId).slice(0, 40), reason, prefixBytes: trace.prefixSize || 0,
      context: ["started=" + !!trace.started, "calls=" + (trace.dataCalls || 0),
        "bytes=" + (trace.dataBytes || 0)].join(",")
    });
  }
  function observeDaddyFilterData(details, trace, length) {
    if (!trace) return;
    trace.dataCalls = (trace.dataCalls || 0) + 1;
    trace.dataBytes = (trace.dataBytes || 0) + length;
    if (trace.dataCalls === 1) {
      recordDaddyFilterOutcome(trace, "ondata_seen");
      recordDaddyFilterState(details, trace, "first-data");
    }
  }
  // Observe a bounded prefix of known page segments without changing their bytes.
  function finishDaddyFilter(filter, trace, method, caller) {
    if (trace) trace.filterCaller = caller + ":" + method;
    filter[method]();
  }
  function traceDaddySegment(details, trace) {
    try {
      const filter = browser.webRequest.filterResponseData(details.requestId);
      trace.tap = "attached";
      trace.filter = filter;
      const prefix = new Uint8Array(256);
      let size = 0, reported = false;
      const reportTerminal = reason => emitDiagnostic(trace.frame.tabId, trace.frame.frameId, "DTV_TRACE_FILTER", {
        handoffId: trace.handoffId, pageLoadId: trace.frame.pageLoadId, attemptSeq: trace.sequence,
        requestId: String(details.requestId).slice(0, 40), prefixBytes: size, reason
      });
      filter.onstart = () => { trace.started = true; recordDaddyFilterState(details, trace, "started"); };
      filter.ondata = event => {
        try {
          observeDaddyFilterData(details, trace, event.data.byteLength);
          if (!reported) {
            const bytes = new Uint8Array(event.data);
            const take = Math.min(bytes.length, prefix.length - size);
            prefix.set(bytes.subarray(0, take), size);
            size += take;
            trace.prefixSize = size;
          }
          filter.write(event.data);
          if (reported) return;
          if (size !== prefix.length) return;
          reported = true; trace.reported = true;
          void crypto.subtle.digest("SHA-256", prefix).then(hash => {
            const digest = Array.from(new Uint8Array(hash), b => b.toString(16).padStart(2, "0")).join("");
            return Promise.all([hmacTag(trace.frame, digest), routeFingerprint(trace.frame, details.url)]);
          }).then(([prefixTag, route]) => emitDiagnostic(trace.frame.tabId, trace.frame.frameId, "DTV_TRACE_PAGE_PREFIX", {
            handoffId: trace.handoffId || "", pageLoadId: trace.frame.pageLoadId, attemptSeq: trace.sequence,
            requestId: String(details.requestId).slice(0, 40), route, prefixTag, prefixBytes: 256
          })).catch(() => {});
        } catch (_) { reportTerminal("data-callback-failed"); if (!trace.dataBytes) recordDaddyFilterOutcome(trace, "disconnected_pre_data"); try { finishDaddyFilter(filter, trace, "disconnect", "prefix-handler"); } catch (_) {} }
      };
      filter.onstop = () => { recordDaddyFilterOutcome(trace, trace.dataBytes ? "ondata_seen" : "onstop_zero_bytes"); reportTerminal("stopped"); recordDaddyFilterState(details, trace, trace.dataCalls ? "stop-after-data" : "stop-without-data"); try { finishDaddyFilter(filter, trace, "close", "prefix-stop"); } catch (_) { try { finishDaddyFilter(filter, trace, "disconnect", "prefix-handler"); } catch (_) {} } };
      filter.onerror = () => {
        recordDaddyFilterOutcome(trace, "onerror_set");
        const errorClass = /invalid|redirect|abort|disconnect/i.exec(String(filter.error || ""))?.[0].toLowerCase() || "other";
        reportTerminal("filter-error-" + errorClass);
        recordDaddyFilterState(details, trace, "error-" + errorClass);
        try { finishDaddyFilter(filter, trace, "disconnect", "prefix-handler"); } catch (_) {} };
      trace.wired = true;
      return true;
    } catch (_) { trace.guard = "filter-api-or-wiring-error"; trace.tap = "attach-failed"; return false; }
  }
  function inspectResponseBody(details, filter, priorityMedia, opaqueMedia, diagnosticOnly = false) {
    const key = frameKey(details.tabId, details.frameId);
    const chunks = [];
    let captured = 0;
    let finished = false;
    const finish = () => {
      if (finished) return;
      finished = true;
      activeBodyInspections.set(details.tabId, Math.max(0, (activeBodyInspections.get(details.tabId) || 1) - 1));
      if ((activeBodyInspections.get(details.tabId) || 0) === 0) activeBodyInspections.delete(details.tabId);
      if (priorityMedia) {
        activePriorityBodyInspections.set(details.tabId, Math.max(0, (activePriorityBodyInspections.get(details.tabId) || 1) - 1));
        if ((activePriorityBodyInspections.get(details.tabId) || 0) === 0) activePriorityBodyInspections.delete(details.tabId);
      }
      if (opaqueMedia) {
        activeOpaqueMediaInspections.set(details.tabId, Math.max(0, (activeOpaqueMediaInspections.get(details.tabId) || 1) - 1));
        if ((activeOpaqueMediaInspections.get(details.tabId) || 0) === 0) activeOpaqueMediaInspections.delete(details.tabId);
      }
    };
    const daddyTrace = daddyTraceRequests.get(details.requestId);
    if (daddyTrace) { daddyTrace.tap = "attached"; daddyTrace.filter = filter; }
    const reportPrefix = () => {
      if (daddyTrace && !daddyTrace.reported && captured >= 256 && globalThis.crypto?.subtle) {
        daddyTrace.reported = true;
        const prefix = new Uint8Array(256);
        let offset = 0;
        for (const chunk of chunks) {
          const take = Math.min(chunk.length, prefix.length - offset);
          prefix.set(chunk.subarray(0, take), offset);
          offset += take;
          if (offset === prefix.length) break;
        }
        void crypto.subtle.digest("SHA-256", prefix).then(hash => {
          const digest = Array.from(new Uint8Array(hash), b => b.toString(16).padStart(2, "0")).join("");
          return Promise.all([hmacTag(daddyTrace.frame, digest), routeFingerprint(daddyTrace.frame, details.url)]);
        }).then(([prefixTag, route]) => emitDiagnostic(daddyTrace.frame.tabId, daddyTrace.frame.frameId, "DTV_TRACE_PAGE_PREFIX", {
          handoffId: daddyTrace.handoffId || "", pageLoadId: daddyTrace.frame.pageLoadId, attemptSeq: daddyTrace.sequence,
          requestId: String(details.requestId).slice(0, 40), route, prefixTag, prefixBytes: 256
        })).catch(() => {});
      }
    };
    filter.onstart = () => {
      if (daddyTrace) daddyTrace.started = true;
      recordDaddyFilterState(details, daddyTrace, "started");
    };
    filter.ondata = event => {
      try {
        observeDaddyFilterData(details, daddyTrace, event.data.byteLength);
        if (captured < MAX_BODY_BYTES) {
          const take = Math.min(event.data.byteLength, MAX_BODY_BYTES - captured);
          chunks.push(new Uint8Array(event.data.slice(0, take)));
          captured += take;
          if (daddyTrace) daddyTrace.prefixSize = Math.min(captured, 256);
        }
        filter.write(event.data);
        reportPrefix();
      } catch (_) { try { finishDaddyFilter(filter, daddyTrace, "disconnect", "inspection-handler"); } catch (_) {} finish(); }
    };
    filter.onerror = () => { recordDaddyFilterOutcome(daddyTrace, "onerror_set"); recordDaddyFilterState(details, daddyTrace, "standard-filter-error"); try { finishDaddyFilter(filter, daddyTrace, "disconnect", "inspection-handler"); } catch (_) {} finish(); };
    filter.onstop = () => {
      recordDaddyFilterOutcome(daddyTrace, daddyTrace?.dataBytes ? "ondata_seen" : "onstop_zero_bytes");
      recordDaddyFilterState(details, daddyTrace, daddyTrace?.dataCalls ? "stop-after-data" : "stop-without-data");
      try { finishDaddyFilter(filter, daddyTrace, "close", "inspection-stop"); } catch (_) { try { finishDaddyFilter(filter, daddyTrace, "disconnect", "inspection-handler"); } catch (_) {} }
      finish();
      if (diagnosticOnly) return;
      if (!chunks.length) {
        const request = requests.get(details.requestId);
        if (opaqueMedia && request && request.key === key) emitRequestDiagnostic(request, "OPAQUE_MEDIA_CLASSIFY", {
          decision: "rejected_non_media", reason: "empty-response", host: hostOf(details.url),
          pathSuffix: suffixOf(details.url), resourceType: String(details.type || "unknown").slice(0, 24),
          bodyBytesInspected: 0, bodyTruncated: false
        });
        if (request && request.key === key) emitRequestDiagnostic(request, "BODY_SNIFF_COMPLETE", {
          decision: "empty", reason: "response-body-had-no-readable-bytes", host: hostOf(details.url),
          pathSuffix: suffixOf(details.url), resourceType: String(details.type || "unknown").slice(0, 24),
          bodyBytesInspected: 0, bodyTruncated: false
        });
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
        if (bodyKind === "hls") {
          const manifestFrame = daddyTrace?.frame || frames.get(key);
          if (manifestFrame?.providerId === "daddylive" && manifestFrame.pageLoadId &&
              details.frameId > 0 && globalThis.JaManifestInspection) {
            const summary = globalThis.JaManifestInspection.inspect(text, responseUrl, captured >= MAX_BODY_BYTES);
            if (summary) emitDiagnostic(details.tabId, details.frameId, "DTV_TRACE_MANIFEST", {
              handoffId: daddyTrace?.handoffId || manifestFrame.pageLoadId, pageLoadId: manifestFrame.pageLoadId,
              attemptSeq: daddyTrace?.sequence || 0, sequence: summary.sequence ?? -1,
              segments: summary.segments, variants: summary.variants, relative: summary.relative,
              opaque: summary.opaque, ranges: summary.ranges, maps: summary.maps, keys: summary.keys,
              methods: summary.methods, originCount: summary.originCount,
              discontinuities: summary.discontinuities, truncated: summary.truncated
            });
          }
          if (daddyTrace && details.frameId > 0) {
            const references = collectHlsReferences(text, responseUrl);
            references.slice(0, 24).forEach((reference, index) => {
              const parsed = new URL(reference.url);
              emitDiagnostic(details.tabId, details.frameId, "DTV_TRACE_PLAYLIST_ENTRY", {
                handoffId: daddyTrace.handoffId, pageLoadId: daddyTrace.frame.pageLoadId,
                attemptSeq: daddyTrace.sequence, requestId: String(details.requestId).slice(0, 40),
                host: parsed.hostname, encodedRoutePath: parsed.pathname.slice(0, 4096),
                context: reference.role + ",index=" + index + ",captured=" + references.length +
                  ",body-limit-reached=" + (captured >= MAX_BODY_BYTES)
              });
            });
          }
          recordHlsReferences(item, text, responseUrl);
        }
        if (opaqueMedia) emitRequestDiagnostic(item, "OPAQUE_MEDIA_CLASSIFY", { decision: "manifest_found",
          reason: "manifest-signature-in-media-like-response", kind: bodyKind,
          host: hostOf(responseUrl), pathSuffix: suffixOf(responseUrl), bodyBytesInspected: captured,
          bodyTruncated: captured >= MAX_BODY_BYTES });
        emitRequestDiagnostic(item, "BODY_CLASSIFY", { decision: bodyKind, reason: "response-body-is-manifest",
          rule: "manifest-signature", host: hostOf(responseUrl), pathSuffix: suffixOf(responseUrl),
          resourceType: String(details.type || "unknown").slice(0, 24), bodyBytesInspected: captured,
          bodyTruncated: captured >= MAX_BODY_BYTES });
        queueBodyCandidate(item, responseUrl, bodyKind, "body");
        return;
      }
      if (opaqueMedia) {
        const signature = opaqueMediaSignature(bytes);
        if (signature) {
          const frame = frames.get(key);
          const reference = hlsReferenceMatchFor(frame, responseUrl);
          if (frame && reference) void Promise.all([
            routeFingerprint(frame, responseUrl), crypto.subtle.digest("SHA-256", bytes)
          ]).then(async ([route, digest]) => {
            const digestTag = Array.from(new Uint8Array(digest).slice(0, 8), byte => byte.toString(16).padStart(2, "0")).join("");
            const bodyTag = await hmacTag(frame, digestTag);
            if (route === "unknown" || bodyTag === "na") return;
            if (!frame.verifiedMediaEvidence) frame.verifiedMediaEvidence = new Map();
            frame.verifiedMediaEvidence.set(`${reference.role || "media"}:${route}:${bodyTag}`, { at: now() });
            while (frame.verifiedMediaEvidence.size > 16)
              frame.verifiedMediaEvidence.delete(frame.verifiedMediaEvidence.keys().next().value);
          }).catch(() => {});
        }
        const directMime = signature?.container === "iso-bmff" ? "video/mp4" :
          signature?.container === "webm" ? "video/webm" :
          signature?.container === "mp3-id3" ? "audio/mpeg" :
          signature?.container === "aac-adts" ? "audio/aac" : "";
        const currentFrame = frames.get(key);
        const canPromoteProgressive = !!directMime && captured >= MIN_PROGRESSIVE_MP4_BYTES &&
          [200, 206].includes(Number(item.statusCode)) && !hlsReferenceMatchFor(currentFrame, responseUrl) &&
          !currentFrame?.candidatePath && !hasRecentHlsReferences(currentFrame);
        emitRequestDiagnostic(item, "OPAQUE_MEDIA_CLASSIFY", {
          decision: signature ? "media_bytes_found" : "rejected_non_media",
          reason: signature ? signature.container : captured >= MAX_BODY_BYTES ? "signature-not-found-within-prefix-cap" : "no-recognized-media-signature",
          container: signature?.container || "none", mediaOffset: signature?.offset ?? -1,
          jpegEndOffset: signature?.jpegEnd ?? -1,
          host: hostOf(responseUrl), pathSuffix: suffixOf(responseUrl),
          resourceType: String(details.type || "unknown").slice(0, 24),
          bodyBytesInspected: captured, bodyTruncated: captured >= MAX_BODY_BYTES
        });
        if (canPromoteProgressive) {
          item.opaqueProgressiveMimeType = directMime;
          emitRequestDiagnostic(item, "OPAQUE_MEDIA_CLASSIFY", { decision: "candidate_promoted",
            reason: "verified-progressive-container-outside-hls-context", mime: directMime,
            host: hostOf(responseUrl), pathSuffix: suffixOf(responseUrl), bodyBytesInspected: captured });
          queueBodyCandidate(item, responseUrl, "progressive", "body");
        }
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
    };
    if (daddyTrace) daddyTrace.wired = true;
  }
  function queueBodyCandidate(item, url, kind, via, subtitles = []) {
    if (!item || !item.key) return;
    const responseStatus = Number(item.statusCode) || 0;
    if (via === "body" && responseStatus && (responseStatus < 200 || responseStatus >= 300)) {
      emitRequestDiagnostic(item, "CANDIDATE_SKIPPED", { decision: "skip",
        reason: "manifest-response-not-successful", kind, via, host: hostOf(url),
        pathSuffix: suffixOf(url), status: responseStatus });
      return;
    }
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
        mimeType: kind === "hls" ? "application/vnd.apple.mpegurl" : kind === "dash" ? "application/dash+xml" :
          String(item.opaqueProgressiveMimeType || "video/mp4").slice(0, 80),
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
    emitRequestDiagnostic(candidate, "BODY_CANDIDATE", {
      decision: via === "referenced" ? "deferred" : "candidate",
      reason: via === "body" ? "manifest-body" : "config-reference-awaiting-page-fetch",
      kind, via, host: hostOf(url), pathSuffix: suffixOf(url) });
    // A URL mentioned in JSON/HTML is only a hint. It may be stale, unsigned,
    // or missing request context that the page adds when it fetches the real
    // manifest. Let Gecko make that request first; its normal webRequest path
    // will forward the successful URL, response status, and actual headers.
    if (via === "referenced") {
      emitRequestDiagnostic(candidate, "CANDIDATE_SKIPPED", { decision: "deferred",
        reason: "awaiting-successful-page-request", kind, via,
        host: hostOf(url), pathSuffix: suffixOf(url), status: Number(item.statusCode) || 0 });
      return;
    }
    const result = sendCandidate(item.key, candidate);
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
  function traceVidSrcSegment(details, frame) {
    const url = new URL(details.url);
    if (!frame?.vidsrcSegmentTrace || !["citycyclingroutes.space", "currypastegrind.space"].includes(url.hostname) ||
        !url.pathname.toLowerCase().endsWith(".jpg")) return false;
    if (frame.vidsrcTracePage !== frame.pageLoadId) {
      frame.vidsrcTracePage = frame.pageLoadId;
      frame.vidsrcTraceCount = 0;
    }
    if ((frame.vidsrcTraceCount || 0) >= 2) return false;
    const filter = browser.webRequest.filterResponseData(details.requestId);
    frame.vidsrcTraceCount = (frame.vidsrcTraceCount || 0) + 1;
    const sample = new Uint8Array(1024 * 1024);
    let captured = 0;
    let total = 0;
    filter.ondata = event => {
      try { filter.write(event.data); }
      catch (_) { try { filter.disconnect(); } catch (_) {} return; }
      total += event.data.byteLength;
      const take = Math.min(sample.length - captured, event.data.byteLength);
      sample.set(new Uint8Array(event.data, 0, take), captured);
      captured += take;
    };
    filter.onerror = () => { try { filter.disconnect(); } catch (_) {} };
    filter.onstop = async () => {
      try { filter.close(); } catch (_) { try { filter.disconnect(); } catch (_) {} return; }
      try {
        const sha256 = async bytes => Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)),
          byte => byte.toString(16).padStart(2, "0")).join("");
        const route = "jpg-" + (await sha256(new TextEncoder().encode(url.pathname))).slice(0, 10);
        const digest = await sha256(sample.subarray(0, captured));
        let ts = -1;
        for (let i = 0; i + 376 < captured; i++) {
          if (sample[i] === 0x47 && sample[i + 188] === 0x47 && sample[i + 376] === 0x47) { ts = i; break; }
        }
        const jpeg = captured >= 3 && sample[0] === 255 && sample[1] === 216 && sample[2] === 255;
        let jpegEnd = -1;
        if (jpeg) {
          for (let i = 3; i + 1 < captured; i++) {
            if (sample[i] === 255 && sample[i + 1] === 217) { jpegEnd = i + 2; break; }
          }
        }
        emitDiagnostic(details.tabId, details.frameId, "VIDSRC_GECKO_SEGMENT", {
          route, host: url.hostname, reason: digest, bodyBytesInspected: captured, bodyTruncated: total > captured,
          decision: jpeg ? "jpeg-prefix" : "no-jpeg-prefix", rule: "ts-offset-" + ts + "-jpeg-end-" + jpegEnd,
          referenceCount: total, resourceType: details.type
        });
      } catch (_) { /* The response has already been passed through. */ }
    };
    return true;
  }
  try {
    browser.webRequest.onBeforeRequest.addListener(details => {
      if (details.type === "main_frame" && Number.isInteger(details.tabId) && details.tabId >= 0) {
        // A top-level navigation starts a new page lifecycle; do not carry a
        // prior candidate's capture window into a different title/page.
        rawTraceCapturesByTab.delete(details.tabId);
      }
    }, { urls: ["http://*/*", "https://*/*"] });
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
  // Report completion for trace records created by the blocking listener.
  try {
    const clearDaddyTrace = (details, outcome) => {
      const trace = daddyTraceRequests.get(details.requestId);
      const status = Number(details.statusCode) || 0;
      if (trace && ["xmlhttprequest", "media", "other"].includes(details.type)) {
        const parsed = new URL(details.url);
        const delivered = emitDiagnostic(trace.frame.tabId, trace.frame.frameId, "DTV_TRACE_XHR_COMPLETE", {
          handoffId: trace.handoffId, pageLoadId: trace.frame.pageLoadId, attemptSeq: trace.sequence,
          requestId: String(details.requestId).slice(0, 40), status, host: parsed.hostname,
          resourceType: details.type, reason: outcome,
          encodedRoutePath: parsed.pathname.slice(0, 4096),
          context: [details.frameId === 0 ? "main-frame" : "subframe",
            details.fromCache === true ? "cached" : details.fromCache === false ? "uncached" : "cache-unknown", trace.filterCaller || "no-app-teardown",
            trace.filterSnapshot || snapshotDaddyFilter(trace), "data-calls=" + (trace.dataCalls || 0)].join(",")
        });
        if (!delivered) trace.frame.completionEmitFail = (trace.frame.completionEmitFail || 0) + 1;

      }
      if (trace && !trace.reported) emitDiagnostic(trace.frame.tabId, trace.frame.frameId, "DTV_TRACE_DROP", {
        handoffId: trace.handoffId || "", pageLoadId: trace.frame.pageLoadId,
        attemptSeq: trace.sequence, reason: "body-prefix-not-observed", droppedNoDigest: 1,
        resourceType: String(details.type || "unknown"),
        status: Number(details.statusCode) || 0, prefixBytes: trace.prefixSize || 0,
        context: [details.frameId === 0 ? "main-frame" : "subframe", "webRequest",
          details.fromCache === true ? "cached" : details.fromCache === false ? "uncached" : "cache-unknown",
          trace.tap || "not-attached", trace.guard || "guard-unreported", trace.attachSource,
          trace.wired ? "lifecycle-wired" : "lifecycle-unconfirmed",
          trace.filterOutcome || "callback-not-recorded", trace.filterCaller || "no-app-teardown",
          "completion-emit-fail=" + (trace.frame.completionEmitFail || 0),
          trace.filterSnapshot || snapshotDaddyFilter(trace)].join(",")
      });
      daddyTraceRequests.delete(details.requestId);
    };
    browser.webRequest.onCompleted.addListener(details => clearDaddyTrace(details, "network-completed"), { urls: ["http://*/*", "https://*/*"] });
    browser.webRequest.onErrorOccurred.addListener(details => clearDaddyTrace(details, "network-error"), { urls: ["http://*/*", "https://*/*"] });
  } catch (_) {}
  if (bodySniffAvailable) {
    try {
    browser.webRequest.onBeforeRequest.addListener(details => {
      const resourceType = String(details.type || "");
      if (details.tabId < 0 || !["xmlhttprequest", "other", "main_frame", "sub_frame", "media", "image"].includes(resourceType) ||
          (!frames.has(frameKey(details.tabId, details.frameId)) && !["main_frame", "sub_frame"].includes(resourceType))) return;
      const frame = frames.get(frameKey(details.tabId, details.frameId));
      const reference = hlsReferenceMatchFor(frame, details.url);
      let requestTrace = daddyTraceRequests.get(details.requestId);
      if (!requestTrace && frame?.providerId === "daddylive" && frame.daddyAttemptSeq > 0 &&
          ["xmlhttprequest", "media", "other"].includes(resourceType)) {
        if (frame.daddyMetadataSeq !== frame.daddyAttemptSeq) {
          frame.daddyMetadataSeq = frame.daddyAttemptSeq;
          frame.daddyMetadataCount = 0;
        }
        if (frame.daddyMetadataCount < 32) {
          frame.daddyMetadataCount++;
          requestTrace = { frame, sequence: frame.daddyAttemptSeq, handoffId: frame.daddyHandoffId || "",
            guard: "entered-blocking-listener", attachSource: "blocking-onBeforeRequest" };
          daddyTraceRequests.set(details.requestId, requestTrace);
          trim(daddyTraceRequests, 64);
        }
      }
      const requestPath = (() => { try { return new URL(details.url).pathname.toLowerCase(); } catch (_) { return ""; } })();
      const activePlaybackWindow = !!frame && frame.lastPlaySignalAt > 0 && now() - frame.lastPlaySignalAt <= 180000;
      const extensionlessPath = !/\.[a-z0-9]{1,8}$/i.test(requestPath.split("/").pop() || "");
      const disguisedMediaPath = /\.(?:image|jpe?g|png|webp)$/i.test(requestPath);
      const opaqueMedia = activePlaybackWindow && (disguisedMediaPath || resourceType === "image" ||
        (extensionlessPath && (resourceType === "media" || reference?.role === "media-segment")));
      const hlsPriority = (!!reference && ["child-playlist", "iframe-playlist", "alternate-playlist"].includes(reference.role)) ||
        /\.m3u8$/i.test(requestPath);
      const dashPriority = /\.mpd$/i.test(requestPath);
      const configPriority = /(?:player|config|source|stream|manifest)[^/]*\.(?:json|php)$/i.test(requestPath);
      const priorityMedia = hlsPriority || dashPriority || configPriority || opaqueMedia;
      const inspectionKey = frameKey(details.tabId, details.frameId);
      const pageLoadId = frame?.pageLoadId || "unassigned";
      if (frame && frame.bodyInspectionPageLoadId !== pageLoadId) {
        bodyInspectionCounts.delete(inspectionKey);
        opaqueMediaInspectionCounts.delete(inspectionKey);
        frame.bodyInspectionPageLoadId = pageLoadId;
      }
      const xhrTrace = daddyTraceRequests.get(details.requestId);
      const attachSkippedPlayerXhr = guard => {
        // Playlist bodies need the bounded manifest inspector. The prefix-only
        // segment tracer detaches before it can parse the playlist.
        if (!xhrTrace || hlsPriority) return false;
        xhrTrace.guard = guard;
        if (details.frameId <= 0 || resourceType !== "xmlhttprequest") return false;
        if (xhrTrace.handoffId !== frame?.pageLoadId) {
          xhrTrace.guard = "player-page-mismatch";
          return false;
        }
        if (!globalThis.crypto?.subtle) {
          xhrTrace.guard = "digest-api-unavailable";
          return false;
        }
        return traceDaddySegment(details, xhrTrace);
      };
      try { if (traceVidSrcSegment(details, frame)) return; } catch (_) { /* Keep normal discovery. */ }
      if (!hlsPriority && reference && !["child-playlist", "iframe-playlist", "alternate-playlist"].includes(reference.role) && !opaqueMedia) {
        const trace = daddyTraceRequests.get(details.requestId);
        if (trace && globalThis.crypto?.subtle && traceDaddySegment(details, trace)) return;
      }
      if (reference && !["child-playlist", "iframe-playlist", "alternate-playlist"].includes(reference.role) && !opaqueMedia) {
        if (attachSkippedPlayerXhr("known-hls-resource-not-entrypoint")) return;
        reportBodySniffSkip(details, "known-hls-resource-not-entrypoint", activeBodyInspections.get(details.tabId) || 0,
          bodyInspectionCounts.get(inspectionKey)?.count || 0);
        return;
      }
      const activeCount = activeBodyInspections.get(details.tabId) || 0;
      const inspectionCount = bodyInspectionCounts.get(inspectionKey)?.count || 0;
      const activeOpaqueCount = activeOpaqueMediaInspections.get(details.tabId) || 0;
      if (opaqueMedia && activeOpaqueCount >= MAX_ACTIVE_OPAQUE_MEDIA_INSPECTIONS_PER_TAB) {
        if (attachSkippedPlayerXhr("active-opaque-media-inspection-limit")) return;
        reportBodySniffSkip(details, "active-opaque-media-inspection-limit", activeCount, inspectionCount);
        return;
      }
      if (activeCount >= MAX_ACTIVE_BODY_INSPECTIONS_PER_TAB) {
        if (attachSkippedPlayerXhr("active-inspection-limit")) return;
        reportBodySniffSkip(details, "active-inspection-limit", activeCount, inspectionCount);
        return;
      }
      if (opaqueMedia && !takeBudget(opaqueMediaInspectionCounts, inspectionKey, MAX_OPAQUE_MEDIA_BODY_INSPECTIONS_PER_FRAME)) {
        if (attachSkippedPlayerXhr("opaque-media-page-inspection-budget-exhausted")) return;
        reportBodySniffSkip(details, "opaque-media-page-inspection-budget-exhausted", activeCount, inspectionCount);
        return;
      }
      const activeNonHlsCount = activeCount - (activePriorityBodyInspections.get(details.tabId) || 0);
      if (!priorityMedia && activeNonHlsCount >= MAX_ACTIVE_NON_HLS_BODY_INSPECTIONS_PER_TAB) {
        if (attachSkippedPlayerXhr("non-priority-cap-reserved-for-playlists-and-player-config")) return;
        reportBodySniffSkip(details, "non-priority-cap-reserved-for-playlists-and-player-config", activeCount, inspectionCount);
        return;
      }
      if (!takeBudget(bodyInspectionCounts, inspectionKey, MAX_BODY_INSPECTIONS_PER_FRAME)) {
        if (attachSkippedPlayerXhr("per-page-inspection-budget-exhausted")) return;
        reportBodySniffSkip(details, "per-page-inspection-budget-exhausted", activeCount, inspectionCount);
        return;
      }
      try {
        const filter = browser.webRequest.filterResponseData(details.requestId);
        activeBodyInspections.set(details.tabId, (activeBodyInspections.get(details.tabId) || 0) + 1);
        if (priorityMedia) activePriorityBodyInspections.set(details.tabId, (activePriorityBodyInspections.get(details.tabId) || 0) + 1);
        if (opaqueMedia) activeOpaqueMediaInspections.set(details.tabId, activeOpaqueCount + 1);
        const request = requests.get(details.requestId);
        if (request && request.key === frameKey(details.tabId, details.frameId))
          emitRequestDiagnostic(request, "BODY_SNIFF_STARTED", { decision: "inspect", reason: "bounded-response-body-inspection",
            host: hostOf(details.url), pathSuffix: suffixOf(details.url), resourceType: String(details.type || "unknown").slice(0, 24),
            activeInspections: (activeBodyInspections.get(details.tabId) || 0),
            priorityMedia,
            priorityReason: hlsPriority ? "hls-playlist" : dashPriority ? "dash-manifest" : configPriority ? "player-config" : opaqueMedia ? "active-player-opaque-media" : "standard",
            inspectionCount: bodyInspectionCounts.get(inspectionKey)?.count || 0 });
        if (requestTrace) requestTrace.guard = "standard-filter";
        inspectResponseBody(details, filter, priorityMedia, opaqueMedia, !!reference && !["child-playlist", "iframe-playlist", "alternate-playlist"].includes(reference.role) && !opaqueMedia);
      } catch (error) {
        if (requestTrace) requestTrace.guard = "filter-api-or-wiring-error";
        emitDiagnostic(details.tabId, details.frameId, "BODY_SNIFF", { decision: "unavailable",
          reason: String(error && error.name || "filter-creation-failed").slice(0, 64),
          resourceType: String(details.type || "unknown").slice(0, 24) });
      }
    }, { urls: ["http://*/*", "https://*/*"], types: ["xmlhttprequest", "other", "main_frame", "sub_frame", "media", "image"] }, ["blocking"]);
    browser.webRequest.onBeforeRequest.addListener(details => {
      if (details.tabId < 0) return;
      const frame = frames.get(frameKey(details.tabId, details.frameId)) ||
        Array.from(frames.values()).find(candidate => candidate.tabId === details.tabId && candidate.vidsrcSegmentTrace);
      try { traceVidSrcSegment(details, frame); } catch (_) { /* Leave playback alone if tracing fails. */ }
    }, { urls: ["https://citycyclingroutes.space/*", "https://currypastegrind.space/*"], types: ["media", "image"] }, ["blocking"]);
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
      providerId: "", vidsrcEndpointDiagnostics: false, hlsHookAt: 0, hlsHookHost: "", hlsHookPageLoadId: "",
      lastPlaySignalAt: 0, lastPlayerActivityAt: 0, playSignalCount: 0,
      hmacKeyPromise: null, hmacKeySetAt: 0, hmacKeyBase64: "", hmacComparisonActive: false, hmacExpiresAt: 0,
      hmacSuccessfulChildCount: 0, hmacStartedAt: 0, hmacClearTimer: 0, candidateOrigin: "", candidatePath: "",
      candidatePageLoadId: "", pageLoadId: "", bodyInspectionPageLoadId: "", verifiedMediaEvidence: new Map() });
    emitDiagnostic(tabId, frameId, "BODY_SNIFF", { decision: bodySniffAvailable ? "available" : "unavailable",
      reason: bodySniffAvailable ? "response-filter-listener-registered" : "filter-response-data-or-permission-missing" });
    if (takeBudget(diagnosticFrameCounts, tabId, MAX_FRAME_DIAGNOSTICS_PER_TAB))
      emitDiagnostic(tabId, frameId, "FRAME", { decision: "connected", reason: "content-script-port-open",
        origin: originOf(senderUrl), active: false });
    port.onMessage.addListener(message => {
      const frame = frames.get(key);
      if (!frame || frame.port !== port) return;
      if (message?.type === "PLAYER_INTERACTION" || message?.type === "PLAYER_ACTIVITY") {
        updateFramePageLoadId(frame, message.pageLoadId);
        frame.lastPlayerActivityAt = now();
        frame.playerActivityCount = Math.min((frame.playerActivityCount || 0) + 1, 999);
        emitDiagnostic(tabId, frameId, message.type, {
          decision: "observed", reason: message.type === "PLAYER_INTERACTION"
            ? "player-surface-interaction" : "jwplayer-lifecycle-event",
          pageLoadId: frame.pageLoadId || "unknown",
          activity: String(message.interaction || message.playerEvent || "unknown").slice(0, 32),
          playerState: String(message.playerState || "unknown").slice(0, 24),
          positionMs: Number.isFinite(Number(message.positionMs)) ? Math.round(Number(message.positionMs)) : -1,
          activityCount: frame.playerActivityCount
        });
        return;
      }
      if (message?.type === "HANDOFF_HMAC_KEY") {
        frame.vidsrcSegmentTrace = message.vidsrcSegmentTrace === true;
        frame.diagnosticsEnabled = message.diagnosticsEnabled === true;
        frame.providerId = /^[a-z0-9_-]{1,32}$/i.test(String(message.providerId || ""))
          ? String(message.providerId).toLowerCase() : "";
        frame.vidsrcEndpointDiagnostics = message.vidsrcEndpointDiagnostics === true;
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
        frame.diagnosticsEnabled = false;
        frame.hmacSuccessfulChildCount = 0;
        frame.hmacStartedAt = 0;
        if (frame.hmacClearTimer) clearTimeout(frame.hmacClearTimer);
        frame.hmacClearTimer = 0;
        emitDiagnostic(tabId, frameId, "HMAC_CONTEXT", { decision: "cleared", reason: "comparison-window-ended" });
        return;
      }
      if (message?.type === "MOVY_MEDIA_DURATION") {
        if (!/^(www\.)?movy\.sc$/i.test(hostOf(senderUrl))) return;
        const url = canonicalRequestUrl(message.url);
        const duration = Number(message.duration);
        if (!url || !Number.isFinite(duration) || duration <= 0) return;
        if (!frame.movyMediaDurations) frame.movyMediaDurations = new Map();
        frame.movyMediaDurations.set(url, duration);
        trim(frame.movyMediaDurations, 16);
        return;
      }
      if (message?.type === "MEDIA_ELEMENT_SOURCE") {
        const sourceUrl = String(message.url || "").slice(0, 8192);
        const parsed = canonicalRequestUrl(sourceUrl);
        updateFramePageLoadId(frame, message.pageLoadId);
        if (!parsed || !rememberMediaElementSource(key, parsed)) {
          emitDiagnostic(tabId, frameId, "MEDIA_SOURCE_HINT", { decision: "rejected", reason: "invalid-or-non-http-source" });
          return;
        }
        emitDiagnostic(tabId, frameId, "MEDIA_SOURCE_HINT", { decision: "observed", reason: "video-current-src",
          scheme: new URL(parsed).protocol.slice(0, -1), host: hostOf(parsed), pathSuffix: suffixOf(parsed), via: "video-element" });
        return;
      }
      if (message?.type === "HANDOFF_ATTEMPT") {
        frame.daddyAttemptSeq = Math.max(0, Number(message.sequence) || 0);
        frame.daddyHandoffId = /^[a-f0-9]{1,48}$/i.test(String(message.handoffId || "")) ? String(message.handoffId) : "";
        return;
      }
      if (message?.type === "DTV_MSE_PREFIX") {
        if (frame.providerId !== "daddylive" || !/^[a-f0-9]{64}$/.test(String(message.digest || ""))) return;
        void hmacTag(frame, message.digest).then(prefixTag => emitDiagnostic(tabId, frameId, "DTV_TRACE_MSE", {
          handoffId: /^[a-f0-9]{1,48}$/i.test(String(message.handoffId || "")) ? String(message.handoffId) : "", pageLoadId: message.pageLoadId || frame.pageLoadId, attemptSeq: Number(message.sequence) || 0,
          prefixTag, prefixBytes: 256, appendIndex: Number(message.appendIndex) || 0,
          mime: String(message.mime || "unknown").replace(/[^a-zA-Z0-9/;=., _-]/g, "").slice(0, 120)
        })).catch(() => {});
        return;
      }
      if (message?.type === "HLS_FRAGMENT_BUFFER_DIAGNOSTIC") {
        const parsed = canonicalRequestUrl(message.url);
        if (!parsed) return;
        const finalUrl = canonicalRequestUrl(message.finalUrl);
        void Promise.all([routeFingerprint(frame, parsed),
          finalUrl ? routeFingerprint(frame, finalUrl) : Promise.resolve("unavailable")])
          .then(([route, redirectRoute]) => emitDiagnostic(frame.tabId, frame.frameId, "HLS_FRAGMENT_BUFFER", {
            pageLoadId: frame.pageLoadId, decision: "observed", route, redirectRoute,
            host: hostOf(parsed), captureSide: "gecko-page",
            reason: "fragment=" + String(message.key).slice(0, 24) +
              ",track=" + String(message.track).slice(0, 12) +
              ",loaded=" + Number(message.bytes) + ",append=" + Number(message.appendBytes)
          })).catch(() => {});
        return;
      }
      if (message?.type === "HLSJS_LOAD_SOURCE") {
        const sourceUrl = String(message.url || "").slice(0, 8192);
        const parsed = canonicalRequestUrl(sourceUrl);
        updateFramePageLoadId(frame, message.pageLoadId);
        if (!parsed || !rememberHlsSource(key, parsed)) {
          emitDiagnostic(tabId, frameId, "HLSJS_SOURCE", { decision: "rejected", reason: "invalid-or-non-http-source",
            via: "hls-loadSource" });
          return;
        }
        const parsedUrl = new URL(parsed);
        frame.hlsHookAt = now();
        frame.hlsHookHost = parsedUrl.host.toLowerCase();
        frame.hlsHookPageLoadId = frame.pageLoadId || "";
        const queryKeys = Array.from(new Set(Array.from(parsedUrl.searchParams.keys()).slice(0, 12)
          .map(name => name.replace(/[^a-zA-Z0-9_.-]/g, "_").slice(0, 32)))).join(",") || "none";
        void routeFingerprint(frame, parsed).then(route => emitDiagnostic(tabId, frameId, "HLSJS_SOURCE", {
          decision: "observed", reason: "awaiting-matching-gecko-request", kind: "hls",
          scheme: parsedUrl.protocol.slice(0, -1), host: parsedUrl.host.toLowerCase().slice(0, 180),
          pathSuffix: suffixOf(parsed), route, queryKeys, via: "hls-loadSource"
        }));
        return;
      }
      if (message?.type === "MEDIA_PLAY_SIGNAL") {
        frame.lastPlaySignalAt = now();
        frame.playSignalCount = Math.min((frame.playSignalCount || 0) + 1, 999);
        emitDiagnostic(tabId, frameId, "MEDIA_PLAY_SIGNAL", {
          decision: "observed", reason: "html-media-play-event", pageLoadId: frame.pageLoadId || "unknown",
          trustedEvent: message.trustedEvent === true, playSignalCount: frame.playSignalCount,
          sourceScheme: String(message.sourceScheme || "unknown").slice(0, 16),
          sourceHost: String(message.sourceHost || "unknown").slice(0, 120),
          sourceSuffix: String(message.sourceSuffix || "unknown").slice(0, 24)
        });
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
      updateFramePageLoadId(frame, message.pageLoadId);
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
    try { port.postMessage({ type: "FRAME_CONTEXT", tabId, frameId }); } catch (_) {}
    port.onDisconnect.addListener(() => {
      for (const [requestId, trace] of daddyTraceRequests)
        if (trace.frame === frame) daddyTraceRequests.delete(requestId);
      if (frames.get(key)?.port === port) frames.delete(key);
      if (!Array.from(frames.values()).some(candidate => candidate.tabId === tabId)) {
        rawTraceCapturesByTab.delete(tabId);
        rawNetworkEventCounts.delete(`tab:${tabId}:request`);
        rawNetworkEventCounts.delete(`tab:${tabId}:response`);
        rawNetworkEventCounts.delete(`tab:${tabId}:error`);
      }
      bodyInspectionCounts.delete(key);
      opaqueMediaInspectionCounts.delete(key);
      lastCandidate.delete(key);
      mediaHosts.delete(key);
      hlsSources.delete(key);
      mediaElementSources.delete(key);
      recent.delete(key);
    });
  });

  browser.webRequest.onSendHeaders.addListener(details => {
    expire();
    const key = frameKey(details.tabId, details.frameId);
    const frame = frames.get(key);
    const vidsrcEndpoint = vidsrcEndpointAssociated(frame, details.url, details.type);
    const hlsReference = hlsReferenceMatchFor(frame, details.url);
    const pathHint = (() => {
      try { return /\.(m3u8|mpd|mp4|m4v|webm|mov|mp3|m4a|aac|ogg|opus)$/i.test(new URL(details.url).pathname); }
      catch (_) { return false; }
    })();
    const frameDocument = details.type === "main_frame" || details.type === "sub_frame";
    const internalRequest = (details.requestHeaders || []).some(header =>
      String(header.name || "").toLowerCase() === "x-ja-handoff" && String(header.value || "") === "1");
    // Keep a separate bounded trace for every request in an active playback
    // tab, including generic/extensionless and unattributed worker traffic.
    // This records metadata only and never reads or buffers response bodies.
    const daddyTrace = daddyTraceRequests.get(details.requestId);
    if (daddyTrace && !internalRequest) {
      const values = requestHeaderValues(details.requestHeaders);
      const names = ["cookie", "referer", "origin", "authorization", "user-agent"];
      void Promise.all([routeFingerprint(daddyTrace.frame, details.url), Promise.all(names.map(async name => {
        const value = (values.get(name) || []).join("\n");
        return value ? name + ":" + await hmacTag(daddyTrace.frame, value) : name + ":missing";
      }))]).then(([route, tags]) => emitDiagnostic(daddyTrace.frame.tabId, daddyTrace.frame.frameId, "DTV_TRACE_PAGE_REQUEST", {
        handoffId: daddyTrace.handoffId || "", pageLoadId: daddyTrace.frame.pageLoadId, attemptSeq: daddyTrace.sequence,
        requestId: String(details.requestId).slice(0, 40), route,
        headerPresence: names.map(name => name + ":" + values.has(name)).join(","), headerTags: tags.join(","),
        context: "page-observed-headers"
      })).catch(() => {});
    }
    const rawContext = !internalRequest ? rawNetworkContext(details) : null;
    if (rawContext && takeBudget(rawNetworkEventCounts,
        `${rawNetworkBudgetKey(details)}:request`,
        Number.isInteger(details.tabId) && details.tabId >= 0
          ? MAX_RAW_NETWORK_EVENTS_PER_TAB : MAX_RAW_NETWORK_EVENTS_UNATTRIBUTED)) {
      const requestHeaders = details.requestHeaders || [];
      const queryKeys = (() => {
        try { return Array.from(new Set(Array.from(new URL(details.url).searchParams.keys()).slice(0, 12)
          .map(name => name.replace(/[^a-zA-Z0-9_.-]/g, "_").slice(0, 32)))).join(",") || "none"; }
        catch (_) { return "unknown"; }
      })();
      const previousRawEntry = rawNetworkRequests.get(details.requestId);
      const rawEntry = { at: now(), context: rawContext || previousRawEntry && previousRawEntry.context,
        url: details.url, requestedUrl: previousRawEntry && previousRawEntry.requestedUrl || details.url,
        tabId: details.tabId, frameId: details.frameId,
        queryKeys, requestId: String(details.requestId || "na"), redirects: previousRawEntry && previousRawEntry.redirects || 0 };
      rawNetworkRequests.set(details.requestId, rawEntry);
      trim(rawNetworkRequests, MAX_RAW_NETWORK_PENDING);
      trim(rawNetworkEventCounts, 128);
      void emitRawNetworkDiagnostic(details, "RAW_NET_REQUEST", rawContext, {
        reason: "on-send-headers-all-request-types", status: "pending", contentType: "unknown",
        queryKeys, headerNames: Array.from(new Set(requestHeaders.map(header =>
          String(header.name || "").trim().toLowerCase().replace(/[^a-z0-9_.-]/g, "_").slice(0, 32))
          .filter(Boolean))).sort().join(",").slice(0, 360),
        cookiePresent: String(requestHeaderValues(requestHeaders).has("cookie")),
        authorizationPresent: String(requestHeaderValues(requestHeaders).has("authorization"))
      });
    }
    if (!internalRequest && !pathHint && !likelyMediaRequest(details, frame) && !frameDocument && !vidsrcEndpoint) return;
    const diagnostic = takeBudget(diagnosticRequestCounts, details.tabId, MAX_DIAGNOSTIC_REQUESTS_PER_TAB);
    const hlsRouteMatchReason = !hlsReference && hasRecentHlsReferences(frame) && likelyMediaRequest(details, frame)
      ? hlsReferenceMatchReason(frame, details.url) : "";
    const hlsRouteDiagnostic = (!!hlsReference || !!hlsRouteMatchReason) &&
      takeBudget(hlsRouteDiagnosticCounts, details.tabId, MAX_HLS_ROUTE_DIAGNOSTICS_PER_TAB);
    if (internalRequest) {
      const previousExecutor = executorRequests.get(details.requestId);
      const executorEntry = {
        at: now(), key, tabId: details.tabId, frameId: details.frameId,
        requestedUrl: previousExecutor && previousExecutor.key === key ? previousExecutor.requestedUrl : details.url,
        redirects: previousExecutor && previousExecutor.key === key ? previousExecutor.redirects || 0 : 0,
        redirectHost: previousExecutor && previousExecutor.key === key ? previousExecutor.redirectHost || "none" : "none"
      };
      executorRequests.set(details.requestId, executorEntry);
      trim(executorRequests, MAX_PENDING);
      // GeckoWebExecutor requests may have tabId=-1. Keep a shared bounded budget
      // for those requests instead of silently skipping the wire-header capture.
      if (takeBudget(exoWireRequestCounts, details.tabId, MAX_EXO_WIRE_REQUESTS_PER_TAB)) {
        void emitExecutorWireRequest(details, key, frame, executorEntry);
      }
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
      redirects: 0, hlsJsMatchMode: consumeHlsSource(key, details.url),
      vidsrcEndpoint,
      hlsRouteDiagnostic: hlsRouteDiagnostic || !!(previous && previous.key === key && previous.hlsRouteDiagnostic),
      hlsReferenceRole: hlsReference && hlsReference.role || previous && previous.hlsReferenceRole || "",
      hlsReferenceUrl: hlsReference && hlsReference.url || previous && previous.hlsReferenceUrl || "",
      hlsRouteMatchMode: hlsReference && hlsReference.matchMode || previous && previous.hlsRouteMatchMode || "",
      hlsRouteMatchReason: hlsRouteMatchReason || previous && previous.hlsRouteMatchReason || "",
      playSignalAt: frame && frame.lastPlaySignalAt || 0,
      reportedMediaElementSource: isReportedMediaElementSource(key, details.url) ||
        !!(previous && previous.key === key && previous.reportedMediaElementSource),
      tabId: details.tabId, frameId: details.frameId, diagnostic
    };
    if (diagnostic) emitRequestDiagnostic(entry, "REQ_SEEN", {
      decision: frame ? "observed" : "no-frame-port", reason: frame ? (pathHint ? "media-url-extension" :
        (hlsReferenceFor(frame, details.url) ? "referenced-by-observed-hls-playlist" :
          (configSourceFor(frame, details.url) ? "referenced-by-player-source-config" : "media-like-request-type"))) : "frame-not-connected",
      host: hostOf(details.url), pathSuffix: suffixOf(details.url), resourceType: String(details.type || "unknown").slice(0, 24),
      status: "pending", contentType: "unknown", fromCache: "unknown"
    }, details.url);
    if (entry.hlsRouteMatchMode) {
      void requestCredentialContext(frame, entry.headers).then(credentials => emitHlsRouteDiagnostic(entry, "HLS_CHILD_REQUEST", {
        decision: "observed", reason: entry.hlsRouteMatchMode === "same-origin-basename"
          ? "same-origin-basename-route-match" : "url-matched-to-page-playlist-reference",
        host: hostOf(details.url), pathSuffix: suffixOf(details.url), ...credentials,
        queryKeys: (() => { try { return Array.from(new Set(Array.from(new URL(details.url).searchParams.keys()).slice(0, 12)
          .map(name => name.replace(/[^a-zA-Z0-9_.-]/g, "_").slice(0, 32)))).join(",") || "none"; } catch (_) { return "unknown"; } })()
      }, details.url));
    } else if (hlsRouteMatchReason) {
      void requestCredentialContext(frame, entry.headers).then(credentials => emitHlsRouteDiagnostic(entry, "HLS_ROUTE_MATCH", {
        decision: "unmatched", reason: hlsRouteMatchReason,
        host: hostOf(details.url), pathSuffix: suffixOf(details.url), ...credentials,
        resourceType: String(details.type || "unknown").slice(0, 24)
      }, details.url));
    }
    if (details.tabId < 0 || (!frame && !frameDocument)) return;
    if (previous && previous.key === key) {
      entry.redirects = previous.redirects || 0;
      entry.hlsJsMatchMode = entry.hlsJsMatchMode || previous.hlsJsMatchMode || "";
      entry.playSignalAt = entry.playSignalAt || previous.playSignalAt || 0;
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
    const rawEntry = rawNetworkRequests.get(details.requestId);
    if (rawEntry && rawEntry.context) {
      rawEntry.redirects = Math.min((rawEntry.redirects || 0) + 1, 12);
      rawEntry.at = now();
      const frame = rawEntry.context.frame;
      const ambiguous = rawEntry.context.attribution === "ambiguous-active-frames";
      const fingerprint = ambiguous ? Promise.resolve(["ambiguous", "ambiguous"])
        : Promise.all([routeFingerprint(frame, details.url), routeFingerprint(frame, details.redirectUrl)]);
      void fingerprint.then(([route, redirectRoute]) => emitDiagnostic(frame?.tabId ?? -1, frame?.frameId ?? -1, "RAW_NET_REDIRECT", {
          decision: "redirected", reason: "webrequest-before-redirect",
          requestId: String(details.requestId || "na").slice(0, 80),
          requestTabId: Number.isInteger(details.tabId) ? details.tabId : -1,
          requestFrameId: Number.isInteger(details.frameId) ? details.frameId : -1,
          attribution: rawEntry.context.attribution, activeFrameCandidates: rawEntry.context.candidateCount,
          captureSide: "gecko-page-raw", fingerprintType: ambiguous || route === "unavailable" || route === "ambiguous"
            ? "unavailable" : "ephemeral-hmac-canonical-path", route, redirectRoute,
          host: hostOf(details.url), redirectHost: hostOf(details.redirectUrl),
          pathSuffix: suffixOf(details.url), resourceType: String(details.type || "unknown").slice(0, 24),
          status: Number(details.statusCode) || 0, redirects: rawEntry.redirects
        }));
    }
    const executorItem = executorRequests.get(details.requestId);
    if (executorItem && executorItem.key === frameKey(details.tabId, details.frameId)) {
      executorItem.redirects = Math.min((executorItem.redirects || 0) + 1, 12);
      executorItem.redirectHost = hostOf(details.redirectUrl);
      executorItem.at = now();
      if (takeBudget(exoWireRequestCounts, details.tabId, MAX_EXO_WIRE_REQUESTS_PER_TAB)) {
        const frame = frames.get(executorItem.key);
        void Promise.all([routeFingerprint(frame, details.url), routeFingerprint(frame, executorItem.requestedUrl),
          routeFingerprint(frame, details.redirectUrl)]).then(([route, requestedRoute, candidateRoute]) => emitDiagnostic(
          details.tabId, details.frameId, "EXO_WIRE_REDIRECT", {
            decision: "redirected", reason: "executor-request-redirect",
            captureSide: "gecko-executor", attribution: "known-handoff-marker",
            fingerprintType: "ephemeral-hmac-canonical-path",
            requestId: String(details.requestId || "na").slice(0, 80),
            host: hostOf(details.url), route, requestedRoute,
            candidateRoute, candidateHost: hostOf(details.redirectUrl),
            redirects: String(executorItem.redirects)
          }
        ));
      }
    }
    const item = requests.get(details.requestId);
    if (!item || item.key !== frameKey(details.tabId, details.frameId)) return;
    item.redirects = Math.min((item.redirects || 0) + 1, 12);
    item.at = now();
  }, { urls: ["http://*/*", "https://*/*"] });

  browser.webRequest.onHeadersReceived.addListener(details => {
    const daddyTrace = daddyTraceRequests.get(details.requestId);
    if (daddyTrace) {
      const headers = details.responseHeaders || [];
      const contentType = headers.find(h => String(h.name).toLowerCase() === "content-type")?.value || "unknown";
      const location = headers.find(h => String(h.name).toLowerCase() === "content-location")?.value;
      let locationUrl = "";
      try { if (location) locationUrl = new URL(location, details.url).href; } catch (_) {}
      void Promise.all([routeFingerprint(daddyTrace.frame, details.url),
        locationUrl ? routeFingerprint(daddyTrace.frame, locationUrl) : Promise.resolve("none")])
        .then(([route, locationRoute]) => emitDiagnostic(daddyTrace.frame.tabId, daddyTrace.frame.frameId, "DTV_TRACE_PAGE_RESPONSE", {
          handoffId: daddyTrace.handoffId || "", pageLoadId: daddyTrace.frame.pageLoadId, attemptSeq: daddyTrace.sequence,
          requestId: String(details.requestId).slice(0, 40), route, status: Number(details.statusCode) || 0,
          contentType: String(contentType).split(";")[0].replace(/[^a-zA-Z0-9/+.\-_]/g, "").slice(0, 80),
          locationRoute, redirected: String(Number(details.statusCode) >= 300 && Number(details.statusCode) < 400)
        })).catch(() => {});
    }
    const rawEntry = rawNetworkRequests.get(details.requestId);
    let rawContext = rawEntry && rawEntry.context;
    const isExecutorRequest = executorRequests.has(details.requestId);
    if (!rawContext && !isExecutorRequest) rawContext = rawNetworkContext(details);
    if (!isExecutorRequest && rawContext && takeBudget(rawNetworkEventCounts,
        `${rawNetworkBudgetKey(details)}:response`,
        Number.isInteger(details.tabId) && details.tabId >= 0
          ? MAX_RAW_NETWORK_EVENTS_PER_TAB : MAX_RAW_NETWORK_EVENTS_UNATTRIBUTED)) {
      const responseHeaders = details.responseHeaders || [];
      const contentType = responseHeaders.find(header => String(header.name || "").toLowerCase() === "content-type")?.value || "";
      const contentEncoding = responseHeaders.find(header => String(header.name || "").toLowerCase() === "content-encoding")?.value || "";
      const status = Number(details.statusCode) || 0;
      const totalBytes = responseTotalBytes(responseHeaders, status);
      void emitRawNetworkDiagnostic(details, "RAW_NET_RESPONSE", rawContext, {
        reason: rawEntry ? "matched-request-id" : "response-without-raw-request-record",
        queryKeys: rawEntry?.queryKeys || "unknown",
        status, contentType: String(contentType).split(";")[0].slice(0, 80),
        responseContentEncoding: String(contentEncoding).split(",")[0].trim().slice(0, 40) || "identity-or-missing",
        responseContentLength: totalBytes == null ? "unknown" : String(totalBytes),
        fromCache: typeof details.fromCache === "boolean" ? String(details.fromCache) : "unknown",
        redirects: rawEntry ? rawEntry.redirects || 0 : "unknown"
      });
      if (status < 300 || status >= 400) rawNetworkRequests.delete(details.requestId);
    }
    const executorKey = frameKey(details.tabId, details.frameId);
    const executorItem = executorRequests.get(details.requestId);
    if (executorItem && executorItem.key === executorKey) {
      const status = Number(details.statusCode) || 0;
      void emitExecutorWireResponse(details, executorItem);
      executorItem.at = now();
      if (status < 300 || status >= 400) executorRequests.delete(details.requestId);
      return;
    }
    const item = requests.get(details.requestId);
    if (!item || item.key !== frameKey(details.tabId, details.frameId)) {
      const frame = frames.get(frameKey(details.tabId, details.frameId));
      emitVidSrcEndpointDiagnostic(details, null, frame, Number(details.statusCode) || 0, details.responseHeaders || []);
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
    const responseHeaders = details.responseHeaders || [];
    const contentTypeHeader = responseHeaders.find(h => String(h.name).toLowerCase() === "content-type");
    const contentType = contentTypeHeader && contentTypeHeader.value || "";
    const contentEncoding = responseHeaders.find(h => String(h.name).toLowerCase() === "content-encoding")?.value || "";
    const status = Number(details.statusCode) || 0;
    const totalBytes = responseTotalBytes(responseHeaders, status);
    emitVidSrcEndpointDiagnostic(details, item, frames.get(item.key), status, responseHeaders);
    item.statusCode = status;
    item.responseContext = responseContext(details.responseHeaders);
    emitRequestDiagnostic(item, "REQ_RESPONSE", { decision: "received", reason: status >= 300 && status < 400 ? "redirect-response" : "final-response",
      host: hostOf(details.url), pathSuffix: suffixOf(details.url), resourceType: String(item.type || "unknown").slice(0, 24),
      status, contentType: String(contentType).split(";")[0].slice(0, 80),
      responseContentEncoding: String(contentEncoding).split(",")[0].trim().slice(0, 40) || "identity-or-missing",
      responseContentLength: totalBytes == null ? "unknown" : String(totalBytes),
      fromCache: typeof details.fromCache === "boolean" ? String(details.fromCache) : "unknown" }, details.url);
    void requestCredentialContext(frames.get(item.key), item.headers).then(credentials => emitHlsRouteDiagnostic(
      item, item.hlsRouteMatchMode ? "HLS_CHILD_RESPONSE" : "HLS_ROUTE_UNMATCHED_RESPONSE", {
        decision: status >= 200 && status < 300 ? "success" : status >= 400 ? "failure" : "response",
        reason: item.hlsRouteMatchMode
          ? (status >= 400 ? "page-player-child-request-failed" : "page-player-child-request-response")
          : (item.hlsRouteMatchReason || "no-confirmed-playlist-path-match"),
        host: hostOf(details.url), pathSuffix: suffixOf(details.url), status,
        contentType: String(contentType).split(";")[0].slice(0, 80),
        responseContentEncoding: String(contentEncoding).split(",")[0].trim().slice(0, 40) || "identity-or-missing",
        responseContentLength: totalBytes == null ? "unknown" : String(totalBytes),
        fromCache: typeof details.fromCache === "boolean" ? String(details.fromCache) : "unknown",
        redirects: String(item.redirects || 0), ...credentials
      }, details.url
    ));
    if (status === 200 || status === 206) emitHlsRouteObservation(item, details.url, status);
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
    const requestMethod = String(item.method || "GET").toUpperCase();
    let classification = classify(details.url, contentType, item.type, item.headers,
      reportedPlayerSource && [200, 206].includes(status), manifestReference?.role || "",
      item.hlsJsMatchMode, [200, 206].includes(status), requestMethod === "GET");
    if (item.hlsJsMatchMode && (status < 200 || status >= 300 || requestMethod !== "GET")) {
      emitRequestDiagnostic(item, "HANDOFF_INELIGIBLE", { decision: "not-eligible",
        reason: "hlsjs-source-response-not-successful-get", kind: "hls", method: item.method,
        host: hostOf(details.url), pathSuffix: suffixOf(details.url), status });
    }
    if (classification.kind === "progressive") {
      const mediaType = String(contentType).split(";")[0].trim().toLowerCase();
      let path = "";
      try { path = new URL(details.url).pathname.toLowerCase(); } catch (_) {}
      const isMp4 = /\.(mp4|m4v)$/i.test(path) || /^(video\/mp4|video\/x-m4v)$/.test(mediaType);
      const invalidType = /^(text\/|image\/|application\/(json|javascript|xml))/.test(mediaType);
      const rejection = ![200, 206].includes(status) ? "progressive-response-status-not-playable"
        : invalidType ? "progressive-response-content-type-not-media"
        : isMp4 && totalBytes != null && totalBytes < MIN_PROGRESSIVE_MP4_BYTES
          ? "progressive-mp4-total-size-under-1mib" : "";
      if (rejection) classification = { kind: null, rule: "progressive-response-validation", reason: rejection };
    }
    emitRequestDiagnostic(item, "CLASSIFY", { decision: classification.kind || "reject", kind: classification.kind || "none",
      reason: classification.reason, rule: classification.rule, host: hostOf(details.url), pathSuffix: suffixOf(details.url),
      status, contentType: String(contentType).split(";")[0].slice(0, 80),
      responseBytesTotal: totalBytes == null ? "unknown" : totalBytes,
      fromCache: typeof details.fromCache === "boolean" ? String(details.fromCache) : "unknown",
      via: item.hlsJsMatchMode ? "hls-loadSource" : "webRequest" }, details.url);
    if (!classification.kind) return;
    if (["hls", "dash"].includes(classification.kind) && (status < 200 || status >= 300)) {
      emitRequestDiagnostic(item, "CANDIDATE_SKIPPED", { decision: "skip",
        reason: "manifest-response-not-successful", kind: classification.kind,
        host: hostOf(details.url), pathSuffix: suffixOf(details.url), status });
      return;
    }
    if (classification.rule === "observed-player-source-request") {
      emitRequestDiagnostic(item, "MEDIA_SOURCE_MATCH", { decision: "accepted", reason: classification.reason,
        rule: classification.rule, via: item.reportedMediaElementSource || isReportedMediaElementSource(item.key, details.url)
          ? "video-current-src" : "player-config-source",
        host: hostOf(details.url), pathSuffix: suffixOf(details.url), status,
        resourceType: String(item.type || "unknown").slice(0, 24) });
    }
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
      mimeType: classification.kind === "hls" && item.hlsJsMatchMode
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
      detectionVia: item.hlsJsMatchMode ? "hlsjs-loadSource" : "webRequest",
      hlsSourceMatch: item.hlsJsMatchMode || "none",
      capturePhase: item.playSignalAt > 0 && now() - item.playSignalAt <= 30000
        ? "after-play-signal" : "pre-play-signal",
      ...item.responseContext,
      responseStatus: status
    };
    const queued = { at: now(), data, diagnostic: item.diagnostic, tabId: item.tabId, frameId: item.frameId };
    const result = sendCandidate(item.key, queued);
    if (!result.sent) {
      emitRequestDiagnostic(queued, "CANDIDATE_QUEUED", { decision: "queued", reason: result.reason,
        kind: classification.kind, host: hostOf(details.url), capturePhase: data.capturePhase,
        detectionVia: data.detectionVia, hlsSourceMatch: data.hlsSourceMatch });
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

  browser.webRequest.onCompleted.addListener(details => {
    executorRequests.delete(details.requestId);
    rawNetworkRequests.delete(details.requestId);
  }, { urls: ["http://*/*", "https://*/*"] });

  if (browser.webRequest.onErrorOccurred?.addListener) {
    browser.webRequest.onErrorOccurred.addListener(details => {
      const rawEntry = rawNetworkRequests.get(details.requestId);
      if (rawEntry && rawEntry.context && takeBudget(rawNetworkEventCounts,
          `${rawNetworkBudgetKey(details)}:error`,
          Number.isInteger(details.tabId) && details.tabId >= 0
            ? MAX_RAW_NETWORK_EVENTS_PER_TAB : MAX_RAW_NETWORK_EVENTS_UNATTRIBUTED)) {
        void emitRawNetworkDiagnostic(details, "RAW_NET_ERROR", rawEntry.context, {
          decision: "network-error", reason: String(details.error || "webrequest-error").slice(0, 80),
          status: 0, redirects: rawEntry.redirects || 0
        });
      }
      rawNetworkRequests.delete(details.requestId);
      const item = requests.get(details.requestId);
      if (item && item.key === frameKey(details.tabId, details.frameId)) {
        emitVidSrcEndpointDiagnostic(details, item, frames.get(item.key), 0, [], "network-error");
      }
      requests.delete(details.requestId);
      requestBodies.delete(details.requestId);
      executorRequests.delete(details.requestId);
    }, { urls: ["http://*/*", "https://*/*"] });
  }
})();
