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

// Song-title branch of ShowSongTitleAnim, MilkDrop 2.25c.
const kDuration = 1.7;
const kMaxTitleWidth = 4096;
const kShader = `
@group(0) @binding(0) var glyphs: texture_2d<f32>;
@group(0) @binding(1) var linear_sampler: sampler;
// time, display progress, inverse aspect Y, inverse feedback height
struct TitleParams {
  frame: vec4f,
  // Horizontal UV scale for the cropped mask, unused, native shadow offset XY.
  mask: vec4f,
}
@group(0) @binding(2) var<uniform> params: TitleParams;
struct Vertex { @builtin(position) pos: vec4f, @location(0) uv: vec2f, @location(1) intensity: f32 }
@vertex fn vert(@builtin(vertex_index) i:u32, @builtin(instance_index) layer:u32)->Vertex {
  // Each cell uses the same diagonal as the two triangles in the native mesh.
  let corners = array<u32,6>(0,1,16,1,16,17);
  let cell=i/6u;
  let idx=cell/15u*16u+cell%15u+corners[i%6u];
  let uv=vec2f(f32(idx%16u)/15., (f32(idx/16u)/7.-.5)*.75+.5);
  let frame=params.frame;
  let burn=layer>=2u;
  let p=select(min(frame.y,.9999),1.,burn);
  let time=frame.x;
  // With the native default title size (18), fSizeX reaches its 0.88 cap.
  var xy=(uv*2.-1.)*vec2f(.88,.22);
  if(burn){xy.y+=frame.w;}
  let t=pow(max(0.,1.-p*1.5),1.8)*1.3;
  // Sequential updates are intentional: each sine sees the preceding offset.
  xy.x+=t*.070*sin(time*.31+xy.x*.39-xy.y*1.94);
  xy.x+=t*.044*sin(time*.81-xy.x*1.91+xy.y*.27);
  xy.x+=t*.061*sin(time*1.31+xy.x*.61+xy.y*.74);
  xy.y+=t*.061*sin(time*.37+xy.x*1.83+xy.y*.69);
  xy.y+=t*.070*sin(time*.67+xy.x*.42-xy.y*1.39);
  xy.y+=t*.087*sin(time*1.07+xy.x*3.55+xy.y*.89);
  xy*=1.01/(pow(p,.21)+.01);
  xy.y*=frame.z;
  // Native draws the shadow down/right and the face up/left.
  xy+=select(1.,-1.,layer%2u==1u)*params.mask.zw;
  return Vertex(vec4f(xy.x,-xy.y,0,1),vec2f((uv.x-.5)*params.mask.x+.5,uv.y),trunc(pow(p,.3)*255.)/255.);
}
@fragment fn frag(v:Vertex)->@location(0) vec4f {
  return vec4f(vec3f(textureSample(glyphs,linear_sampler,v.uv).a*v.intensity),1);
}`;

