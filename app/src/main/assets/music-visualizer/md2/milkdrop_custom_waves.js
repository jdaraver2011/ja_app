/*
 * MilkDrop 2 Web (md2web)
 * Portions of this file were adapted from the MilkDrop 2.25c Winamp plug-in.
 *
 * Original MilkDrop code:
 * Copyright 2005-2013 Nullsoft, Inc. All rights reserved.
 * Licensed under the BSD 3-Clause License. See MILKDROP-LICENSE.txt
 * for the copyright notice, conditions, and disclaimer.
 *
 * Web-port additions and modifications:
 * Copyright (c) 2026 Ryan Geiss.
 * Licensed under the Apache License, Version 2.0. See LICENSE.txt.
 *
 * See NOTICE.txt for project credits and OUTPUTS.txt for permissions
 * covering generated images and video.
 */

import { create_vm } from './eel/eel.mjs';
import { kInputs, kQ, kT, rgba } from './milkdrop_elements.js';

export function parse_custom_waves(number, block) {
  const waves = [];
  for (let slot = 0; slot < 4; slot++) {
    const prefix = 'wavecode_' + slot + '_';
    if (!number(prefix + 'enabled', 0)) continue;
    const code = 'wave_' + slot + '_';
    waves.push({
      samples: number(prefix + 'samples', 512),
      sep: Math.trunc(number(prefix + 'sep', 0)),
      spectrum: !!number(prefix + 'bSpectrum', 0),
      dots: !!number(prefix + 'bUseDots', 0),
      thick: !!number(prefix + 'bDrawThick', 0),
      additive: !!number(prefix + 'bAdditive', 0),
      scaling: number(prefix + 'scaling', 1),
      smoothing: number(prefix + 'smoothing', 0.5),
      r: number(prefix + 'r', 1),
      g: number(prefix + 'g', 1),
      b: number(prefix + 'b', 1),
      a: number(prefix + 'a', 1),
      init: block(code + 'init'),
      frame: block(code + 'per_frame'),
      point: block(code + 'per_point'),
    });
  }
  return waves;
}

function filter_samples(source, out, n, start, stride, mix, gain) {
  // Zero outside the capture: some real presets request 512 centered samples
  // from the 480-sample visible window, giving a negative first index.
  out[0] = source[start] ?? 0;
  for (let i = 1; i < n; i++)
    out[i] = (source[start + Math.trunc(i * stride)] ?? 0) * (1 - mix) + out[i - 1] * mix;
  // "smooth again, backwards: [this fixes the asymmetry of the beginning & end..]"
  for (let i = n - 2; i >= 0; i--) out[i] = out[i] * (1 - mix) + out[i + 1] * mix;
  for (let i = 0; i < n; i++) out[i] *= gain;
}

