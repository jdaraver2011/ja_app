// MilkDrop 2 Web. Copyright (c) 2026 Ryan Geiss.
// Licensed under the Apache License, Version 2.0. See LICENSE.txt and NOTICE.txt.
import { create_renderer } from './milkdrop_gpu.js';
import { create_playback } from './milkdrop_playback.js';

import { tap_audio } from './milkdrop_audio_tap.js';

export async function create_milkdrop({
  canvas, texture_base_url, texture_files, audio_gain = 2, initial_volume = 0.5, on_error = console.error,
}) {
  if (!Number.isFinite(audio_gain)) throw new TypeError('Expected a finite audio_gain');
  const directory = new URL(texture_base_url ?? './textures/', texture_base_url ? document.baseURI : import.meta.url);
  if (!directory.pathname.endsWith('/')) directory.pathname += '/';
  let renderer = await create_renderer(canvas, {
    texture_base_url: directory, texture_files, imported_images: new Map(),
  });
  let playback = create_playback(canvas, renderer);
  let waves = Array.from({length: 3}, () => new Float32Array(1024));
  let tap = null, raf = null, sequence = 0, queue = Promise.resolve();
  let failure = null, request = null;
  function check() {
    if (!renderer) throw new Error('MilkDrop instance has been destroyed');
    if (failure) throw failure;
  }
  function stop() {
    if (raf !== null) cancelAnimationFrame(raf);
    raf = null;
  }
  function fail(error) {
    if (!renderer || failure) return;
    failure = error;
    stop();
    on_error(error);
  }
  renderer.device.lost.then(info => fail(new Error('WebGPU device lost: ' + info.message)));
  const gpu_error = event => fail(event.error);
  renderer.device.addEventListener('uncapturederror', gpu_error);

  let input_events = null;
  let added_tabindex = false;
  function detach_input() {
    input_events?.abort();
    input_events = null;
    if (added_tabindex && canvas.getAttribute('tabindex') === '0') canvas.removeAttribute('tabindex');
    added_tabindex = false;
  }
  function set_input_handler(handler) {
    check();
    if (handler != null && typeof handler !== 'function') throw new TypeError('Expected an input callback');
    detach_input();
    if (!handler) return;
    // Scope input to this canvas so two embeds and the host's controls can coexist.
    if (!canvas.hasAttribute('tabindex')) {
      canvas.tabIndex = 0;
      added_tabindex = true;
    }
    input_events = new AbortController();
    const options = {signal: input_events.signal, passive: false};
    function forward(event) {
      if (event.type === 'pointerdown') canvas.focus({preventScroll: true});
      if (handler(event) === true) {
        event.preventDefault();
        event.stopPropagation();
      }
    }
    // Pointer events cover mouse, pen and touch without running a gesture twice.
    for (const type of ['keydown', 'keyup', 'pointerdown', 'pointermove', 'pointerup',
                        'pointercancel', 'click', 'dblclick', 'wheel', 'contextmenu']) {
      canvas.addEventListener(type, forward, options);
    }
  }

  async function load(read, name, path, blend_seconds) {
    check();
    if (!Number.isFinite(blend_seconds) || blend_seconds < 0) throw new RangeError('Invalid blend_seconds');
    const id = ++sequence;
    request?.abort();
    const controller = request = new AbortController();
    function current() {
      check();
      if (sequence !== id) throw new DOMException('Superseded by another load', 'AbortError');
    }
    try {
      const text = await read(controller.signal);
      current();
      // Serialize GPU compilation, but allow a new preset to start fetching immediately.
      const job = queue.then(() => {
        current();
        return playback.prepare(text, name, path);
      });
      queue = job.catch(() => {});
      const prepared = await job;
      current();
      playback.activate(prepared, blend_seconds);
    } finally {
      if (request === controller) request = null;
    }
  }

  function disconnect() {
    tap?.disconnect();
    tap = null;
  }
  function scale_and_mix() {
    const [left, right, mono] = waves;
    for (let i = 0; i < left.length; i++) {
      mono[i] = (left[i] + right[i]) * 0.5 * audio_gain;
      left[i] *= audio_gain;
      right[i] *= audio_gain;
    }
  }
  function render(now = performance.now()) {
    check();
    if (tap) {
      tap.read(waves[0], waves[1]);
      scale_and_mix();
    }
    playback.render(now, waves);
  }
  function tick(now) {
    try {
      render(now);
      raf = requestAnimationFrame(tick);
    } catch (error) {
      fail(error);
    }
  }
  return {
    load_preset_text(text, {name = 'preset.milk', blend_seconds = 0} = {}) {
      return load(() => text, name, name, blend_seconds);
    },
    load_preset_url(url, {blend_seconds = 0} = {}) {
      const path = new URL(url, document.baseURI);
      return load(async signal => {
        const response = await fetch(path, {signal});
        if (!response.ok) throw new Error('HTTP ' + response.status + ' loading ' + path);
        return response.text();
      }, path.pathname.split('/').pop(), path, blend_seconds);
    },
    connect_audio(source) {
      check();
      // Attach first so an invalid replacement leaves the old input available.
      const next = tap_audio(source, source.mediaElement, initial_volume);
      disconnect();
      tap = next;
      waves = Array.from({length: 3}, () => new Float32Array(1024));
    },
    set_pcm(left, right = left) {
      check();
      if (!(left instanceof Float32Array) || !(right instanceof Float32Array) || left.length !== right.length)
        throw new TypeError('Expected matching Float32Array PCM channels');
      disconnect();
      for (const [i, channel] of [left, right].entries()) {
        const tail = channel.subarray(-waves[i].length);
        waves[i].fill(0, 0, waves[i].length - tail.length);
        waves[i].set(tail, waves[i].length - tail.length);
      }
      scale_and_mix();
    },
    render, stop, set_input_handler,
    start() {
      check();
      if (raf === null) raf = requestAnimationFrame(tick);
    },
    destroy() {
      if (!renderer) return;
      stop();
      ++sequence;
      request?.abort();
      disconnect();
      renderer.device.removeEventListener('uncapturederror', gpu_error);
      detach_input();
      renderer.destroy();
      renderer = playback = null;
    },
  };
}
