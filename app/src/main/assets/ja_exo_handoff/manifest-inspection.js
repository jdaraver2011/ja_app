/* Passive HLS structure inspection. Never returns URLs, tokens or key material. */
(function (root) {
  'use strict';
  function inspect(text, baseUrl, truncated = false) {
    const lines = String(text || '').slice(0, 256 * 1024).split(/\r?\n/).slice(0, 4096);
    if ((lines[0] || '').replace(/^\uFEFF/, '').trim() !== '#EXTM3U') return null;
    let sequence = null, segments = 0, variants = 0, relative = 0, opaque = 0;
    let ranges = 0, maps = 0, keys = 0, discontinuities = 0, pendingVariant = false;
    const methods = new Set(), hosts = new Set();
    for (const raw of lines.slice(1)) {
      const line = raw.trim();
      if (!line) continue;
      if (line.startsWith('#')) {
        let match;
        if ((match = /^#EXT-X-MEDIA-SEQUENCE:(\d+)$/i.exec(line))) {
          const n = Number(match[1]); if (Number.isSafeInteger(n)) sequence = n;
        } else if (/^#EXT-X-STREAM-INF:/i.test(line)) pendingVariant = true;
        else if (/^#EXT-X-BYTERANGE:/i.test(line)) ranges++;
        else if (/^#EXT-X-MAP:/i.test(line)) maps++;
        else if (/^#EXT-X-(?:SESSION-)?KEY:/i.test(line)) {
          keys++;
          match = /(?:^|[:,])\s*METHOD=([A-Z0-9-]{1,32})(?:,|$)/i.exec(line);
          if (match) methods.add(match[1].toUpperCase());
        } else if (/^#EXT-X-DISCONTINUITY$/i.test(line)) discontinuities++;
        continue;
      }
      if (pendingVariant) { variants++; pendingVariant = false; continue; }
      segments++;
      const isRelative = !/^(?:[a-z][a-z0-9+.-]*:|\/\/)/i.test(line);
      if (isRelative) relative++;
      // Shape only. Long URL-safe names can also be legitimate HLS references.
      if (isRelative && /^[A-Za-z0-9_-]{96,4096}$/.test(line)) opaque++;
      try {
        const uri = new URL(line, baseUrl);
        if (/^https?:$/.test(uri.protocol) && hosts.size < 32) hosts.add(uri.origin);
      } catch (_) {}
    }
    return { sequence, segments, variants, relative, opaque, ranges, maps, keys,
      discontinuities, methods: Array.from(methods).sort().join(',') || 'none',
      originCount: hosts.size, truncated: !!truncated || lines.length >= 4096 };
  }
  const api = { inspect };
  if (typeof module !== 'undefined' && module.exports) module.exports = api;
  else root.JaManifestInspection = api;
})(globalThis);
