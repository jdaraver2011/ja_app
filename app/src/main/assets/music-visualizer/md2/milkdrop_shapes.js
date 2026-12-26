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

const kDefaults = {
  sides: 4,
  additive: 0,
  thick: 0,
  textured: 0,
  num_inst: 1,
  tex_zoom: 1,
  tex_ang: 0,
  x: 0.5,
  y: 0.5,
  rad: 0.1,
  ang: 0,
  r: 1,
  g: 0,
  b: 0,
  a: 1,
  r2: 0,
  g2: 1,
  b2: 0,
  a2: 0,
  border_r: 1,
  border_g: 1,
  border_b: 1,
  border_a: 0.1,
};

export function parse_shapes(number, block) {
  const shapes = [];
  for (let slot = 0; slot < 4; slot++) {
    const prefix = 'shapecode_' + slot + '_';
    if (!number(prefix + 'enabled', 0)) continue;
    const defaults = {};
    for (const [key, fallback] of Object.entries(kDefaults))
      defaults[key] = number(prefix + (key === 'thick' ? 'thickOutline' : key), fallback);
    defaults.num_inst = Math.trunc(defaults.num_inst);
    shapes.push({
      slot,
      defaults,
      init: block('shape_' + slot + '_init'),
      frame: block('shape_' + slot + '_per_frame'),
    });
  }
  return shapes;
}

export class ShapeState {
  constructor(preset, shared) {
    this.preset = preset;
    this.vm = create_vm(shared);
    this.reset_values = { ...preset.defaults };
    for (const key of kT) this.reset_values[key] = 0;
  }
  load_inputs(inputs, frame) {
    for (const key of kInputs) this.reset_values[key] = inputs[key] ?? 0;
    for (const key of kQ) this.reset_values[key] = frame[key] ?? 0;
  }
  init(inputs, post_init_q) {
    this.load_inputs(inputs, post_init_q);
    Object.assign(this.vm.vars, this.reset_values, { instance: 0 });
    this.preset.init.run(this.vm);
    for (const key of kT) this.reset_values[key] = this.vm.vars[key];
    this.reset_keys = Object.keys(this.reset_values);
  }
  evaluate(inputs, frame, visit) {
    this.load_inputs(inputs, frame);
    const vars = this.vm.vars;
    // Reload controls, q and post-init t before *every* instance. Other
    // user variables live in the same shape VM across instances and frames.
    for (let i = 0; i < this.preset.defaults.num_inst; i++) {
      for (const key of this.reset_keys) vars[key] = this.reset_values[key];
      vars.instance = i;
      this.preset.frame.run(this.vm);
      visit(vars);
    }
  }
}

// Two position floats, four packed color bytes, and two texture coordinates.
export const kShapeStride = 20;
export class ShapeGeometry {
  constructor() {
    this.data = new Float32Array(0);
    this.ring = new Float32Array(202);
    this.uv_ring = new Float32Array(202);
    this.batches = [];
    this.count = 0;
  }
  clear() {
    this.count = 0;
    this.batches.length = 0;
  }
  reserve(count) {
    const required = (this.count + count) * (kShapeStride / 4);
    if (required <= this.data.length) return;
    const next = new Float32Array(Math.max(256, required, this.data.length * 2));
    next.set(this.data);
    this.data = next;
    this.colors = new Uint32Array(next.buffer);
  }
  vertex(x, y, color, u = 0, v = 0) {
    const offset = this.count++ * (kShapeStride / 4);
    this.data[offset] = x;
    this.data[offset + 1] = y;
    this.colors[offset + 2] = color;
    this.data[offset + 3] = u;
    this.data[offset + 4] = v;
  }
  batch(lines, additive, count, textured = false) {
    // Only adjacent compatible primitives can be merged: translucent fills
    // and outlines must keep their instance and slot order.
    const last = this.batches.at(-1);
    if (last && last.lines === lines && last.additive === additive && last.textured === textured)
      last.count += count;
    else this.batches.push({ lines, additive, textured, first: this.count, count });
  }
  append(v, width, height) {
    const sides = Math.max(3, Math.min(100, Math.trunc(v.sides)));
    // DrawCustomShapes emits legacy Y, then PrepareFor2DDrawing projects it
    // with a negative ortho height. Apply that projection to the center and
    // rim here. Omitting it reflects each feedback copy and cancels rotation
    // on the next frame. Texture V already increases down the feedback image.
    const x = 2 * v.x - 1,
      y = 2 * v.y - 1;
    const center = rgba(v.r, v.g, v.b, v.a),
      edge = rgba(v.r2, v.g2, v.b2, v.a2);
    const fill = center >>> 24 !== 0 || edge >>> 24 !== 0;
    const outline = v.border_a > 0 && rgba(0, 0, 0, v.border_a) >>> 24 !== 0;
    if (!fill && !outline) return;
    const additive = !!Math.trunc(v.additive);
    const copies = Math.trunc(v.thick) ? 4 : 1;
    this.reserve(sides * ((fill ? 3 : 0) + (outline ? 2 * copies : 0)));
    // The original applies m_fAspectY only to X, including in portrait.
    const aspect_y = Math.min(1, height / width);
    const x_radius = v.rad * aspect_y;
    const textured = !!Math.trunc(v.textured);
    for (let j = 0; j < sides; j++) {
      const angle = (j / sides) * (2 * Math.PI) + v.ang + Math.PI * 0.25;
      this.ring[2 * j] = x + x_radius * Math.cos(angle);
      this.ring[2 * j + 1] = y - v.rad * Math.sin(angle);
      if (textured) {
        // The UV ring has its own angle, independent of the polygon angle.
        const uv_angle = (j / sides) * (2 * Math.PI) + v.tex_ang + Math.PI * 0.25;
        this.uv_ring[2 * j] = 0.5 + ((0.5 * Math.cos(uv_angle)) / v.tex_zoom) * aspect_y;
        this.uv_ring[2 * j + 1] = 0.5 + (0.5 * Math.sin(uv_angle)) / v.tex_zoom;
      }
    }
    this.ring[2 * sides] = this.ring[0];
    this.ring[2 * sides + 1] = this.ring[1];
    if (textured) {
      this.uv_ring[2 * sides] = this.uv_ring[0];
      this.uv_ring[2 * sides + 1] = this.uv_ring[1];
    }
    if (fill) {
      this.batch(false, additive, sides * 3, textured);
      for (let j = 0; j < 2 * sides; j += 2) {
        this.vertex(x, y, center, 0.5, 0.5);
        this.vertex(this.ring[j], this.ring[j + 1], edge, this.uv_ring[j], this.uv_ring[j + 1]);
        this.vertex(
          this.ring[j + 2],
          this.ring[j + 3],
          edge,
          this.uv_ring[j + 2],
          this.uv_ring[j + 3],
        );
      }
    }
    if (outline) {
      const color = rgba(v.border_r, v.border_g, v.border_b, v.border_a);
      this.batch(true, additive, sides * 2 * copies);
      for (let i = 0; i < copies; i++) {
        const dx = i === 1 || i === 2 ? 2 / width : 0,
          dy = i >= 2 ? -2 / height : 0;
        for (let j = 0; j < 2 * sides; j += 2) {
          this.vertex(this.ring[j] + dx, this.ring[j + 1] + dy, color);
          this.vertex(this.ring[j + 2] + dx, this.ring[j + 3] + dy, color);
        }
      }
    }
  }
}
