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

const kSamples = 480;
export const kWaveVertices = kSamples * 2 - 1;

const kSpiroAlphaByWidth = new Map([
  [256, 0.07],
  [512, 0.09],
  [1024, 0.11],
  [2048, 0.13],
]);

// DrawWave selects (int)wave_mode % NUM_WAVES; the release defines eight.
export function builtin_wave_mode(state) {
  return Math.trunc(state.wave_mode) % 8;
}

const kModeThreeAlpha = new Map([
  [256, 0.075],
  [512, 0.15],
  [1024, 0.22],
  [2048, 0.33],
]);

export function builtin_wave_alpha(state, preset, width, levels, left_treble = 0) {
  let alpha = state.wave_a;
  const mode = builtin_wave_mode(state);
  if (mode === 1) alpha *= 1.25;
  if (mode === 2 || mode === 5) alpha *= kSpiroAlphaByWidth.get(width) ?? 1;
  if (mode === 3) {
    // These four widths replace the preset alpha. All others keep it.
    alpha = (kModeThreeAlpha.get(width) ?? alpha) * 1.3 * left_treble ** 2;
  }
  if (preset.mod_wave_alpha) {
    const volume = 0.333 * (levels.bass + levels.mid + levels.treb);
    const span = preset.mod_wave_end - preset.mod_wave_start;
    alpha *=
      span === 0
        ? volume > preset.mod_wave_start
          ? Infinity
          : 0
        : (volume - preset.mod_wave_start) / span;
  }
  return alpha > 0 ? Math.min(1, alpha) : 0;
}

function smooth_channel(wave, smoothed, preset) {
  const mix = preset.smoothing;
  smoothed[0] = wave[0] * preset.wave_scale;
  for (let i = 1; i < smoothed.length; i++)
    smoothed[i] = wave[i] * (1 - mix) * preset.wave_scale + smoothed[i - 1] * mix;
}

// DrawWave wraps out-of-range wave_mystery for modes 0, 1 and 4, preserving +1.
function wrapped_wave_param(param) {
  if (param >= -1 && param <= 1) return param;
  const phase = param * 0.5 + 0.5;
  return 2 * (phase - Math.floor(phase)) - 1;
}

export class ModeZeroWave {
  constructor() {
    this.smoothed = new Float32Array(576);
    // One duplicate vertex closes the circle before SmoothWave tessellation.
    this.vertices = new Float32Array((kSamples + 1) * 2);
  }

  update(right, preset, state, aspect_x, aspect_y, time) {
    smooth_channel(right, this.smoothed, preset);
    const count = kSamples / 2;
    const offset = (kSamples - count) / 2;
    const seam = count / 10;
    const param = wrapped_wave_param(state.wave_mystery);
    for (let i = 0; i < count; i++) {
      let radius = 0.5 + 0.4 * this.smoothed[offset + i] + param;
      if (i < seam) {
        // Crossfade the continuation of the last sample into the start of
        // the ring. A straight closing segment would leave a visible spoke.
        const mix = 0.5 - 0.5 * Math.cos((i / seam) * 3.1416);
        const tail = 0.5 + 0.4 * this.smoothed[offset + count + i] + param;
        radius = tail * (1 - mix) + radius * mix;
      }
      // Keep DrawWave's 6.28 and signed radius. Flower crosses the origin.
      const angle = (i / (count - 1)) * 6.28 + time * 0.2;
      this.vertices[4 * i] = radius * Math.cos(angle) * aspect_y + (2 * state.wave_x - 1);
      // DrawWave reverses Y, then the negative-height D3D projection reverses
      // it again. These vertices go directly into WebGPU clip space.
      this.vertices[4 * i + 1] = radius * Math.sin(angle) * aspect_x + (2 * state.wave_y - 1);
    }
    this.vertices[4 * count] = this.vertices[0];
    this.vertices[4 * count + 1] = this.vertices[1];
    tessellate(this.vertices, 0, count + 1);
    return this.vertices;
  }
}

export class ModeOneWave {
  constructor() {
    this.left = new Float32Array(576);
    this.right = new Float32Array(576);
    this.vertices = new Float32Array((kSamples - 1) * 2);
  }

