const http = require("node:http");
const port = 18765;
let pageDone = false;
const server = http.createServer((req, res) => {
  const path = req.url;
  const cookie = String(req.headers.cookie || "");
  const has = name => cookie.split(/;\s*/).includes(name + "=present");
  res.setHeader("Cache-Control", "no-store");
  if (path === "/") {
    res.setHeader("Content-Type", "text/html; charset=utf-8");
    return res.end('<pre id="result">Running page requests</pre><script>(async()=>{const playlist=await (await fetch("/page.m3u8")).text();window.result.textContent=await (await fetch(playlist.trim().split("\\n").at(-1))).text();await fetch("/page-done");})().catch(e=>window.result.textContent=e.name)</script>');
  }
  if (path === "/page-done") { pageDone = true; return res.end("ok"); }
  if (path === "/ready") { res.statusCode = pageDone ? 200 : 425; return res.end(); }
  if (path === "/page.m3u8" || path === "/executor.m3u8") {
    const lane = path === "/page.m3u8" ? "page" : "executor";
    res.setHeader("Content-Type", "application/vnd.apple.mpegurl");
    res.setHeader("Set-Cookie", "ja_" + lane + "=present; Path=/; HttpOnly; SameSite=Lax");
    console.log("playlist", lane);
    return res.end("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:0\n#EXTINF:1,\n/" + lane + "-segment.ts\n#EXT-X-ENDLIST\n".replace("#EXT-X-ENDLIST\n", ""));
  }
  if (["/page-segment.ts", "/executor-segment.ts", "/cross-segment.ts"].includes(path)) {
    console.log("segment", path.slice(1), "page-cookie=" + has("ja_page"), "executor-cookie=" + has("ja_executor"));
    res.setHeader("Content-Type", "video/mp2t");
    // Synthetic transport request only. No decodable media is served.
    return res.end(Buffer.alloc(188, 0x47));
  }
  res.statusCode = 404;
  res.end();
});
server.listen(port, "127.0.0.1", () => console.log("fixture listening", port));
