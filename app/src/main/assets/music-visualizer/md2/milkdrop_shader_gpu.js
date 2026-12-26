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

// Programmable warp/composite stages and three progressively blurred feedback levels.
import { translate_shader } from './milkdrop_shader.js';

import { write_shader_frame, kFrameFloats } from './milkdrop_shader_frame.js';

import { create_texture_loader, noise_specs } from './milkdrop_textures.js';

const kInterface = `
struct ShaderInputs { c:array<vec4f,14>, q:array<vec4f,8>, random:vec4f, preset_random:vec4f, shade:array<vec4f,4>, rot:array<mat3x4f,28> }
@group(0) @binding(0) var<uniform> u: ShaderInputs;
`;

// The programmable composite in 2.25c uses a center-dense 32 x 24 mesh.
// Duplicate both center axes so triangles never interpolate across the angle wrap.
const kCompX = 32, kCompY = 24;
function comp_coordinate(i, count) {
  const t = 2 * (i - Math.floor(i / (count / 2))) / (count - 2) - 1;
  return .5 + .5 * t * t * t;
}
function composite_mesh(width, height) {
  const data = new Float32Array(kCompX * kCompY * 4);
  const indices = [];
  for (let j = 0; j < kCompY; j++) {
    const v = comp_coordinate(j, kCompY);
    for (let i = 0; i < kCompX; i++) {
      const u = comp_coordinate(i, kCompX);
      const px = (2*u-1)*width, py = (2*v-1)*height;
      let angle = Math.atan2(py, px);
      if (angle < 0) angle += 2*Math.PI;
      if (py === 0 && px > 0 && j < kCompY/2) angle = 2*Math.PI;
      if (px === 0 && py === 0) {
        // At the four coincident center vertices, use each quadrant's bisector.
        angle = Math.PI * (j < kCompY/2 ? (i < kCompX/2 ? 1.25 : 1.75)
                                         : (i < kCompX/2 ? .75 : .25));
      }
      const a = j*kCompX+i, b = a+kCompX;
      data.set([u,v,Math.hypot(px,py)/Math.hypot(width,height),angle], a*4);
      if (i === kCompX-1 || j === kCompY-1 || i === kCompX/2-1 || j === kCompY/2-1) continue;
      const flip = Number(i < kCompX/2) + Number(j < kCompY/2) + Number(i === kCompX/2 && j === kCompY/2);
      if (flip % 2) indices.push(a,a+1,b+1,b+1,b,a);
      else indices.push(b,a,a+1,a+1,b+1,b);
    }
  }
  return { data, indices: new Uint16Array(indices) };
}

const kPresetVertices = kInterface + `
struct PresetVertex {
  @builtin(position) pos:vec4f, @location(0) uv:vec2f,
  @location(1) polar:vec2f, @location(2) original:vec2f, @location(3) hue:vec3f,
}
@vertex fn warp_vertex(@location(0) xy:vec2f, @location(1) uv:vec2f,
                       @builtin(instance_index) half_index:u32) -> PresetVertex {
  let p=xy*u.c[7].xy/max(u.c[7].x,u.c[7].y);
  var angle=0.;
  if (p.x!=0. || p.y!=0.) { angle=atan2(p.y,p.x); }
  // WarpedBlit_Shaders assigns the left center row opposite signs for each half.
  if (xy.y==0. && xy.x<0.) { angle=select(-3.14159265,3.14159265,half_index==1u); }
  let original=xy*vec2f(.5,-.5)+.5;
  return PresetVertex(vec4f(xy,0,1),uv,vec2f(length(p),angle),original,vec3f(1));
}
@vertex fn comp_vertex(@location(0) uv:vec2f, @location(1) polar:vec2f) -> PresetVertex {
  // Native hue interpolation uses the half-texel-shifted D3D position;
  // pack to diffuse bytes at each mesh vertex before raster interpolation.
  let xy=uv-.5*u.c[7].zw;
  let top=mix(u.shade[1].rgb,u.shade[0].rgb,xy.x);
  let bottom=mix(u.shade[3].rgb,u.shade[2].rgb,xy.x);
  let hue=vec3f(vec3u(vec3i(trunc(255.*mix(top,bottom,xy.y)))) & vec3u(255))/255.;
  return PresetVertex(vec4f(uv*vec2f(2,-2)+vec2f(-1,1),0,1),uv,polar,uv,hue);
}`;

