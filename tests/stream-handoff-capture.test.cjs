const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const listeners = {};
const browser = {
  runtime: {
    onConnect: { addListener(fn) { listeners.connect = fn; } }
  },
  webRequest: {
    onSendHeaders: { addListener(fn) { listeners.sendHeaders = fn; } },
    onBeforeRedirect: { addListener(fn) { listeners.redirect = fn; } },
    onHeadersReceived: { addListener(fn) { listeners.headersReceived = fn; } },
    onResponseStarted: { addListener(fn) { listeners.responseStarted = fn; } }
  }
};

vm.runInNewContext(fs.readFileSync('app/src/main/assets/ja_exo_handoff/background.js', 'utf8'), { browser, URL, Date, Map, Set, Array, Number, String });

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

function request(requestId, url, type, requestHeaders) {
  listeners.sendHeaders({ tabId: 7, frameId: 3, requestId, url, type, requestHeaders });
}
function response(requestId, url, statusCode, contentType) {
  listeners.headersReceived({ tabId: 7, frameId: 3, requestId, url, statusCode,
    responseHeaders: [{ name: 'Content-Type', value: contentType }] });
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
response('redirected', 'https://cdn.example/master.m3u8', 200, 'application/vnd.apple.mpegurl');

let candidate = posted.find(message => message.type === 'STREAM_CANDIDATE');
assert.ok(candidate, 'captures a successful final HLS manifest response');
assert.equal(candidate.url, 'https://cdn.example/master.m3u8');
assert.equal(candidate.responseStatus, 200);
assert.equal(candidate.redirectCount, 1);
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
const segmentHeaders = candidateHostHeaders.find(entry => entry.host === 'segments.example').headers;
assert.ok(segmentHeaders.some(header => header.name === 'X-Stream-Token'));
assert.ok(segmentHeaders.some(header => header.name === 'Sec-Fetch-Site'));
assert.equal(segmentHeaders.some(header => header.name.toLowerCase() === 'range'), false);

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