  update(left, right, preset, state, aspect_x, aspect_y, time) {
    smooth_channel(left, this.left, preset);
    smooth_channel(right, this.right, preset);
    const param = wrapped_wave_param(state.wave_mystery);
    const center_x = 2 * state.wave_x - 1;
    const center_y = 2 * state.wave_y - 1;
    // DrawWave: "x-y osc. that goes around in a spiral, in time". Read
    // the left channel 32 samples ahead of the right, even for mono input.
    const count = kSamples / 2;
    for (let i = 0; i < count; i++) {
      const radius = 0.53 + 0.43 * this.right[i] + param;
      const angle = 1.57 * this.left[i + 32] + 2.3 * time;
      this.vertices[4 * i] = center_x + radius * Math.cos(angle) * aspect_y;
      this.vertices[4 * i + 1] = center_y + radius * Math.sin(angle) * aspect_x;
    }
    tessellate(this.vertices, 0, count);
    return this.vertices;
  }
}

// DrawWave modes 2 and 3 share these positions. Only their opacity differs.
export class SpiroWave {
  constructor() {
    this.left = new Float32Array(576);
    this.right = new Float32Array(576);
    this.vertices = new Float32Array(kWaveVertices * 2);
  }

  update(left, right, preset, state, aspect_x, aspect_y) {
    smooth_channel(left, this.left, preset);
    smooth_channel(right, this.right, preset);
    const cx = 2 * state.wave_x - 1,
      cy = 2 * state.wave_y - 1;
    for (let i = 0; i < kSamples; ++i) {
      this.vertices[4 * i] = this.right[i] * aspect_y + cx;
      // The legacy DrawWave Y reversal and negative D3D projection cancel.
      this.vertices[4 * i + 1] = this.left[i + 32] * aspect_x + cy;
    }
    tessellate(this.vertices, 0, kSamples);
    return this.vertices;
  }
}

// Keep the original single-channel helper usable for integrations with mono PCM.
export class ModeTwoWave extends SpiroWave {
  update(wave, preset, state, aspect_x, aspect_y) {
    return super.update(wave, wave, preset, state, aspect_x, aspect_y);
  }
}

export class ModeFourWave {
  constructor() {
    this.left = new Float32Array(576);
    this.right = new Float32Array(576);
    this.vertices = new Float32Array(kWaveVertices * 2);
  }

  update(left, right, preset, state, width) {
    // "horizontal script": center the audio window after applying the width cap.
    const count = Math.min(kSamples, Math.floor(width / 3));
    if (count < 1) return null;
    const offset = Math.floor((kSamples - count) / 2);
    smooth_channel(left, this.left, preset);
    smooth_channel(right, this.right, preset);
    const cx = 2 * state.wave_x - 1,
      cy = 2 * state.wave_y - 1;
    const momentum = 0.45 + 0.5 * (wrapped_wave_param(state.wave_mystery) * 0.5 + 0.5);
    const xy = this.vertices;
    for (let i = 0; i < count; i++) {
      const j = 4 * i;
      xy[j] = -1 + 2 * (i / count) + cx + this.right[offset + i + 25] * 0.44;
      xy[j + 1] = this.left[offset + i] * 0.47 + cy;
      // Extrapolate from the last two positions within this trace. Apply
      // momentum before tessellation so inserted vertices cannot influence it.
      if (i > 1) {
        xy[j] = xy[j] * (1 - momentum) + momentum * (2 * xy[j - 4] - xy[j - 8]);
        xy[j + 1] = xy[j + 1] * (1 - momentum) + momentum * (2 * xy[j - 3] - xy[j - 7]);
      }
    }
    tessellate(xy, 0, count);
    return xy.subarray(0, (2 * count - 1) * 2);
  }
}

export class ModeFiveWave {
  constructor() {
    this.left = new Float32Array(576);
    this.right = new Float32Array(576);
    this.vertices = new Float32Array(kWaveVertices * 2);
  }