// MilkDrop combines adjacent taps into bilinear fetches. Horizontal uses four
// symmetric pairs, vertical uses two, with offsets measured in source texels.
const kBlurShader = `
struct BlurParams { sizes:vec4f, scale:f32, bias:f32, edge_darken:f32, pad:f32 }
@group(0) @binding(0) var<uniform> u: BlurParams;
@group(0) @binding(1) var source: texture_2d<f32>;
@group(0) @binding(2) var linear_sampler: sampler;
fn pair(uv:vec2f, offset:vec2f)->vec3f {
  return textureSample(source,linear_sampler,uv+offset).rgb+
         textureSample(source,linear_sampler,uv-offset).rgb;
}
@fragment fn horizontal(@location(0) uv:vec2f)->@location(0) vec4f {
  let texel=1./vec2f(textureDimensions(source));
  // In D3D9 the first output pixel's interpolated UV was zero. Convert
  // that convention before applying the +1 source-texel phase in blur1_ps.
  let center=uv+vec2f(-1,1)*.5/u.sizes.xy+texel*vec2f(1,-1);
  let dx=vec2f(texel.x,0);
  let rgb=(pair(center,dx*(2.*3.8/7.8))*7.8+
           pair(center,dx*(2.+2.*2.9/6.4))*6.4+
           pair(center,dx*(4.+2.*1.2/3.1))*3.1+
           pair(center,dx*(6.+2.*0.3/1.))*1.)/(2.*18.3);
  return vec4f(rgb*u.scale+u.bias,1);
}
@fragment fn vertical(@location(0) uv:vec2f)->@location(0) vec4f {
  let texel=1./vec2f(textureDimensions(source));
  // Both D3D blur passes flip V. Composing the two flips preserves the
  // output orientation but reverses the vertical source offset of pass one.
  let raw=uv-vec2f(.5)/u.sizes.zw;
  let center=raw+vec2f(texel.x,0);
  let dy=vec2f(0,texel.y);
  let rgb=(pair(center,dy*(2.*6.4/14.2))*14.2+
           pair(center,dy*(2.+2.*1./4.1))*4.1)/(2.*18.3);
  let edge=max(0.,min(min(raw.x,raw.y),1.-max(raw.x,raw.y)));
  return vec4f(rgb*mix(1.-u.edge_darken,1.,saturate(5.*sqrt(edge))),1);
}`;

