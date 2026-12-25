const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const listeners = {};
const beforeRequests = [];
const filters = new Map();
const browser = {
  runtime: {
    onConnect: { addListener(fn) { listeners.connect = fn; } }
  },
  webRequest: {
    onBeforeRequest: { addListener(fn) { beforeRequests.push(fn); } },
    filterResponseData(id) { const filter = { write() {}, close() {}, disconnect() {} }; filters.set(id, filter); return filter; },
    onSendHeaders: { addListener(fn) { listeners.sendHeaders = fn; } },
    onBeforeRedirect: { addListener(fn) { listeners.redirect = fn; } },
    onHeadersReceived: { addListener(fn) { listeners.headersReceived = fn; } },
    onResponseStarted: { addListener(fn) { listeners.responseStarted = fn; } },
    onCompleted: { addListener(fn) { listeners.completed = fn; } }
  }
};

vm.runInNewContext(fs.readFileSync('app/src/main/assets/ja_exo_handoff/background.js', 'utf8'), { browser, URL, Date, Map, Set, Array, Number, String, TextEncoder, TextDecoder });

const posted = [];
const incoming = [];
const disconnected = [];
const port = {
  name: 'ja-exo-frame',
  sender: { tab: { id: 7 }, frameId: 3 },
  onMessage: { addListener(fn) { incoming.push(fn); } },
  onDisconnect: { addListener(fn) { disconnected.push(fn); } },
  postMessage(message) { posted.push(message); }
};

listeners.connect(port);
incoming[0]({ type: 'FRAME_STATE', active: true });

function request(requestId, url, type, requestHeaders, method = 'GET') {
  listeners.sendHeaders({ tabId: 7, frameId: 3, requestId, url, type, requestHeaders, method });
}
function response(requestId, url, statusCode, contentType, extraHeaders = []) {
  listeners.headersReceived({ tabId: 7, frameId: 3, requestId, url, statusCode,
    responseHeaders: [{ name: 'Content-Type', value: contentType }, ...extraHeaders] });
  listeners.responseStarted({ tabId: 7, frameId: 3, requestId, url, statusCode, fromCache: false });
}

const manifestHeaders = [
  { name: 'User-Agent', value: 'Captured browser UA' },
  { name: 'Referer', value: 'https://embed.example/watch' },
  { name: 'Origin', value: 'https://embed.example' },
  { name: 'Cookie', value: 'sid=private' },
  { name: 'Authorization', value: 'Bearer private' },
  { name: 'Sec-Fetch-Site', value: 'cross-site' },
  { name: 'Sec-Fetch-Mode', value: 'cors' },
  { name: 'Sec-Fetch-Dest', value: 'empty' },
  { name: 'Sec-WebSocket-Key', value: 'not-for-http' },
  { name: 'Range', value: 'bytes=0-' }
];

request('redirected', 'https://start.example/master.m3u8', 'xmlhttprequest', manifestHeaders);
response('redirected', 'https://start.example/master.m3u8', 302, 'text/html');
listeners.redirect({ tabId: 7, frameId: 3, requestId: 'redirected',
  url: 'https://start.example/master.m3u8', redirectUrl: 'https://cdn.example/master.m3u8' });
request('redirected', 'https://cdn.example/master.m3u8', 'xmlhttprequest', manifestHeaders);
response('redirected', 'https://cdn.example/master.m3u8', 200, 'application/vnd.apple.mpegurl', [
  { name: 'Content-Encoding', value: 'br' },
  { name: 'Accept-Ranges', value: 'bytes' }
]);

