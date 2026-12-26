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

import { kMeshX, kMeshY } from './milkdrop_preset.js';

export function create_blend_pattern(width, height, random = Math.random) {
  const stride = kMeshX + 1;
  const field = new Float32Array(stride * (kMeshY + 1));
  const ax = Math.min(1, width / height), ay = Math.min(1, height / width);
  const type = Math.floor(random() * 3);
  let band;
  if (type === 1) {
    band = .12 + .13 * random();
    const cell = (x, y) => y * stride + x;
    const jitter = () => 2 * random() - 1;
    function plasma(x0, x1, y0, y1, spread) {
      const xm = (x0 + x1) >> 1, ym = (y0 + y1) >> 1;
      const a = field[cell(x0,y0)], b = field[cell(x1,y0)];
      const c = field[cell(x0,y1)], d = field[cell(x1,y1)];
      // Adjacent rectangles share edge midpoints. Only the first one writes them.
      if (y1 - y0 >= 2) {
        if (!x0) field[cell(x0,ym)] = (a+c)/2 + jitter()*spread*ay;
        field[cell(x1,ym)] = (b+d)/2 + jitter()*spread*ay;
      }
      if (x1 - x0 >= 2) {
        if (!y0) field[cell(xm,y0)] = (a+b)/2 + jitter()*spread*ax;
        field[cell(xm,y1)] = (c+d)/2 + jitter()*spread*ax;
      }
      if (x1 - x0 < 2 || y1 - y0 < 2) return;
      field[cell(xm,ym)] = (a+b+c+d)/4 + jitter()*spread;
      plasma(x0,xm,y0,ym,spread/2);
      plasma(xm,x1,y0,ym,spread/2);
      plasma(x0,xm,ym,y1,spread/2);
      plasma(xm,x1,ym,y1,spread/2);
    }
    for (const y of [0,kMeshY]) for (const x of [0,kMeshX]) field[cell(x,y)] = random();
    plasma(0,kMeshX,0,kMeshY,.25);
    const low = Math.min(...field), span = Math.max(...field) - low || 1;
    for (let i = 0; i < field.length; ++i) field[i] = (field[i] - low) / span;
  } else {
    const angle = random() * 6.28;
    const vx = Math.cos(angle), vy = Math.sin(angle);
    const inward = random() < .5;
    band = type === 0 ? .1 + .2 * random() : .02 + .14 * random() + .34 * random();
    for (let y = 0; y <= kMeshY; ++y) {
      for (let x = 0; x <= kMeshX; ++x) {
        const u = x / kMeshX, v = y / kMeshY;
        const radius = Math.SQRT2 * Math.hypot((u-.5)*ax, (v-.5)*ay);
        field[y*stride+x] = type === 0
          ? .5 + ((u*ax-.5)*vx + (v*ay-.5)*vy) / Math.SQRT2
          : inward ? radius : 1-radius;
      }
    }
  }
  // The overlay draws the outgoing image, so store the complement of native alpha.
  const opacity = new Float32Array(field.length);
  return progress => {
    for (let i = 0; i < field.length; ++i) {
      opacity[i] = Math.max(0, Math.min(1, (1 + band - field[i] - progress*(1+band)) / band));
    }
    return opacity;
  };
}

// ComputeGridAlphaValues feeds the same interpolated UVs to both warp shaders.
// PresetState rebuilds both meshes next frame, so mixing them in place is safe.
export function blend_warp_meshes(incoming, outgoing, opacity) {
  const stride = kMeshX + 1;
  for (let row = 0; row <= kMeshY; ++row) {
    for (let col = 0; col <= kMeshX; ++col) {
      // Mesh row zero is the bottom of the screen; wipe row zero is the top.
      const weight = opacity[(kMeshY - row) * stride + col];
      const u = 4 * (row * stride + col) + 2;
      for (let i = u; i <= u + 1; ++i) {
        // Avoid 0 * NaN when only one preset contributes at this vertex.
        if (weight === 1) incoming[i] = outgoing[i];
        else if (weight > 0) incoming[i] += (outgoing[i] - incoming[i]) * weight;
        outgoing[i] = incoming[i];
      }
    }
  }
}
