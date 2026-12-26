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

// Per-preset state and constant registers for ApplyShaderParams in MilkDrop 2.25c.
// WGSL arrays of vec4f use the same 16-byte stride as D3D constant registers.
export const kAutoFadeSeconds = 2.7;
export const kFrameFloats = 112 + 28 * 12;
const random_unit = () => Math.floor(Math.random() * 7381) / 7380;
const random_signed = () => 2 * random_unit() - 1;
const triple = fn => Array.from({ length: 3 }, fn);
const kFastRates = [.329, 1.293, 5.070, 20.051], kFastPhases = [1.2, 3.9, 2.5, 5.4];
const kSlowRates = [.0050, .0085, .0133, .0217], kSlowPhases = [2.7, 5.3, 4.5, 3.8];
const kQNames = Array.from({length:32}, (_,i) => 'q' + (i+1));

export function create_shader_frame() {
  return {
    start: null,
    // Native defaults: blend interval + preset duration + random extra time.
    duration: kAutoFadeSeconds + 16 + .01 * Math.floor(Math.random()*1000),
    random: Array.from({length:4}, random_unit),
    rotations: Array.from({length:20}, (_,i) => ({
      offset: triple(random_signed),
      base: triple(() => random_unit()*6.28),
      speed: triple(() => random_signed() * .9 * (i/8)**3.2),
    })),
  };
}

function write_rotation(out, i, x, y, z, offset) {
  const cx=Math.cos(x), sx=Math.sin(x), cy=Math.cos(y), sy=Math.sin(y);
  const cz=Math.cos(z), sz=Math.sin(z);
  const [tx,ty,tz]=offset;
  // D3DX row-vector order: Rx * Translate * Rz * Ry. Pack its first
  // three columns as vec4s so mul(float4, rot) retains translation via w.
  const dx=tx*cz-ty*sz, dy=tx*sz+ty*cz;
  out.set([
    cz*cy, -cx*sz*cy+sx*sy, sx*sz*cy+cx*sy, dx*cy+tz*sy,
    sz, cx*cz, -sx*cz, dy,
    -cz*sy, cx*sz*sy+sx*cy, -sx*sz*sy+cx*cy, -dx*sy+tz*cy,
  ],112+i*12);
}

export function write_shader_frame(out, preset, used_rotations, frame, inputs, time, w, h, tw, th) {
  // The shader clock restarts with the preset; the roam and rotation clocks do not.
  preset.start ??= time;
  const elapsed=time-preset.start;
  const ax=Math.min(1,w/h), ay=Math.min(1,h/w);
  const mx=Math.log2(w), my=Math.log2(h);
  out.set([ax,ay,1/ax,1/ay],0);
  out.set([elapsed%10000,inputs.fps ?? 0,inputs.frame ?? 0,inputs.progress ?? elapsed/preset.duration],8);
  for (const [i,suffix] of ['', '_att'].entries()) {
    const treb=inputs['treb'+suffix] ?? 0;
    // Native uses the C++ comma operator in the fourth lane: only treble survives.
    out.set([inputs['bass'+suffix] ?? 0,inputs['mid'+suffix] ?? 0,treb,.3333*treb],12+i*4);
  }
  out.set([tw,th,1/tw,1/th],28);
  for (let i=0;i<4;i++) {
    const fast=time*kFastRates[i]+kFastPhases[i], slow=time*kSlowRates[i]+kSlowPhases[i];
    out[32+i]=.5+.5*Math.cos(fast);
    out[36+i]=.5+.5*Math.sin(fast);
    out[40+i]=.5+.5*Math.cos(slow);
    out[44+i]=.5+.5*Math.sin(slow);
    out[88+i]=random_unit();
  }
  out.set([mx,my,(mx+my)/2,0],48);
  for (let i=0;i<32;i++) out[56+i]=frame[kQNames[i]] ?? 0;
  out.set(preset.random,92);
  for (const i of used_rotations) {
    if (i>=20) {
      // Native draws fresh random matrices on each stage's parameter bind.
      write_rotation(out,i,random_unit()*6.28,random_unit()*6.28,random_unit()*6.28,triple(random_unit));
    } else {
      const {base,speed,offset}=preset.rotations[i];
      write_rotation(out,i,base[0]+speed[0]*time,base[1]+speed[1]*time,base[2]+speed[2]*time,offset);
    }
  }
}
