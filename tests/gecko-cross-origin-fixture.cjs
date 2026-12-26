const http = require("node:http");
const events = new Map();
const ready = new Set();
const targets = { parent: "http://localhost:18766", frame: "http://127.0.0.1:18766" };
const allowed = /^http:\/\/(localhost|127\.0\.0\.1):(18765|18766)$/;
function serve(req, res) {
  const url = new URL(req.url, "http://127.0.0.1");
  const origin = req.headers.origin;
  if (origin && allowed.test(origin)) {
    res.setHeader("Access-Control-Allow-Origin", origin);
    res.setHeader("Access-Control-Allow-Credentials", "true");
    res.setHeader("Vary", "Origin");
  }
  res.setHeader("Cache-Control", "no-store");
  if (req.method === "OPTIONS") return res.end();
  const run = url.searchParams.get("run") || "";
  if (url.pathname === "/" && /^[a-z0-9]+$/.test(run)) {
    res.setHeader("Content-Type", "text/html");
    return res.end('<!doctype html><iframe src="http://127.0.0.1:18765/frame?run=' + run +
      '"></iframe><script>addEventListener("message",e=>{if(e.origin==="http://127.0.0.1:18765" && e.data==="done")fetch("/done?run=' + run + '")})</script>');
  }
  if (url.pathname === "/frame" && /^[a-z0-9]+$/.test(run)) {
    res.setHeader("Content-Type", "text/html");
    return res.end('<!doctype html><script>(async()=>{for(const [name,base] of Object.entries(' +
      JSON.stringify(targets) + ')){const p=await fetch(base+"/hls/' + run +
      '/"+name+"-page.m3u8",{credentials:"include"});if(!p.ok)throw Error("playlist");const text=await p.text();const segment=text.trim().split("\\n").at(-1);const s=await fetch(new URL(segment,p.url),{credentials:"include"});if(!s.ok)throw Error("segment");await s.arrayBuffer()}parent.postMessage("done","http://localhost:18765")})().catch(()=>parent.postMessage("error","http://localhost:18765"))</script>');
  }
  if (url.pathname === "/done" && /^[a-z0-9]+$/.test(run)) { ready.add(run); return res.end("ok"); }
  if (url.pathname === "/ready") { res.statusCode = ready.has(run) ? 200 : 425; return res.end(); }
  if (url.pathname === "/report") {
    res.setHeader("Content-Type", "application/json");
    return res.end(JSON.stringify(events.get(run) || []));
  }
  const m = /^\/hls\/([a-z0-9]+)\/(parent|frame)-(page|executor)(\.m3u8|-segment)$/.exec(url.pathname);
  if (!m) { res.statusCode = 404; return res.end(); }
  const [, id, target, lane, kind] = m;
  const cookies = new Set(String(req.headers.cookie || "").split(/;\s*/).map(x=>x.split("=")[0]));
  const flags = {};
  for (const source of ["page", "executor"])
    for (const shape of ["lax", "none", "partitioned"])
      flags[source+"_"+shape] = cookies.has("ja_"+id+"_"+target+"_"+source+"_"+shape);
  const record = { target, lane, kind: kind === ".m3u8" ? "playlist" : "segment", ...flags };
  if (!events.has(id)) events.set(id, []);
  events.get(id).push(record);
  console.log(JSON.stringify(record));
  if (kind === ".m3u8") {
    const prefix = "ja_"+id+"_"+target+"_"+lane+"_";
    res.setHeader("Set-Cookie", [
      prefix+"lax=1; Path=/; HttpOnly; SameSite=Lax",
      prefix+"none=1; Path=/; HttpOnly; SameSite=None; Secure",
      prefix+"partitioned=1; Path=/; HttpOnly; SameSite=None; Secure; Partitioned"
    ]);
    res.setHeader("Content-Type", "application/vnd.apple.mpegurl");
    return res.end("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:0\n#EXTINF:1,\n"+target+"-"+lane+"-segment\n");
  }
  res.setHeader("Content-Type", "video/mp2t");
  res.end(Buffer.alloc(188, 0x47));
}
for (const port of [18765,18766]) http.createServer(serve).listen(port,"127.0.0.1",()=>console.log("listening",port));