export class CustomWave {
  constructor(settings, shared) {
    this.settings = settings;
    this.frame_vm = create_vm(shared);
    this.point_vm = create_vm(shared);
    this.post_init = {};
    this.left = new Float32Array(512);
    this.right = new Float32Array(512);
    this.x = new Float32Array(1023);
    this.y = new Float32Array(1023);
    this.color = new Uint32Array(1023);
    this.count = 0;
  }
  load_frame(inputs, frame) {
    const v = this.frame_vm.vars;
    for (const key of kInputs) v[key] = inputs[key] ?? 0;
    for (const key of kQ) v[key] = frame[key] ?? 0;
    for (const key of kT) v[key] = this.post_init[key] ?? 0;
    for (const key of ['r', 'g', 'b', 'a', 'samples']) v[key] = this.settings[key];
  }
  init(inputs, q) {
    this.load_frame(inputs, q);
    this.settings.init.run(this.frame_vm);
    for (const key of kT) this.post_init[key] = this.frame_vm.vars[key];
  }
  update(inputs, frame, left, right, wave_scale) {
    const s = this.settings,
      f = this.frame_vm.vars,
      p = this.point_vm.vars;
    this.load_frame(inputs, frame);
    // Native copies time/audio before frame equations, q and t afterwards.
    for (const key of kInputs) p[key] = f[key];
    s.frame.run(this.frame_vm);
    for (const key of kQ) p[key] = f[key];
    for (const key of kT) p[key] = f[key];
    const n = Math.min(512, Math.trunc(f.samples));
    this.count = 0;
    if (!(n >= (s.dots ? 1 : 2))) return;
    const middle = Math.trunc((480 - n) / 2),
      offset = Math.trunc(s.sep / 2);
    const stride = s.spectrum ? (512 - s.sep) / n : 1;
    const mix = Math.sqrt(0.98 * s.smoothing);
    // Our PCM is normalized; the native waveform array held signed bytes.
    const gain = (s.spectrum ? 0.15 : 0.004 * 128) * s.scaling * wave_scale;
    filter_samples(left, this.left, n, s.spectrum ? 0 : middle - offset, stride, mix, gain);
    filter_samples(right, this.right, n, s.spectrum ? 0 : middle + offset, stride, mix, gain);
    const step = s.dots ? 1 : 2;
    for (let i = 0; i < n; i++) {
      p.sample = n === 1 ? 0 : i / (n - 1);
      p.value1 = this.left[i];
      p.value2 = this.right[i];
      p.x = 0.5 + p.value1;
      p.y = 0.5 + p.value2;
      p.r = f.r;
      p.g = f.g;
      p.b = f.b;
      p.a = f.a;
      s.point.run(this.point_vm);
      const j = i * step;
      this.x[j] = (2 * p.x - 1) * inputs.aspectx;
      // DrawCustomWaves computes 1 - 2*y, then PrepareFor2DDrawing flips Y
      // with a negative ortho height. WebGPU needs the final clip coordinate.
      this.y[j] = (2 * p.y - 1) * inputs.aspecty;
      this.color[j] = rgba(p.r, p.g, p.b, p.a);
    }
    this.count = step * (n - 1) + 1;
    // Only connected custom waves are tessellated. Midpoints inherit the
    // preceding vertex's packed color, including its alpha.
    if (!s.dots) {
      for (let j = 1; j < this.count; j += 2) {
        const lo = Math.max(0, j - 3),
          hi = Math.min(this.count - 1, j + 3);
        this.x[j] = 0.575 * (this.x[j - 1] + this.x[j + 1]) - 0.075 * (this.x[lo] + this.x[hi]);
        this.y[j] = 0.575 * (this.y[j - 1] + this.y[j + 1]) - 0.075 * (this.y[lo] + this.y[hi]);
        this.color[j] = this.color[j - 1];
      }
    }
  }
  append(geometry, width, height) {
    const { count, settings: s, x, y, color } = this;
    if (!count) return;
    if (s.dots) {
      // WebGPU points have fixed size. Two triangles give each native point
      // its square footprint while preserving sample order for alpha blending.
      const size = (width >= 1024 ? 2 : 1) + (s.thick ? 1 : 0);
      const dx = size / width,
        dy = size / height;
      geometry.reserve(count * 6);
      geometry.batch(false, s.additive, count * 6);
      for (let j = 0; j < count; j++) {
        const l = x[j] - dx,
          r = x[j] + dx,
          b = y[j] - dy,
          t = y[j] + dy,
          c = color[j];
        geometry.vertex(l, t, c);
        geometry.vertex(r, t, c);
        geometry.vertex(l, b, c);
        geometry.vertex(l, b, c);
        geometry.vertex(r, t, c);
        geometry.vertex(r, b, c);
      }
    } else {
      const copies = s.thick ? 4 : 1;
      const length = (count - 1) * 2 * copies;
      geometry.reserve(length);
      geometry.batch(true, s.additive, length);
      for (let i = 0; i < copies; i++) {
        // The renderer aligns every primitive once. Emit only the whole-pixel
        // offsets that give a thick line its four overlapping copies.
        const dx = i === 1 || i === 2 ? 2 / width : 0;
        const dy = i >= 2 ? -2 / height : 0;
        for (let j = 0; j < count - 1; j++) {
          geometry.vertex(x[j] + dx, y[j] + dy, color[j]);
          geometry.vertex(x[j + 1] + dx, y[j + 1] + dy, color[j + 1]);
        }
      }
    }
  }
}
