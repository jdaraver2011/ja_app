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

import { compile_eel, create_vm } from './eel/eel.mjs';

import { parse_custom_waves, CustomWave } from './milkdrop_custom_waves.js';
import { parse_shapes, ShapeState } from './milkdrop_shapes.js';

export const kMeshX = 48 * 2;
export const kMeshY = 36 * 2;
const kSettings = {
  zoom: ['zoom', 1],
  zoomexp: ['fZoomExponent', 1],
  rot: ['rot', 0],
  warp: ['warp', 0],
  cx: ['cx', 0.5],
  cy: ['cy', 0.5],
  sx: ['sx', 1],
  sy: ['sy', 1],
  dx: ['dx', 0],
  dy: ['dy', 0],
  blur1_min: ['b1n', 0],
  blur1_max: ['b1x', 1],
  blur2_min: ['b2n', 0],
  blur2_max: ['b2x', 1],
  blur3_min: ['b3n', 0],
  blur3_max: ['b3x', 1],
  blur1_edge_darken: ['b1ed', 0.25],
  decay: ['fDecay', 0.98],
  ob_size: ['ob_size', 0.01],
  ob_r: ['ob_r', 0],
  ob_g: ['ob_g', 0],
  ob_b: ['ob_b', 0],
  ob_a: ['ob_a', 0],
  ib_size: ['ib_size', 0.01],
  ib_r: ['ib_r', 0.25],
  ib_g: ['ib_g', 0.25],
  ib_b: ['ib_b', 0.25],
  ib_a: ['ib_a', 0],
  mv_x: ['nMotionVectorsX', 12],
  mv_y: ['nMotionVectorsY', 9],
  mv_dx: ['mv_dx', 0],
  mv_dy: ['mv_dy', 0],
  mv_l: ['mv_l', 0.9],
  mv_r: ['mv_r', 1],
  mv_g: ['mv_g', 1],
  mv_b: ['mv_b', 1],
  darken: ['bDarken', 0],
  darken_center: ['bDarkenCenter', 0],
  solarize: ['bSolarize', 0],
  invert: ['bInvert', 0],
  wave_mystery: ['fWaveParam', 0],
  brighten: ['bBrighten', 0],
  gamma: ['fGammaAdj', 1],
  wrap: ['bTexWrap', 1],
  wave_a: ['fWaveAlpha', 1],
  wave_mode: ['nWaveMode', 0],
  wave_usedots: ['bWaveDots', 0],
  wave_thick: ['bWaveThick', 0],
  wave_additive: ['bAdditiveWaves', 0],
  wave_brighten: ['bMaximizeWaveColor', 0],
  wave_r: ['wave_r', 1],
  wave_g: ['wave_g', 1],
  wave_b: ['wave_b', 1],
  wave_x: ['wave_x', 0.5],
  wave_y: ['wave_y', 0.5],
  echo_alpha: ['fVideoEchoAlpha', 0],
  echo_zoom: ['fVideoEchoZoom', 1],
  echo_orient: ['nVideoEchoOrientation', 0],
};
const kMotion = ['zoom', 'zoomexp', 'rot', 'warp', 'cx', 'cy', 'dx', 'dy', 'sx', 'sy'];
const kQ = Array.from({ length: 32 }, (_, i) => 'q' + (i + 1));

export function parse_preset(text) {
  const rows = new Map();
  for (const line of text.split(/\r?\n/)) {
    const at = line.indexOf('=');
    if (at < 1) continue;
    rows.set(line.slice(0, at).trim().toLowerCase(), line.slice(at + 1).trim());
  }
  // Read contiguous numbered rows, including empty rows. The original strips
  // line comments and concatenates fragments; a newline is not a semicolon.
  function block(prefix, vertex_outputs) {
    let source = '';
    for (let i = 1; rows.has(prefix + i); ++i) {
      source += rows
        .get(prefix + i)
        .replace(/^`/, '')
        .split(/\/\/|\\\\/)[0];
    }
    return compile_eel(source, vertex_outputs);
  }
  // Keep row boundaries for shader diagnostics and // comments.
  function shader_rows(stage) {
    const source = [];
    for (let i = 1; rows.has(stage + '_' + i); ++i) {
      source.push(rows.get(stage + '_' + i).replace(/^`/, ''));
    }
    return source;
  }
  function number(key, fallback) {
    const value = rows.get(key.toLowerCase());
    return value === undefined || !Number.isFinite(Number(value)) ? fallback : Number(value);
  }
  const defaults = {};
  for (const [name, [key, fallback]] of Object.entries(kSettings))
    defaults[name] = number(key, fallback);
  // Older presets used a boolean before mv_a became a continuous opacity.
  defaults.mv_a = number('mv_a', Math.trunc(number('bMotionVectorsOn', 0)) ? 1 : 0);
  return {
    defaults,
    rating: number('fRating', 3),
    waves: parse_custom_waves(number, block),
    mod_wave_start: number('fModWaveAlphaStart', 0.75),
    mod_wave_end: number('fModWaveAlphaEnd', 0.95),
    mod_wave_alpha: !!number('bModWaveAlphaByVolume', 0),
    shapes: parse_shapes(number, block),
    shaders: { warp: shader_rows('warp'), comp: shader_rows('comp') },
    init: block('per_frame_init_'),
    frame: block('per_frame_'),
    vertex: block('per_pixel_', kMotion),
    shader_amount: number('fShader', 0),
    wave_scale: number('fWaveScale', 1),
    smoothing: number('fWaveSmoothing', 0),
    warp_speed: number('fWarpAnimSpeed', 1),
    warp_scale: number('fWarpScale', 1),
  };
}

