// JA's optional WebGPU renderer. These two test presets are original.
const presets = [
  `[preset00]
fDecay=0.98
fGammaAdj=1.4
fWaveAlpha=0.8
nWaveMode=1
wave_r=0.2
wave_g=0.7
wave_b=0.9
per_frame_1=rot=0.015*sin(time*0.3); zoom=1.01+0.015*bass;
per_frame_2=wave_r=0.3+0.2*sin(time*0.4); wave_b=0.8;
`,
  `[preset00]
fDecay=0.97
fGammaAdj=1.3
fWaveAlpha=0.7
nWaveMode=4
wave_r=0.7
wave_g=0.4
wave_b=0.2
per_frame_1=rot=0.02*cos(time*0.2); zoom=1.005+0.01*mid;
per_frame_2=wave_g=0.4+0.15*sin(time*0.3); wave_b=0.5;
`
];
const names = ['Blue currents', 'Amber currents'];
const canvas = document.getElementById('visual');
const status = document.getElementById('status');
const bridge = window.JaWave;
let renderer, raf = 0, stopped = false, index = 0, scale = 1;
let nextFrame = 0, frames = 0, windowStart = 0, windowFrames = 0, good = 0;
let cost = 0, target = 60, lastRaf = 0, fastestRaf = Infinity;
const left = new Float32Array(1024), right = new Float32Array(1024);
function report(code) {
  try { bridge?.report(code, frames, 0); } catch (_) {}
}
function fail() {
  if (stopped) return;
  stopped = true;
  cancelAnimationFrame(raf);
  renderer?.destroy();
  status.textContent = 'WebGPU unavailable. Returning to Butterchurn.';
  report('WEBGPU_FAILED');
  bridge?.webGpuUnavailable();
}
function viewport() {
  try {
    const [w,h] = bridge.viewportSize().split(',').map(Number);
    if (w > 1 && h > 1) return [w,h];
  } catch (_) {}
  return [innerWidth, innerHeight];
}
function nativeSize() {
  const dpr = Math.max(1, window.devicePixelRatio || 1);
  return viewport().map(n => n * dpr);
}
function initialScale() {
  const [w,h] = nativeSize();
  return Math.min(1, (bridge?.isTelevision() ? 960 : 1280) / w,
    (bridge?.isTelevision() ? 540 : 720) / h);
}
function setScale(value) {
  const [w,h] = nativeSize();
  scale = Math.min(value, 1, 3840 / w, 2160 / h);
  // The renderer sizes its backing texture from clientWidth and devicePixelRatio.
  const [viewWidth, viewHeight] = viewport();
  canvas.style.width = (viewWidth * scale) + 'px';
  canvas.style.height = (viewHeight * scale) + 'px';
  canvas.style.transform = 'scale(' + (1 / scale) + ')';
}
function readPcm() {
  const packed = atob(bridge.samplesPacked());
  for (let i = 0; i < 1024; i++) {
    left[i] = (packed.charCodeAt(i + 1024) - 128) / 128;
    right[i] = (packed.charCodeAt(i + 2048) - 128) / 128;
  }
  renderer.set_pcm(left, right);
}
function tick(now) {
  if (stopped) return;
  raf = requestAnimationFrame(tick);
  if (document.hidden || !bridge.isPlaying()) {
    windowStart = windowFrames = cost = good = nextFrame = lastRaf = 0;
    fastestRaf = Infinity;
    return;
  }
  if (lastRaf && now > lastRaf) fastestRaf = Math.min(fastestRaf, now - lastRaf);
  lastRaf = now;
  if (now + 0.5 < nextFrame) return;
  const interval = 1000 / target;
  nextFrame = now - nextFrame >= interval ? now + interval : nextFrame + interval;
  try {
    const start = performance.now();
    readPcm();
    renderer.render(now);
    cost += performance.now() - start;
    frames++; windowFrames++;
    if (!windowStart) windowStart = now;
    if (now - windowStart >= 2000) {
      const fps = windowFrames * 1000 / (now - windowStart);
      const averageCost = cost / Math.max(1, windowFrames);
      target = fastestRaf < 20 ? 60 : 30;
      const budget = 1000 / target;
      const previous = scale;
      if (fps < target * 0.85 || averageCost > budget * 0.8) {
        setScale(Math.max(initialScale() * 0.5, scale * 0.8));
        good = 0;
      } else if (fps >= target * 0.92 && averageCost < budget * 0.5) {
        if (++good >= 3) { setScale(scale * 1.25); good = 0; }
      } else good = 0;
      report('WEBGPU_' + Math.round(fps) + 'FPS_' + canvas.width + 'x' + canvas.height);
      if (previous !== scale) report('WEBGPU_SCALE_' + Math.round(scale * 100));
      windowStart = now; windowFrames = cost = 0; fastestRaf = Infinity;
    }
  } catch (_) { fail(); }
}
async function start() {
  if (!bridge || !navigator.gpu) { fail(); return; }
  while (!stopped && viewport().some(n => n < 2))
    await new Promise(resolve => requestAnimationFrame(resolve));
  if (stopped) return;
  try {
    setScale(initialScale());
    const {create_milkdrop} = await import('./md2/milkdrop_embed.js');
    const pending = create_milkdrop({canvas, texture_files: [], on_error: fail});
    let timeout, abandoned = false;
    const deadline = new Promise((_, reject) => {
      timeout = setTimeout(() => reject(Error('WebGPU startup timeout')), 12000);
    });
    pending.then(instance => { if (abandoned || stopped) instance.destroy(); }, () => {});
    try { renderer = await Promise.race([pending, deadline]); }
    catch (error) { abandoned = true; throw error; }
    finally { clearTimeout(timeout); }
    await renderer.load_preset_text(presets[index], {name: names[index]});
    if (stopped) { renderer.destroy(); return; }
    status.textContent = names[index];
    window.nextPreset = async () => {
      const next = (index + 1) % presets.length;
      try {
        await renderer.load_preset_text(presets[next], {name: names[next], blend_seconds: 1});
        index = next; status.textContent = names[index];
      } catch (_) { report('WEBGPU_PRESET_FAILED'); }
    };
    report('WEBGPU_READY');
    raf = requestAnimationFrame(tick);
  } catch (_) {
    stopped = false;
    fail();
  }
}
window.addEventListener('resize', () => { setScale(initialScale()); good = 0; windowStart = windowFrames = cost = 0; });
window.addEventListener('pagehide', () => { stopped = true; cancelAnimationFrame(raf); renderer?.destroy(); });
start();