let candidate = posted.find(message => message.type === 'STREAM_CANDIDATE');
assert.ok(candidate, 'captures a successful final HLS manifest response');
assert.equal(candidate.url, 'https://cdn.example/master.m3u8');
assert.equal(candidate.responseStatus, 200);
assert.equal(candidate.redirectCount, 1);
assert.equal(candidate.requestMethod, 'GET');
assert.equal(candidate.requestType, 'xmlhttprequest');
assert.equal(candidate.responseContentEncoding, 'br');
assert.equal(candidate.responseAcceptRanges, 'bytes');
let candidateHeaders = JSON.parse(candidate.headersJson);
assert.deepEqual(Array.from(candidateHeaders, header => header.name), [
  'User-Agent', 'Referer', 'Origin', 'Cookie', 'Authorization', 'Sec-Fetch-Site', 'Sec-Fetch-Mode', 'Sec-Fetch-Dest'
]);
assert.equal(candidateHeaders.some(header => header.name.toLowerCase() === 'sec-websocket-key'), false);
assert.equal(candidateHeaders.some(header => header.name.toLowerCase() === 'range'), false);

request('segment', 'https://segments.example/part-01.ts?token=private', 'media', [
  { name: 'User-Agent', value: 'Captured browser UA' },
  { name: 'Referer', value: 'https://embed.example/watch' },
  { name: 'Cookie', value: 'cdn=private' },
  { name: 'X-Stream-Token', value: 'private-token' },
  { name: 'Sec-Fetch-Site', value: 'cross-site' },
  { name: 'Range', value: 'bytes=10-' }
]);
response('segment', 'https://segments.example/part-01.ts?token=private', 206, 'video/mp2t');

request('manifest-next', 'https://cdn.example/master.m3u8', 'xmlhttprequest', manifestHeaders);
response('manifest-next', 'https://cdn.example/master.m3u8', 200, 'application/vnd.apple.mpegurl');
candidate = posted.filter(message => message.type === 'STREAM_CANDIDATE').at(-1);
const candidateHostHeaders = JSON.parse(candidate.hostHeadersJson);
assert.ok(candidateHostHeaders.some(entry => entry.host === 'segments.example'), 'keeps segment-server headers by host');
assert.ok(candidateHostHeaders.some(entry => entry.origin === 'https://segments.example'), 'keeps the exact segment-server origin');
const segmentHeaders = candidateHostHeaders.find(entry => entry.host === 'segments.example').headers;
assert.ok(segmentHeaders.some(header => header.name === 'X-Stream-Token'));
assert.ok(segmentHeaders.some(header => header.name === 'Sec-Fetch-Site'));
assert.ok(segmentHeaders.some(header => header.name === 'User-Agent'), 'keeps per-origin user-agent context');
assert.equal(segmentHeaders.some(header => header.name.toLowerCase() === 'range'), false);

request('http-segment', 'http://segments.example/legacy.ts', 'media', [
  { name: 'User-Agent', value: 'Legacy browser UA' },
  { name: 'Referer', value: 'http://embed.example/watch' }
]);
response('http-segment', 'http://segments.example/legacy.ts', 200, 'video/mp2t');
request('manifest-after-http', 'https://cdn.example/master.m3u8', 'xmlhttprequest', manifestHeaders);
response('manifest-after-http', 'https://cdn.example/master.m3u8', 200, 'application/vnd.apple.mpegurl');
candidate = posted.filter(message => message.type === 'STREAM_CANDIDATE').at(-1);
const originProfiles = JSON.parse(candidate.hostHeadersJson).filter(entry => entry.host === 'segments.example');
assert.ok(originProfiles.some(entry => entry.origin === 'https://segments.example'), 'preserves HTTPS profile');
assert.ok(originProfiles.some(entry => entry.origin === 'http://segments.example'), 'keeps HTTP separate from HTTPS');

const candidatesBeforePost = posted.filter(message => message.type === 'STREAM_CANDIDATE').length;
request('post-manifest', 'https://post.example/live.m3u8', 'xmlhttprequest', manifestHeaders, 'POST');
response('post-manifest', 'https://post.example/live.m3u8', 200, 'application/vnd.apple.mpegurl');
assert.equal(posted.filter(message => message.type === 'STREAM_CANDIDATE').length, candidatesBeforePost,
  'does not hand off a POST manifest that Exo request path cannot replay');