  update(left, right, preset, state, aspect_x, aspect_y, time) {
    smooth_channel(left, this.left, preset);
    smooth_channel(right, this.right, preset);
    const cos = Math.cos(time * 0.3),
      sin = Math.sin(time * 0.3);
    const cx = 2 * state.wave_x - 1,
      cy = 2 * state.wave_y - 1;
    // DrawWave's "weird explosive complex # thingy". Keep the two cross
    // products distinct: their channel offsets differ on stereo recordings.
    for (let i = 0; i < kSamples; i++) {
      const r = this.right[i],
        left_ahead = this.left[i + 32];
      const x = r * left_ahead + this.left[i] * this.right[i + 32];
      const y = r * r - left_ahead * left_ahead;
      this.vertices[4 * i] = (x * cos - y * sin) * aspect_y + cx;
      this.vertices[4 * i + 1] = (x * sin + y * cos) * aspect_x + cy;
    }
    tessellate(this.vertices, 0, kSamples);
    return this.vertices;
  }
}

function tessellate(vertices, start, samples) {
  // "TESSELLATE - smooth the wave, one time." Keep the original points and
  // insert one four-tap interpolant per segment, extending the endpoint values.
  for (let i = 0; i < samples - 1; ++i) {
    const before = Math.max(0, i - 1) * 4,
      after = Math.min(samples - 1, i + 2) * 4;
    for (let axis = 0; axis < 2; ++axis) {
      const here = start + 4 * i + axis;
      vertices[here + 2] =
        0.575 * (vertices[here] + vertices[here + 4]) -
        0.075 * (vertices[start + before + axis] + vertices[start + after + axis]);
    }
  }
}

export class LineWave {
  constructor() {
    this.left = new Float32Array(576);
    this.right = new Float32Array(576);
    this.vertices = new Float32Array((kSamples * 2 - 2) * 2);
  }
  update(left, right, preset, state, width) {
    const count = Math.min(kSamples / 2, Math.floor(width / 3));
    if (count < 1) return null;
    smooth_channel(left, this.left, preset);
    const dual = builtin_wave_mode(state) === 7;
    if (dual) smooth_channel(right, this.right, preset);
    const angle = 1.57 * state.wave_mystery;
    const dx = Math.cos(angle),
      dy = Math.sin(angle);
    const shift = 2 * state.wave_x - 1;
    const cx = shift * Math.cos(angle + 1.57),
      cy = shift * Math.sin(angle + 1.57);
    const ends = [
      [cx - 3 * dx, cy - 3 * dy],
      [cx + 3 * dx, cy + 3 * dy],
    ];
    // Clip to +/-1.1, as in DrawWave, so spreading the channels apart
    // doesn't shorten their ends prematurely. Keep the original edge order.
    for (let i = 0; i < 2; i++) {
      const end = ends[i],
        other = ends[1 - i];
      for (let axis = 0; axis < 2; axis++) {
        const bound = Math.max(-1.1, Math.min(1.1, end[axis]));
        if (bound !== end[axis] && end[axis] !== other[axis]) {
          const t = (bound - other[axis]) / (end[axis] - other[axis]);
          end[0] = other[0] + t * (end[0] - other[0]);
          end[1] = other[1] + t * (end[1] - other[1]);
        }
      }
    }
    const sx = (ends[1][0] - ends[0][0]) / count,
      sy = (ends[1][1] - ends[0][1]) / count;
    const normal = Math.atan2(sy, sx) + 1.57;
    const nx = Math.cos(normal),
      ny = Math.sin(normal);
    const offset = Math.floor((kSamples - count) / 2),
      stride = (2 * count - 1) * 2;
    const channels = dual ? 2 : 1;
    for (let ch = 0; ch < channels; ch++) {
      const samples = ch === 0 ? this.left : this.right;
      const sep = dual ? state.wave_y ** 2 * (ch === 0 ? 1 : -1) : 0;
      for (let i = 0; i < count; i++) {
        const displacement = 0.25 * samples[i + offset] + sep;
        const j = ch * stride + 4 * i;
        this.vertices[j] = ends[0][0] + sx * i + nx * displacement;
        const y = ends[0][1] + sy * i + ny * displacement;
        // In mode 6, DrawWave's Y reversal cancels the D3D projection flip.
        // Preserve the existing mode 7 orientation pending its own reference check.
        this.vertices[j + 1] = dual ? -y : y;
      }
      tessellate(this.vertices, ch * stride, count);
    }
    return this.vertices.subarray(0, stride * channels);
  }
}

// Retain the name used by earlier fixtures and callers.
export { LineWave as ModeSevenWave };
