const http = require("node:http");
const fs = require("node:fs");
const path = require("node:path");
const media = path.resolve(process.argv[2] || "session-hls-media");
const filePattern = /^(index\.m3u8|seg[0-9]{3}\.ts)$/;
function serve(req, res) {
  const u = new URL(req.url, "http://localhost");
  const origin = req.headers.origin;
  if (origin === "http://localhost:18765") {
    res.setHeader("Access-Control-Allow-Origin", origin);
    res.setHeader("Access-Control-Allow-Credentials", "true");
    res.setHeader("Vary", "Origin");
  }
  res.setHeader("Cache-Control", "no-store");
  const run = u.searchParams.get("run") || "";
  if (u.pathname === "/" && /^[0-9]+$/.test(run)) {
    res.setHeader("Content-Type", "text/html");
    return res.end('<!doctype html><iframe src="/player?run='+run+'"></iframe>');
  }
  if (u.pathname === "/player" && /^[0-9]+$/.test(run)) {
    res.setHeader("Content-Type", "text/html");
    return res.end('<!doctype html><script>(function(){const pending=new Set();' +
      'addEventListener("message",async e=>{if(e.source!==window||e.origin!==location.origin||!e.data)return;' +
      'const d=e.data;if(d.channel!=="ja-fixture-request"||!Number.isSafeInteger(d.id)||' +
      '!/^(index\\.m3u8|seg[0-9]{3}\\.ts)$/.test(d.file)||pending.has(d.id))return;' +
      'pending.add(d.id);let status=0,body="";try{const r=await fetch("http://127.0.0.1:18766/session-hls/'+run+'/"+d.file,{credentials:"include"});' +
      'status=r.status;if(r.ok){const bytes=new Uint8Array(await r.arrayBuffer());if(bytes.length>524288)throw Error("size");' +
      'let binary="";for(let i=0;i<bytes.length;i+=8192)binary+=String.fromCharCode(...bytes.subarray(i,i+8192));body=btoa(binary)}}catch(_){}' +
      'pending.delete(d.id);window.postMessage({channel:"ja-fixture-response",id:d.id,status,body},location.origin)});' +
      'window.postMessage({channel:"ja-fixture-ready"},location.origin)})()</script>');
  }
  const m = /^\/session-hls\/([0-9]+)\/([^/]+)$/.exec(u.pathname);
  if (!m || !filePattern.test(m[2])) { res.statusCode = 404; return res.end(); }
  const [, id, file] = m;
  const hasCookie = String(req.headers.cookie || "").split(/;\s*/).includes("ja_fixture_session=present");
  const playlist = file === "index.m3u8";
  console.log(JSON.stringify({handoff_id: id, role: playlist ? "playlist" : "segment",
    has_cookie: hasCookie, has_origin: Boolean(req.headers.origin),
    has_referer: Boolean(req.headers.referer), status: !playlist && !hasCookie ? 404 : 200}));
  if (!playlist && !hasCookie) { res.statusCode = 404; return res.end("cookie required"); }
  const target = path.join(media, file);
  if (!fs.existsSync(target)) { res.statusCode = 404; return res.end(); }
  if (playlist) res.setHeader("Set-Cookie", "ja_fixture_session=present; Path=/session-hls/"+id+"/; HttpOnly; Secure; SameSite=None; Partitioned");
  res.setHeader("Content-Type", playlist ? "application/vnd.apple.mpegurl" : "video/mp2t");
  fs.createReadStream(target).pipe(res);
}
for (const port of [18765,18766]) http.createServer(serve).listen(port,"127.0.0.1",()=>console.log("listening",port));