// The early path should still recognize an HLS.js source before the video
// receives a play event, even if the player refreshes its signed query values.
incoming[0]({ type: 'HLSJS_LOAD_SOURCE', url: 'https://early.example/master.m3u8?token=setup', pageLoadId: 'preplay' });
request('early-hls-source', 'https://early.example/master.m3u8?token=refreshed', 'xmlhttprequest', manifestHeaders);
response('early-hls-source', 'https://early.example/master.m3u8?token=refreshed', 200,
  'application/octet-stream');
candidate = posted.filter(message => message.type === 'STREAM_CANDIDATE').at(-1);
assert.equal(candidate.url, 'https://early.example/master.m3u8?token=refreshed');
assert.equal(candidate.detectionVia, 'hlsjs-loadSource');
assert.equal(candidate.hlsSourceMatch, 'same-origin-path-query-variant');
assert.equal(candidate.capturePhase, 'pre-play-signal');

// The fallback path remains observable when a user starts playback inside Gecko.
incoming[0]({ type: 'MEDIA_PLAY_SIGNAL', pageLoadId: 'after-play', trustedEvent: true,
  sourceScheme: 'blob', sourceHost: 'unknown', sourceSuffix: '<no-extension>' });
request('play-triggered-hls', 'https://click.example/master.m3u8', 'xmlhttprequest', manifestHeaders);
response('play-triggered-hls', 'https://click.example/master.m3u8', 200, 'application/vnd.apple.mpegurl');
candidate = posted.filter(message => message.type === 'STREAM_CANDIDATE').at(-1);
assert.equal(candidate.capturePhase, 'after-play-signal');
assert.equal(candidate.detectionVia, 'webRequest');

request('plain-http', 'http://legacy.example/live.m3u8', 'xmlhttprequest', [
  { name: 'User-Agent', value: 'Captured browser UA' },
  { name: 'Referer', value: 'http://embed.example/watch' },
  { name: 'Origin', value: 'http://embed.example' }
]);
response('plain-http', 'http://legacy.example/live.m3u8', 200, 'application/vnd.apple.mpegurl');
candidate = posted.filter(message => message.type === 'STREAM_CANDIDATE').at(-1);
assert.ok(candidate, 'captures a successful plain HTTP HLS manifest');
assert.equal(candidate.kind, 'hls');
assert.equal(candidate.url, 'http://legacy.example/live.m3u8');
assert.equal(JSON.parse(candidate.headersJson)[0].name, 'User-Agent');

console.log('Stream handoff capture tests passed.');

// VidRock must wait for a confirmed response before taking over playback.
const vidRockPosted = [];
const vidRockPort = {
  name: 'ja-exo-frame', sender: { tab: { id: 8 }, frameId: 3, url: 'https://vidrock.net/watch' },
  onMessage: { addListener(fn) { this.receive = fn; } },
  onDisconnect: { addListener() {} },
  postMessage(message) { vidRockPosted.push(message); }
};
listeners.connect(vidRockPort);
vidRockPort.onMessage.receive({ type: 'FRAME_STATE', active: true });
const opaque = { tabId: 8, frameId: 3, requestId: 'unconfirmed',
  url: 'https://cdn.example/unknown', type: 'xmlhttprequest', method: 'GET' };
for (const listener of beforeRequests) listener(opaque);
const filter = filters.get('unconfirmed');
assert.ok(filter, 'inspects the response body');
filter.ondata({ data: new TextEncoder().encode('#EXTM3U\\n#EXT-X-ENDLIST\\n').buffer });
filter.onstop();
assert.equal(vidRockPosted.filter(m => m.type === 'STREAM_CANDIDATE').length, 0,
  'does not forward a manifest without a confirmed response');
listeners.sendHeaders({ ...opaque, requestId: 'confirmed', requestHeaders: manifestHeaders });
listeners.headersReceived({ ...opaque, requestId: 'confirmed', statusCode: 200,
  responseHeaders: [{ name: 'Content-Type', value: 'application/vnd.apple.mpegurl' }] });
assert.ok(vidRockPosted.some(m => m.type === 'STREAM_CANDIDATE' && m.responseStatus === 200),
  'forwards the confirmed manifest with its request context');