export async function create_shader_renderer(
  device,
  vertex_module,
  mesh_layout,
  screen_format,
  samplers,
  textures,
) {
  const inputs = device.createBuffer({
    size: kFrameFloats * 4,
    usage: GPUBufferUsage.UNIFORM | GPUBufferUsage.COPY_DST | GPUBufferUsage.COPY_SRC,
  });
  const values = new Float32Array(kFrameFloats);
  // Each queued level needs its own constants until all six draws finish.
  const blur_inputs = Array.from({ length: 3 }, () => device.createBuffer({
    size: 32, usage: GPUBufferUsage.UNIFORM | GPUBufferUsage.COPY_DST,
  }));
  const blur_values = new Float32Array(8);
  const resolve_texture=create_texture_loader(device, textures);
  const modes=['fw','fc','pw','pc'];
  const filters=modes.map(mode=>{
    const filter=mode[0]==='f'?'linear':'nearest';
    const address=mode[1]==='w'?'repeat':'clamp-to-edge';
    return device.createSampler({magFilter:filter,minFilter:filter,mipmapFilter:filter,
      addressModeU:address,addressModeV:address,addressModeW:address});
  });
  const preset_vertices = device.createShaderModule({ code: kPresetVertices });
  const comp_vertices = device.createBuffer({
    size: kCompX*kCompY*16, usage: GPUBufferUsage.VERTEX | GPUBufferUsage.COPY_DST,
  });
  const comp_count = (kCompX-2)*(kCompY-2)*6;
  const comp_indices = device.createBuffer({
    size: comp_count*2, usage: GPUBufferUsage.INDEX | GPUBufferUsage.COPY_DST,
  });
  function draw_composite(pass) {
    pass.setVertexBuffer(0, comp_vertices);
    pass.setIndexBuffer(comp_indices, 'uint16');
    pass.drawIndexed(comp_count);
  }
  const blur_module = device.createShaderModule({ code: kBlurShader });
  function pipeline(module, fragment, warp, format, layout = 'auto') {
    const preset = layout !== 'auto';
    return device.createRenderPipelineAsync({
      layout,
      vertex: {
        module: preset ? preset_vertices : vertex_module,
        entryPoint: preset ? (warp ? 'warp_vertex' : 'comp_vertex') : 'screen_vertex',
        buffers: preset ? mesh_layout : [],
      },
      fragment: { module, entryPoint: fragment, targets: [{ format }] },
    });
  }
  const blur_pipelines = await Promise.all(
    ['horizontal', 'vertical'].map((entry) => pipeline(blur_module, entry, false, 'rgba8unorm')),
  );
  let layers = [],
    width = 0,
    height = 0;

  function resize(w, h) {
    const geometry = composite_mesh(w,h);
    device.queue.writeBuffer(comp_vertices, 0, geometry.data);
    device.queue.writeBuffer(comp_indices, 0, geometry.indices);
    width = w;
    height = h;
    for (const layer of layers) layer.tex.destroy();

    layers = [];
    for (let i = 0; i < 6; i++) {
      // Native long edges at 1024: 512, 256, 128, 128, 64, 64.
      if (i < 2 || i % 2 === 0) {
        w = Math.max(16, Math.floor(w / 2));
        h = Math.max(16, Math.floor(h / 2));
      }
      const size = [Math.floor((w + 3) / 16) * 16, Math.floor((h + 3) / 4) * 4];
      const tex = device.createTexture({
        size,
        format: 'rgba8unorm',
        usage: GPUTextureUsage.TEXTURE_BINDING | GPUTextureUsage.RENDER_ATTACHMENT,
      });
      layers.push({ tex, view: tex.createView(), size });
    }
  }
  async function compile_stage(rows, name, stage, preset_dir) {
    if (!rows.length) return null;
    const translation = translate_shader(rows, name, stage);
    const { blur_level, rotations, textures } = translation;
    const warp = stage === 'warp';
    if (textures.length>device.limits.maxSampledTexturesPerShaderStage)
      throw Error(name+', '+stage+': too many sampled textures');
    const entries=[{binding:0, visibility:GPUShaderStage.VERTEX|GPUShaderStage.FRAGMENT, buffer:{}}];
    const declarations=[];
    for (const [i,mode] of modes.entries()) {
      entries.push({binding:i+1,visibility:GPUShaderStage.FRAGMENT,sampler:{}});
      declarations.push(`@group(0) @binding(${i+1}) var filter_${mode}: sampler;`);
    }
    const views=await Promise.all(textures.map(async ({root,index})=>{
      const binding=5+index;
      const dim=noise_specs[root]?.[2]===3?'3d':'2d';
      entries.push({binding,visibility:GPUShaderStage.FRAGMENT,texture:{viewDimension:dim}});
      declarations.push(`@group(0) @binding(${binding}) var image_${index}: texture_${dim}<f32>;`);
      if (root==='main' || /^blur[123]$/.test(root)) return null;
      try { return await resolve_texture(root,preset_dir); }
      catch(e) { throw Error(name+', '+stage+' sampler_'+root+': '+e.message); }
    }));
    // Capture layout errors as local compilation failures, not fatal GPU errors.
    device.pushErrorScope('validation');
    let layout, pipeline_layout, layout_error;
    try {
      layout = device.createBindGroupLayout({entries});
      pipeline_layout = device.createPipelineLayout({bindGroupLayouts:[layout]});
    } finally {
      layout_error = await device.popErrorScope();
    }
    if (layout_error) throw new Error(name + ', ' + stage + ': ' + layout_error.message);
    const header = kInterface + declarations.join('\n') + '\n';
    const entry = `@fragment fn preset_pixel(@location(0) input_uv:vec2f, @location(1) polar:vec2f,
      @location(2) original_uv:vec2f, @location(3) hue:vec3f)->@location(0) vec4f {
      // Native rad and ang name lanes of a by-value input. Separate scalar
      // locals also let an HLSL out argument take either one's address in WGSL.
      var radius=polar.x;
      var angle=polar.y;
      var uv=input_uv;
      var ret=vec3f(0);`;
    // Keep one record per emitted line so helper diagnostics retain preset row numbers.
    async function build_module({module_rows, statements}) {
      const source_rows = [...module_rows, ...entry.split('\n').map(text => ({text})), ...statements];
      const code = header + source_rows.map(s => s.text).join('\n') + '\nreturn vec4f(ret,1);\n}';
      // A rejected preset is a local load error. Capture shader validation here
      // so it cannot also reach the renderer's fatal uncaptured-error handler.
      // Pop before awaiting: warp and composite may compile concurrently.
      device.pushErrorScope('validation');
      const module = device.createShaderModule({ code, label: name + ' ' + stage });
      const [validation, info] = await Promise.all([
        device.popErrorScope(),
        module.getCompilationInfo(),
      ]);
      return {module, validation, source_rows, error:info.messages.find(m => m.type === 'error')};
    }
    let {module, validation, source_rows, error} = await build_module(translation);
    if (error && /textureSample.*uniform control flow/i.test(error.message)) {
      // Keep every valid shader on its original path. The retry moves reads
      // within the same stage and reuses its texture bindings and random picks.
      ({module, validation, source_rows, error} =
        await build_module(translate_shader(rows, name, stage, true)));
    }
    if (error) {
      const index = error.lineNum - header.split('\n').length;
      const row = source_rows[index]?.line;
      throw new Error(
        name +
          ', ' +
          stage +
          (row ? '_' + row : '') +
          ': ' +
          error.message +
          (row ? '\n' + rows[row - 1] : ''),
      );
    }
    if (validation) throw new Error(name + ', ' + stage + ': ' + validation.message);
    return {
      pipeline: await pipeline(
        module,
        'preset_pixel',
        warp,
        warp ? 'rgba8unorm' : screen_format,
        pipeline_layout,
      ),
      blur_level, rotations, textures, views, layout, groups:new WeakMap(),
    };
  }
  async function compile_shader(rows, name, stage, path = name) {
    const folder = path.split('/').slice(0, -1).map(encodeURIComponent);
    const preset_dir = ['presets', ...folder, ''].join('/');
    return compile_stage(rows, name, stage, preset_dir);
  }

  async function compile(preset, name, path=name) {
    // The standalone browser uses catalog-relative names. Embeds can load a
    // preset by absolute URL and keep companion images beside that file.
    const preset_dir = path instanceof URL ? new URL('.', path).href :
      ['presets', ...path.split('/').slice(0, -1).map(encodeURIComponent), ''].join('/');
    const [warp, comp] = await Promise.all(
      ['warp', 'comp'].map((s) => compile_stage(preset.shaders[s], name, s, preset_dir)),
    );
    // Per-activation shader_frame is created by milkdrop.js, not cached here.
    return { warp, comp,
      rotations: new Set([...(warp?.rotations ?? []), ...(comp?.rotations ?? [])]) };
  }
  function update(frame, blur_level, time, program, live_inputs, display_width, display_height) {
    write_shader_frame(values,program.shader_frame,program.rotations,frame,live_inputs,time,
      display_width,display_height,width,height);
    for (let i = 0; i < 4; i++) {
      const r = .6+.3*Math.sin(time*30*.0143+3+i*21);
      const g = .6+.3*Math.sin(time*30*.0107+1+i*13);
      const b = .6+.3*Math.sin(time*30*.0129+6+i*9);
      const scale = .5/Math.max(r,g,b);
      values.set([.5+r*scale,.5+g*scale,.5+b*scale,1],96+i*4);
    }
    let previous_min = 0, previous_span = 1;
    let native_min, native_max;
    for (let i = 0; i < 3; i++) {
      let low = frame[`blur${i + 1}_min`], high = frame[`blur${i + 1}_max`];
      native_min = i ? Math.max(native_min,low) : low;
      native_max = i ? Math.min(native_max,high) : high;
      // GetSafeBlurMinMax writes the SAME endpoint twice for a narrow range.
      // Preserve that visible shader value; keep the blur encoder divisor safe below.
      if (native_max-native_min < .1) native_min = native_max = (native_max+native_min)*.5-.05;
      if (i > 0) {
        low = Math.max(previous_min, low);
        high = Math.min(previous_min + previous_span, high);
      }
      // Follow GetSafeBlurMinMax's stated minimum separation. The 2.25c
      // narrow-range branch accidentally assigns the same endpoint twice.
      const span = Math.max(.1, high - low);
      const minimum = (high + low - span) / 2;
      values[20 + i*2] = native_max-native_min;
      values[21 + i*2] = native_min;
      const limits = i === 0 ? 26 : 52 + (i-1)*2;
      values[limits] = native_min;
      values[limits+1] = native_max;
      // The input to the next pair is already encoded in the previous
      // level's range. Only the first vertical pass darkens the edges.
      if (i < blur_level) {
        blur_values.set([...layers[i * 2].size, ...layers[i * 2 + 1].size,
          previous_span / span, (previous_min - minimum) / span,
          i === 0 ? frame.blur1_edge_darken : 0, 0]);
        device.queue.writeBuffer(blur_inputs[i], 0, blur_values);
      }
      previous_min = minimum;
      previous_span = span;
    }
    device.queue.writeBuffer(inputs, 0, values);
  }
  // Unqualified sampler_main in a preset shader is bilinear and wrapping.
  // The frame's wrap control belongs to the classic warp path.
  function group(view, stage) {
    if (!stage.groups.has(view)) {
      const resources=[{buffer:inputs},...filters,...stage.textures.map(({root},i)=>{
        if (root==='main') return view;
        if (/^blur[123]$/.test(root)) return layers[Number(root[4])*2-1].view;
        return stage.views[i];
      })];
      stage.groups.set(view,device.createBindGroup({layout:stage.layout,
        entries:resources.map((resource,binding)=>({binding,resource}))}));
    }
    return stage.groups.get(view);
  }
  function blur(encoder, source, level) {
    for (let i = 0; i < 2 * level; i++) {
      const p = blur_pipelines[i % 2],
        target = layers[i];
      target.groups ??= new Map();
      if (!target.groups.has(source)) {
        target.groups.set(
          source,
          device.createBindGroup({
            layout: p.getBindGroupLayout(0),
            entries: [{ buffer: blur_inputs[Math.floor(i / 2)] }, source, samplers[0]].map((resource, binding) => ({
              binding,
              resource,
            })),
          }),
        );
      }
      const pass = encoder.beginRenderPass({
        colorAttachments: [
          { view: target.view, loadOp: 'clear', clearValue: [0, 0, 0, 1], storeOp: 'store' },
        ],
      });
      pass.setPipeline(p);
      pass.setBindGroup(0, target.groups.get(source));
      pass.draw(3);
      pass.end();
      source = target.view;
    }
  }
  return { compile, compile_shader, resize, update, group, blur, draw_composite, inputs };
}
