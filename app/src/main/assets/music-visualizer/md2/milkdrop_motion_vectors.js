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
import { rgba } from './milkdrop_elements.js';

// Draw independent segments into last frame's feedback before warping it.
export function build_motion_vectors(geometry, state, mesh, width, height) {
  geometry.clear();
  const nx = Math.min(64, Math.trunc(state.mv_x));
  const ny = Math.min(48, Math.trunc(state.mv_y));
  if (!mesh || !(state.mv_a >= 0.001 && nx > 0 && ny > 0)) return;

  // Fractional grid counts change spacing. The native cap is applied only
  // when the integer count overflows (64.5 retains its fractional part).
  const span_x = (Math.trunc(state.mv_x) > 64 ? nx : state.mv_x) - 0.75;
  const span_y = (Math.trunc(state.mv_y) > 48 ? ny : state.mv_y) - 0.75;
  const color = rgba(state.mv_r, state.mv_g, state.mv_b, state.mv_a);
  const min_len = 1 / width;
  geometry.reserve(nx * ny * 2);
  for (let y = 0; y < ny; y++) {
    const fy = (y + 0.25) / span_y - state.mv_dy;
    if (!(fy > 0.0001 && fy < 0.9999)) continue;
    const gy = fy * kMeshY;
    const row = Math.floor(gy);
    const ty = gy - row;
    for (let x = 0; x < nx; x++) {
      const fx = (x + 0.25) / span_x + state.mv_dx;
      if (!(fx > 0.0001 && fx < 0.9999)) continue;
      const gx = fx * kMeshX;
      const col = Math.floor(gx);
      const tx = gx - col;
      const i = 4 * (row * (kMeshX + 1) + col) + 2;
      const j = i + 4 * (kMeshX + 1);
      // Native interpolation is bilinear even though the warp draws triangles.
      const w00 = (1 - tx) * (1 - ty),
        w10 = tx * (1 - ty);
      const w01 = (1 - tx) * ty,
        w11 = tx * ty;
      const u = mesh[i] * w00 + mesh[i + 4] * w10 + mesh[j] * w01 + mesh[j + 4] * w11;
      const v = mesh[i + 1] * w00 + mesh[i + 5] * w10 + mesh[j + 1] * w01 + mesh[j + 5] * w11;
      // WebGPU's warp mesh omits D3D9's half texel. Restore it here because
      // ReversePropagatePoint reads its numerical value to determine length.
      let dx = (u + 0.5 / width - fx) * state.mv_l;
      let dy = (1 - v - 0.5 / height - fy) * state.mv_l;
      const length = Math.hypot(dx, dy);
      if (length <= min_len) {
        if (length > 1e-8) {
          dx *= min_len / length;
          dy *= min_len / length;
        } else {
          dx = dy = min_len;
        }
      }
      // The fixed-function projection has a negative height.
      geometry.vertex(2 * fx - 1, 1 - 2 * fy, color);
      geometry.vertex(2 * (fx + dx) - 1, 1 - 2 * (fy + dy), color);
    }
  }
}
