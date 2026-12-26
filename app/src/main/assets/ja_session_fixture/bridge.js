(() => {
  "use strict";
  if (location.origin !== "http://localhost:18765" || location.pathname !== "/player") return;
  const port = browser.runtime.connectNative("ja_session_fixture");
  const validFile = /^(index\.m3u8|seg[0-9]{3}\.ts)$/;
  const pending = new Set();
  port.onMessage.addListener(message => {
    if (!message || message.type !== "fetch" || !Number.isSafeInteger(message.id) || message.id <= 0 ||
        typeof message.file !== "string" || !validFile.test(message.file) ||
        pending.has(message.id) || pending.size >= 8) return;
    pending.add(message.id);
    window.postMessage({ channel: "ja-fixture-request", id: message.id, file: message.file }, location.origin);
  });
  window.addEventListener("message", event => {
    if (event.source !== window || event.origin !== location.origin || !event.data) return;
    const data = event.data;
    if (data.channel === "ja-fixture-ready") { port.postMessage({ type: "ready" }); return; }
    if (data.channel !== "ja-fixture-response" || !pending.delete(data.id)) return;
    const body = typeof data.body === "string" && data.body.length <= 700000 ? data.body : "";
    port.postMessage({ type: "response", id: data.id, status: Number(data.status) || 0, body });
  });
})();