// Known-good fallback: no user EEL, geometry, or feedback survives a failed load.
export function create_failed_preset() {
  const preset = parse_preset(`[preset00]
fDecay=0
fWaveAlpha=0
bMotionVectorsOn=0
mv_a=0
ob_a=0
ib_a=0
warp_1=shader_body { ret = float3(0,0,0); }
comp_1=shader_body { ret = float3(0,0,0); }
`);
  preset.waves = [];
  preset.shapes = [];
  preset.failed = true;
  return preset;
}

// The GPU and motion vectors always consume the full mesh. At half resolution
// the evaluated UVs occupy its even rows and columns. Each missing UV lies
// halfway along an edge or the same diagonal used by the feedback pass.
function fill_mesh_midpoints(mesh, mirror_quadrants) {
  const stride = 4 * (kMeshX + 1);
  for (let row = 0; row <= kMeshY; ++row) {
    const odd_row = row % 2 === 1;
    for (let col = odd_row ? 0 : 1; col <= kMeshX; col += odd_row ? 1 : 2) {
      const i = row * stride + col * 4;
      let offset = 4;
      if (odd_row) {
        offset = stride;
        if (col % 2 === 1) {
          const mirrored = mirror_quadrants && ((col - 1 >= kMeshX / 2) !== (row - 1 >= kMeshY / 2));
          offset += mirrored ? 4 : -4;
        }
      }
      mesh[i] = col / kMeshX * 2 - 1;
      mesh[i + 1] = row / kMeshY * 2 - 1;
      mesh[i + 2] = (mesh[i - offset + 2] + mesh[i + offset + 2]) * 0.5;
      mesh[i + 3] = (mesh[i - offset + 3] + mesh[i + offset + 3]) * 0.5;
    }
  }
}

export class PresetState {
  constructor(preset, shared, mirror_quadrants = true) {
    this.preset = preset;
    this.frame_vm = create_vm(shared);
    this.vertex_vm = create_vm(shared);
    this.waves = preset.waves.map((s) => new CustomWave(s, shared));
    this.shapes = preset.shapes.map((shape) => new ShapeState(shape, shared));
    this.after_init = null;
    this.mesh_step = 1;
    this.mirror_quadrants = mirror_quadrants;
    this.mesh_ms = null;
    this.sample_ms = this.sample_mesh_ms = this.sample_count = 0;
    this.mesh = new Float32Array((kMeshX + 1) * (kMeshY + 1) * 4);
  }
  get mesh_x() { return kMeshX / this.mesh_step; }
  get mesh_y() { return kMeshY / this.mesh_step; }

  consider_mesh(frame_ms, fps_limit) {
    if (this.mesh_step === 2) return;
    const budget = 1000 / fps_limit;
    // Pair the preceding mesh measurement with its actual render interval.
    // Ignore startup, fades, cap changes and time spent in a suspended tab.
    if (this.mesh_ms === null || this.sample_budget !== budget || frame_ms <= 0 ||
        frame_ms > Math.max(250, 2 * this.mesh_ms + 2 * budget)) {
      this.sample_ms = this.sample_mesh_ms = this.sample_count = 0;
    } else {
      // Limit any single stall's vote, including preset/JIT warm-up.
      this.sample_ms += Math.min(frame_ms, 3 * budget);
      this.sample_mesh_ms += Math.min(this.mesh_ms, 2 * budget);
      ++this.sample_count;
      if (this.sample_ms >= 500 && this.sample_count >= 4) {
        if (this.sample_ms > this.sample_count * budget * 1.10 &&
            this.sample_mesh_ms > this.sample_count * budget * 0.60 &&
            kMeshX % 2 === 0 && kMeshY % 2 === 0) this.mesh_step = 2;
        this.sample_ms = this.sample_mesh_ms = this.sample_count = 0;
      }
    }
    this.sample_budget = budget;
  }

