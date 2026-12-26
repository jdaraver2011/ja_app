/* JA's offline MilkDrop-compatible presentation. Audio comes only from the native PCM bridge. */
(() => {
  function initialize() {
  const bridge = window.JaWave;
  const viewport = () => {
    try {
      if (typeof bridge?.viewportSize === 'function') {
        const [w,h] = bridge.viewportSize().split(',').map(Number);
        if (w > 1 && h > 1) return [w,h];
      }
    } catch (_) {}
    return [innerWidth, innerHeight];
  };
  // Android WebView may briefly expose an unmeasured viewport during attach.
  if (viewport().some(n => n < 2)) {
    requestAnimationFrame(initialize);
    return;
  }
  const canvas = document.getElementById('visual');
  const status = document.getElementById('status');
  const compatibility = !!bridge && typeof bridge.presentationMode === 'function' &&
    bridge.presentationMode() === 'compat' && typeof bridge.present === 'function';
  const television = !!bridge && typeof bridge.isTelevision === 'function' && bridge.isTelevision();
  // GPU mode lets WebView composite the WebGL canvas directly.
  const renderCanvas = compatibility ? document.createElement('canvas') : canvas;
  const presenter = compatibility ? canvas.getContext('2d', {alpha:false}) : null;
  let frames = 0;
  const report = (code, peak = 0) => { try { if (window.JaWave && window.JaWave.report) window.JaWave.report(code, frames, peak); } catch (_) {} };
  const fail = (error) => {
    const code = String(error && error.name || 'RENDER_ERROR');
    document.getElementById('error').textContent = 'Visualizer stopped (' + code + '). Music continues. Use Back to return to the player.';
    canvas.dataset.error = code; report('ERROR_' + code);
    if (!compatibility && bridge?.webGpuUnavailable) bridge.webGpuUnavailable();
  };
  addEventListener('error', event => fail(event.error || {name:'SCRIPT_ERROR'}));
  renderCanvas.addEventListener('webglcontextlost', event => { event.preventDefault(); fail({name:'CONTEXT_LOST'}); });
  try {
    if (compatibility && !presenter) throw {name:'PRESENTATION_UNAVAILABLE'};
    const engine = (window.butterchurn.default || window.butterchurn);
    const presetApi = (window.butterchurnPresets.default || window.butterchurnPresets);
    const presets = presetApi.getPresets();
    const names = Object.keys(presets);
    if (!names.length) throw Error('No presets');
    const nativePresentation = compatibility;
    const nativeSize = () => {
      const pixelRatio = Math.max(1, window.devicePixelRatio || 1);
      const [viewWidth, viewHeight] = viewport();
      if (canvas.style) {
        canvas.style.width = viewWidth + 'px';
        canvas.style.height = viewHeight + 'px';
        canvas.style.position = 'fixed';
        canvas.style.left = canvas.style.top = '0';
      }
      const screenWidth = Math.max(64, Math.round(viewWidth * pixelRatio));
      const screenHeight = Math.max(64, Math.round(viewHeight * pixelRatio));
      const scale = Math.min(1, 3840 / screenWidth, 2160 / screenHeight);
      return [screenWidth * scale, screenHeight * scale];
    };
    const initialScale = () => {
      const [width, height] = nativeSize();
      return Math.min(1, (television ? 960 : 1280) / width, (television ? 540 : 720) / height);
    };
    let renderScale = initialScale();
    const size = () => nativeSize().map(n => Math.max(64, Math.round(n * renderScale)));
    const [w,h] = size();
    canvas.width = renderCanvas.width = w;
    canvas.height = renderCanvas.height = h;
    if (!compatibility) {
      // Retain the drawing buffer for Android WebView's compositor.
      const gl = renderCanvas.getContext('webgl2', {
        alpha:false, antialias:false, depth:false, stencil:false,
        premultipliedAlpha:false, preserveDrawingBuffer:true
      });
      if (!gl) throw {name:'WEBGL2_UNAVAILABLE'};
    }
    const visual = engine.createVisualizer(null, renderCanvas, {width:w, height:h, meshWidth:32, meshHeight:24, pixelRatio:1});
    let index = Math.max(0, names.indexOf(bridge?.initialPreset?.() || 'Flexi - mindblob mix'));
    window.nextPreset = () => { index = (index + 1) % names.length; visual.loadPreset(presets[names[index]], 1.5); status.textContent = names[index]; };
    visual.loadPreset(presets[names[index]], 0);
    status.textContent = names[index];
    const resizeRenderer = () => {
      const [width,height] = size();
      if (canvas.width === width && canvas.height === height) return;
      canvas.width = renderCanvas.width = width;
      canvas.height = renderCanvas.height = height;
      visual.setRendererSize(width,height);
    };
    addEventListener('resize', () => {
      renderScale = initialScale();
      resizeRenderer();
      qualityWindow = qualityFrames = renderCost = goodWindows = slowWindows = 0;
    });

    const audioLevels = {
      timeByteArray:new Uint8Array(1024).fill(128),
      timeByteArrayL:new Uint8Array(1024).fill(128),
      timeByteArrayR:new Uint8Array(1024).fill(128)
    };
    // TV uses a fixed 30 FPS cadence. Phones retain adaptive pacing.
    let targetFps = nativePresentation || television ? 30 : 60;
    let qualityWindow = 0, qualityFrames = 0, goodWindows = 0, renderCost = 0;
    let slowWindows = 0, reducedSince = 0;
    let lastRaf = 0, fastestRaf = Infinity;
    const clock = () => typeof performance !== 'undefined' ? performance.now() : 0;
    let nextFrame = 0;
    let heartbeat = 0;
    let heartbeatFrames = 0;
    report((compatibility ? 'COMPAT_' : 'GPU_') + w + 'x' + h);

    function render(now) {
      if (canvas.dataset.error) return;
      requestAnimationFrame(render);
      if (document.hidden || (bridge && !bridge.isPlaying())) {
        qualityWindow = qualityFrames = renderCost = goodWindows = slowWindows = 0;
        fastestRaf = Infinity; lastRaf = nextFrame = 0;
        return;
      }
      try {
        if (!nativePresentation && lastRaf && now > lastRaf) fastestRaf = Math.min(fastestRaf, now - lastRaf);
        lastRaf = now;
        if (bridge) {
          // Pace both paths and skip work while a compatibility bitmap is in flight.
          const frameInterval = 1000 / targetFps;
          if (now + 0.5 < nextFrame ||
              (nativePresentation && !bridge.ready())) return;
          nextFrame = now - nextFrame >= frameInterval ? now + frameInterval : nextFrame + frameInterval;
          if (typeof bridge.samplesPacked === 'function') {
            const packed = atob(bridge.samplesPacked());
            for (let i = 0; i < 1024; i++) {
              audioLevels.timeByteArray[i] = packed.charCodeAt(i);
              audioLevels.timeByteArrayL[i] = packed.charCodeAt(i + 1024);
              audioLevels.timeByteArrayR[i] = packed.charCodeAt(i + 2048);
            }
          } else {
            const data = JSON.parse(bridge.samples());
            audioLevels.timeByteArray.set(data.mix);
            audioLevels.timeByteArrayL.set(data.left);
            audioLevels.timeByteArrayR.set(data.right);
          }
        }
        const renderStart = clock();
        visual.render({audioLevels});
        renderCost += Math.max(0, clock() - renderStart);
        frames++;
        canvas.dataset.frames = String(frames);

        if (nativePresentation) {
          presenter.drawImage(renderCanvas, 0, 0, canvas.width, canvas.height);
          bridge.present(canvas.toDataURL('image/jpeg', 0.55), names[index]);
        }
        // Use sustained frame delivery and CPU time to adjust the backing
        // resolution. Upscale slowly to avoid oscillation on TV hardware.
        if (!nativePresentation && bridge) {
          if (!qualityWindow) qualityWindow = now;
          qualityFrames++;
          const elapsed = now - qualityWindow;
          if (elapsed >= 2000) {
            const previousWidth = canvas.width, previousTarget = targetFps;
            const fps = qualityFrames * 1000 / elapsed;
            const displayTarget = television ? 30 : fastestRaf < 20 ? 60 : 30;
            if (!reducedSince || now - reducedSince > 15000) {
              targetFps = displayTarget;
              reducedSince = 0;
            }
            const cost = renderCost / Math.max(1, qualityFrames);
            const budget = 1000 / targetFps;
            if (fps < targetFps * 0.85 || cost > budget * 0.8) {
              const minimumScale = initialScale() * 0.5;
              if (renderScale <= minimumScale + 0.001 && ++slowWindows >= 2 && targetFps > 30) {
                targetFps = 30;
                reducedSince = now;
                slowWindows = 0;
              }
              renderScale = Math.max(minimumScale, renderScale * 0.8);
              goodWindows = 0;
              resizeRenderer();
            } else if (fps >= targetFps * 0.92 && cost < budget * 0.5) {
              slowWindows = 0;
              if (++goodWindows >= 3) {
                renderScale = Math.min(1, renderScale * 1.25);
                resizeRenderer();
                goodWindows = 0;
              }
            } else goodWindows = 0;
            if (previousWidth !== canvas.width || previousTarget !== targetFps)
              report('QUALITY_' + targetFps + '_' + canvas.width + 'x' + canvas.height);
            qualityWindow = now;
            qualityFrames = 0;
            renderCost = 0;
            fastestRaf = Infinity;
          }
        }
        if (now - heartbeat >= 5000) {
          const elapsed = now - heartbeat;
          const fps = heartbeat === 0 ? 0 : Math.round((frames - heartbeatFrames) * 1000 / elapsed);
          let peak = 0;
          for (const sample of audioLevels.timeByteArray) peak = Math.max(peak, Math.abs(sample - 128));
          if (heartbeat !== 0) report('FRAME_' + fps + '_' + canvas.width + 'x' + canvas.height, peak);
          heartbeat = now;
          heartbeatFrames = frames;
        }
      } catch (error) { fail(error); }
    }
    requestAnimationFrame(render);
  } catch (error) {
    document.getElementById('error').textContent = 'MilkDrop visualizer needs WebGL 2 support on this device. Music continues playing. Use Back to return to the player.';
    status.textContent = 'Visualizer unavailable';
    canvas.dataset.error = String(error && error.name || 'START_ERROR'); report('START_ERROR');
  }
  }
  initialize();
})();
