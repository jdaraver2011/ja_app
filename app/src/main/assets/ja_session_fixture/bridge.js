(() => {
  "use strict";
  if (location.origin !== "http://localhost:18765" || location.pathname !== "/player") return;
  const port = browser.runtime.connectNative("ja_session_fixture");
  const validFile = /^(index\.m3u8|seg[0-9]{3}\.ts)$/;
  const pending = new Set();
  let contextProbeStarted = false;
  port.onMessage.addListener(message => {
    if (message && message.type === "context-probe" && !contextProbeStarted) {
      contextProbeStarted = true;
      (async () => {
        const supported = typeof content !== "undefined" && typeof content.fetch === "function";
        let status = 0, redirected = false;
        if (supported) {
          const run = new URL(location.href).searchParams.get("run");
          if (!run || !/^[0-9]+$/.test(run)) return;
          const controller = new AbortController();
          const timeout = setTimeout(() => controller.abort(), 3000);
          try {
            const response = await content.fetch("http://127.0.0.1:18766/session-hls/" + run + "/seg000.ts",
              { credentials: "include", redirect: "error", signal: controller.signal });
            status = response.status;
            redirected = response.redirected;
            if (response.body) await response.body.cancel();
          } catch (_) {} finally { clearTimeout(timeout); }
        }
        port.postMessage({ type: "context-probe-result", supported, status, redirected });
      })().catch(() => {});
      return;
    }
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