  update(inputs, aspect_x, aspect_y, measure_mesh = false) {
    const frame = this.frame_vm.vars;
    if (!this.after_init) {
      Object.assign(frame, this.preset.defaults, inputs);
      this.preset.init.run(this.frame_vm);
      this.after_init = {};
      for (const key of [...kQ, 'monitor']) this.after_init[key] = frame[key] ?? 0;
      for (const wave of this.waves) wave.init(inputs, this.after_init);
      for (const shape of this.shapes) shape.init(inputs, this.after_init);
    }
    // The original reloads the preset controls and post-init q values before
    // each frame. User variables such as dx_residual remain in the frame VM.
    Object.assign(frame, this.preset.defaults, inputs, this.after_init);
    this.preset.frame.run(this.frame_vm);
    // "per_pixel" means one EEL call per mesh vertex. Frame and vertex user
    // variables have separate storage; q1..q32 bridge the two programs.
    const start = measure_mesh ? performance.now() : 0;
    this.update_mesh(inputs, aspect_x, aspect_y);
    this.mesh_ms = measure_mesh ? performance.now() - start : null;
    return frame;
  }

  update_mesh(inputs, aspect_x, aspect_y) {
    const pixel = this.vertex_vm.vars;
    const frame = this.frame_vm.vars;
    Object.assign(pixel, inputs);
    for (const key of kQ) pixel[key] = frame[key];
    const time = inputs.time * this.preset.warp_speed;
    const scale = 1 / this.preset.warp_scale;
    const freq0 = 11.68 + 4 * Math.cos(time * 1.413 + 10);
    const freq1 = 8.77 + 3 * Math.cos(time * 1.113 + 7);
    const freq2 = 10.54 + 3 * Math.cos(time * 1.233 + 3);
    const freq3 = 11.49 + 4 * Math.cos(time * 0.933 + 5);
    const vertex = this.preset.vertex;
    const run_vertex = vertex.prepare_mesh?.(this.vertex_vm) ?? vertex.run;
    const step = this.mesh_step;
    for (let row = 0; row <= kMeshY; row += step) {
      for (let col = 0; col <= kMeshX; col += step) {
        let i = 4 * (row * (kMeshX + 1) + col);
        const x = (col / kMeshX) * 2 - 1;
        const y = (row / kMeshY) * 2 - 1;
        const rad = Math.hypot(x * aspect_x, y * aspect_y);
        pixel.x = (x * aspect_x) / 2 + 0.5;
        pixel.y = 0.5 - (y * aspect_y) / 2;
        pixel.rad = rad;
        pixel.ang = Math.atan2(y * aspect_y, x * aspect_x);
        // Restore motion controls so one vertex cannot change its neighbor's zoom.
        for (const key of kMotion) pixel[key] = frame[key];
        run_vertex(this.vertex_vm);
        const zoom = pixel.zoom ** (pixel.zoomexp ** (2 * rad - 1));
        // Initial texture coordinates include zoom, then stretch about the preset center.
        let uv_x = (0.5 + (x * aspect_x) / (2 * zoom) - pixel.cx) / pixel.sx + pixel.cx;
        let uv_y = (0.5 - (y * aspect_y) / (2 * zoom) - pixel.cy) / pixel.sy + pixel.cy;
        // The four oscillators and their phase relationships are part of the preset look.
        uv_x +=
          pixel.warp *
          0.0035 *
          (Math.sin(time * 0.333 + scale * (x * freq0 - y * freq3)) +
            Math.cos(time * 0.753 - scale * (x * freq1 - y * freq2)));
        uv_y +=
          pixel.warp *
          0.0035 *
          (Math.cos(time * 0.375 - scale * (x * freq2 + y * freq1)) +
            Math.sin(time * 0.825 + scale * (x * freq0 + y * freq3)));
        const co = Math.cos(pixel.rot),
          si = Math.sin(pixel.rot),
          du = uv_x - pixel.cx,
          dv = uv_y - pixel.cy;
        // Rotate, translate, then undo the aspect correction. WebGPU samples
        // pixel centers already; the D3D9 half-texel offset does not carry over.
        this.mesh[i++] = x;
        this.mesh[i++] = y;
        this.mesh[i++] = (du * co - dv * si + pixel.cx - pixel.dx - 0.5) / aspect_x + 0.5;
        this.mesh[i++] = (du * si + dv * co + pixel.cy - pixel.dy - 0.5) / aspect_y + 0.5;
      }
    }
    if (step === 2) fill_mesh_midpoints(this.mesh, this.mirror_quadrants);
  }
}