export async function create_song_titles(device, screen_format, feedback_format) {
  const module = device.createShaderModule({ code: kShader });
  const layout = device.createBindGroupLayout({
    entries: [
      { binding: 0, visibility: GPUShaderStage.VERTEX | GPUShaderStage.FRAGMENT, texture: {} },
      { binding: 1, visibility: GPUShaderStage.FRAGMENT, sampler: {} },
      { binding: 2, visibility: GPUShaderStage.VERTEX, buffer: { type: 'uniform' } },
    ],
  });
  const pipeline_layout = device.createPipelineLayout({ bindGroupLayouts: [layout] });
  async function pipelines(format) {
    // The shadow attenuates existing RGB, then the face adds its light.
    return Promise.all(
      [
        { srcFactor: 'zero', dstFactor: 'one-minus-src' },
        { srcFactor: 'one', dstFactor: 'one' },
      ].map((color) =>
        device.createRenderPipelineAsync({
          layout: pipeline_layout,
          vertex: { module, entryPoint: 'vert' },
          fragment: {
            module,
            entryPoint: 'frag',
            targets: [
              {
                format,
                blend: {
                  color,
                  alpha: { srcFactor: 'zero', dstFactor: 'one' },
                },
              },
            ],
          },
          primitive: { topology: 'triangle-list' },
        }),
      ),
    );
  }
  const [screen, feedback] = await Promise.all([
    pipelines(screen_format),
    pipelines(feedback_format),
  ]);
  const sampler = device.createSampler({ minFilter: 'linear', magFilter: 'linear' });
  const uniforms = device.createBuffer({
    size: 32,
    usage: GPUBufferUsage.UNIFORM | GPUBufferUsage.COPY_DST,
  });
  const params = new Float32Array(8);
  let texture,
    group,
    cached_text,
    cached_layout_width,
    text = '',
    start = null,
    active = false,
    burn = false;
  function rasterize(layout_width) {
    const canvas = document.createElement('canvas');
    const ctx = canvas.getContext('2d');
    const font = `italic ${(18 * layout_width) / 256}px "Times New Roman", serif`;
    ctx.font = font;
    let label = text;
    if (ctx.measureText(label).width > layout_width) {
      // Fit an ellipsis without splitting surrogate pairs in filenames.
      const chars = Array.from(label);
      let lo = 0,
        hi = chars.length;
      while (lo < hi) {
        const mid = Math.ceil((lo + hi) / 2);
        if (ctx.measureText(chars.slice(0, mid).join('') + '...').width <= layout_width) lo = mid;
        else hi = mid - 1;
      }
      label = chars.slice(0, lo).join('') + '...';
    }
    // Keep the native layout and mesh. Only allocate the centered strip that
    // contains ink, including italic overhang and transparent filtering guards.
    ctx.textAlign = 'center';
    const ink = ctx.measureText(label);
    const radius = Math.max(ink.actualBoundingBoxLeft, ink.actualBoundingBoxRight);
    const width = Math.min(layout_width, 2 * Math.ceil(radius + 2));
    canvas.width = width;
    canvas.height = Math.max(1, Math.round(layout_width / 4));
    // Resizing the canvas resets the drawing state.
    ctx.font = font;
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillStyle = 'white';
    ctx.fillText(label, width / 2, canvas.height / 2);
    texture?.destroy();
    texture = device.createTexture({
      size: [width, canvas.height],
      format: 'rgba8unorm',
      usage:
        GPUTextureUsage.TEXTURE_BINDING |
        GPUTextureUsage.COPY_DST |
        GPUTextureUsage.RENDER_ATTACHMENT,
    });
    device.queue.copyExternalImageToTexture({ source: canvas }, { texture }, [
      width,
      canvas.height,
    ]);
    group = device.createBindGroup({
      layout,
      entries: [
        { binding: 0, resource: texture.createView() },
        { binding: 1, resource: sampler },
        { binding: 2, resource: { buffer: uniforms } },
      ],
    });
    cached_text = text;
    cached_layout_width = layout_width;
  }
  return {
    launch(label) {
      text = label || '';
      start = null;
      active = false;
      burn = false;
    },
    prepare(time, width, height, screen_width, screen_height) {
      active = Boolean(text);
      if (!active) return;
      const long_edge = Math.max(width, height);
      // Use backing-store pixels (already adjusted for Retina). The feedback
      // grid supplies a floor so that a small window still gets a clean burn.
      const layout_width = Math.min(
        kMaxTitleWidth,
        device.limits.maxTextureDimension2D,
        Math.max(long_edge, Math.ceil(Math.hypot(screen_width, screen_height))),
      );
      if (text !== cached_text || layout_width !== cached_layout_width) rasterize(layout_width);
      start ??= time;
      const p = Math.max(0, (time - start) / kDuration);
      burn = p >= 1;
      params.set([time, Math.min(p, 1), Math.max(1, width / height), 1 / height]);
      // Shadow spacing belongs to the original layout, independent of mask density.
      params.set([layout_width / texture.width, 0, 2 / long_edge, 2 / Math.max(1, Math.floor(long_edge / 4))], 4);
      device.queue.writeBuffer(uniforms, 0, params);
    },
    draw(pass, into_feedback) {
      if (!active || (into_feedback && !burn)) return;
      const stages = into_feedback ? feedback : screen;
      for (let layer = 0; layer < 2; layer++) {
        pass.setPipeline(stages[layer]);
        pass.setBindGroup(0, group);
        pass.draw(15 * 7 * 6, 1, 0, layer + (into_feedback ? 2 : 0));
      }
      // On the final frame native draws BOTH the burn and the final overlay.
      // Retire only after presentation; the next warp carries the imprint.
      if (!into_feedback && burn) text = '';
    },
  };
}
