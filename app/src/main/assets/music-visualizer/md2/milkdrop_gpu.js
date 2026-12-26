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

import { create_song_titles } from './milkdrop_title.js';
import { create_shader_renderer } from './milkdrop_shader_gpu.js';
import { kMeshX, kMeshY } from './milkdrop_preset.js';
import { build_motion_vectors } from './milkdrop_motion_vectors.js';
import { ShapeGeometry, kShapeStride } from './milkdrop_shapes.js';
import { kWaveVertices, builtin_wave_mode, builtin_wave_alpha } from './milkdrop_wave.js';

const kFeedbackFormat = 'rgba8unorm';
const kShader = `
struct Params {
  wave_color: vec4f,
  // Inverse feedback dimensions, decay, display brightness.
  image: vec4f,
  // Echo zoom, alpha, horizontal and vertical orientation signs.
  echo: vec4f,
  effects: vec4f, // brighten, outer border size, inner border size, darken
  outer_color: vec4f,
  inner_color: vec4f,
  shading: vec4f, // frame time, fShader amount, solarize, invert
}
@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var picture: texture_2d<f32>;
@group(0) @binding(2) var linear_sampler: sampler;
struct Vertex {
  @builtin(position) pos: vec4f,
  @location(0) uv: vec2f,
}
@vertex fn mesh_vertex(@location(0) xy: vec2f, @location(1) uv: vec2f) -> Vertex {
  return Vertex(vec4f(xy,0,1),uv);
}
@fragment fn warp_pixel(v: Vertex) -> @location(0) vec4f {
  return vec4f(textureSample(picture,linear_sampler,v.uv).rgb * params.image.z,1);
}
// D3D9 pixel-center placement for geometry drawn into feedback. Half a texel
// right and down is (+1/width, -1/height) in WebGPU clip coordinates.
fn feedback_position(xy:vec2f) -> vec4f {
  return vec4f(xy + vec2f(params.image.x, -params.image.y),0,1);
}
@vertex fn wave_vertex(@location(0) xy: vec2f, @builtin(instance_index) i: u32) -> @builtin(position) vec4f {
  // The thick wave is the original four overlapping one-pixel line strips.
  let dx = select(0.,1.,i == 1u || i == 2u);
  let dy = select(0.,1.,i >= 2u);
  // DrawWave adds its copy offsets after flipping waveform Y. The native
  // negative-height projection therefore moves the extra row down on screen.
  return feedback_position(xy + 2.*vec2f(dx,-dy)*params.image.xy);
}
@fragment fn wave_pixel() -> @location(0) vec4f { return params.wave_color; }
struct ShapeVertex { @builtin(position) pos: vec4f, @location(0) color: vec4f, @location(1) uv: vec2f }
@vertex fn shape_vertex(@location(0) xy:vec2f,@location(1) color:vec4f,@location(2) uv:vec2f)->ShapeVertex {
  return ShapeVertex(feedback_position(xy),color,uv);
}
@vertex fn center_vertex(@builtin(vertex_index) i:u32)->ShapeVertex {
  // DrawSprites used four triangles sharing a black center with packed alpha
  // trunc(255 * 3/32). Its four transparent tips form a small diamond.
  let tips=array<vec2f,4>(vec2f(-1,0),vec2f(0,1),vec2f(1,0),vec2f(0,-1));
  let aspect_y=min(1.,params.image.x/params.image.y);
  let corner=i%3u;
  var xy=vec2f(0);
  if(corner!=0u){xy=tips[(i/3u+corner-1u)%4u]*vec2f(.05*aspect_y,.05);}
  let alpha=select(0.,23./255.,corner==0u);
  return ShapeVertex(vec4f(xy,0,1),vec4f(0,0,0,alpha),vec2f(0));
}
@vertex fn border_vertex(@builtin(vertex_index) i:u32, @builtin(instance_index) layer:u32)->ShapeVertex {
  // DrawSprites builds each border as a closed square ring in clip space.
  // Pair corners on the outer and inner radii so the joints blend only once.
  let corner=(i/2u)%4u;
  let xy=vec2f(select(1.,-1.,corner>=2u),select(1.,-1.,corner==1u || corner==2u));
  let outer=select(1.,1.-params.effects.y,layer==1u);
  let size=select(params.effects.y,params.effects.z,layer==1u);
  let radius=select(outer,outer-size,(i%2u)==1u);
  let color=select(params.outer_color,params.inner_color,layer==1u);
  return ShapeVertex(vec4f(xy*radius,0,1),color,vec2f(0));
}
@fragment fn shape_pixel(v:ShapeVertex)->@location(0) vec4f {return v.color;}
@fragment fn textured_shape_pixel(v:ShapeVertex)->@location(0) vec4f {
  return vec4f(v.color.rgb * textureSample(picture,linear_sampler,v.uv).rgb, v.color.a);
}
@vertex fn screen_vertex(@builtin(vertex_index) i: u32) -> Vertex {
  let uv = vec2f(f32((i << 1u) & 2u),f32(i & 2u));
  return Vertex(vec4f(uv*vec2f(2,-2)+vec2f(-1,1),0,1),uv);
}
struct BlendVertex {
  @builtin(position) pos: vec4f,
  @location(0) uv: vec2f,
  @location(1) opacity: f32,
}
@vertex fn blend_vertex(@builtin(vertex_index) i:u32, @location(0) opacity:f32) -> BlendVertex {
  let uv = vec2f(f32(i % ${kMeshX+1}u) / ${kMeshX}.0, f32(i / ${kMeshX+1}u) / ${kMeshY}.0);
  return BlendVertex(vec4f(uv*vec2f(2,-2)+vec2f(-1,1),0,1),uv,opacity);
}
@fragment fn blend_pixel(v:BlendVertex) -> @location(0) vec4f {
  return vec4f(textureSample(picture,linear_sampler,v.uv).rgb,v.opacity);
}
struct DisplayVertex {
  @builtin(position) pos: vec4f,
  @location(0) uv: vec2f,
  @location(1) shade: vec3f,
}
@vertex fn display_vertex(@builtin(vertex_index) i:u32)->DisplayVertex {
  // ShowToUser_NoShaders draws a strip: top left, top right, bottom left,
  // bottom right. The rasterizer interpolates colors on either side of its diagonal.
  let uv=vec2f(f32(i%2u),f32(i/2u));
  var shade=vec3f(1);
  if(params.shading.y > .001) {
    // The release source declares a global plugin and has no caller for
    // Randomize(), so m_fRandStart contributes zero on the normal path.
    let phase=params.shading.x*30.*vec3f(.0143,.0107,.0129)
              +vec3f(3,1,6)+f32(i)*vec3f(21,13,9);
    let rgb=.6+.3*sin(phase);
    let normalized=.5+.5*rgb/max(max(rgb.r,rgb.g),rgb.b);
    // D3D packed diffuse colors into bytes before interpolating the strip.
    shade=vec3f(vec3u(vec3i(trunc(255.*mix(shade,normalized,params.shading.y)))) & vec3u(255))/255.;
  }
  return DisplayVertex(vec4f(uv*vec2f(2,-2)+vec2f(-1,1),0,1),uv,shade);
}
@fragment fn display_pixel(v: DisplayVertex) -> @location(0) vec4f {
  let direct = textureSample(picture,linear_sampler,v.uv).rgb;
  let echo_uv = (v.uv-.5)*params.echo.zw/params.echo.x+.5;
  let echo = textureSample(picture,linear_sampler,echo_uv).rgb;
  // Classic "gamma" is additive redrawing (a gain), applied only to display.
  var rgb=saturate(mix(direct,echo,params.echo.y)*v.shade*params.image.w);
  // The original brighten filter inverts, squares, then inverts again.
  if(params.effects.x != 0.) {rgb=1.-(1.-rgb)*(1.-rgb);}
  // D3DBLEND_DESTCOLOR squared the displayed RGB after brighten.
  if(params.effects.w != 0.) {rgb=rgb*rgb;}
  if(params.shading.z != 0.) {
    // Native solarize first stores c*(1-c) in an 8-bit target, then adds
    // that stored value to itself. Reproduce the intermediate quantization.
    rgb=round(rgb*255.)/255.;
    rgb=2.*round(rgb*(1.-rgb)*255.)/255.;
  }
  if(params.shading.w != 0.) {rgb=1.-rgb;}
  return vec4f(rgb,1);
}`;

function mesh_indices(mirror_quadrants = true) {
  const indices = new Uint16Array(kMeshX * kMeshY * 6);
  let i = 0;
  for (let y = 0; y < kMeshY; ++y) {
    for (let x = 0; x < kMeshX; ++x) {
      const a = y * (kMeshX + 1) + x,
        b = a + kMeshX + 1;
      // The D3D strips mirror their diagonal in adjacent quadrants.
      const mirrored = mirror_quadrants && (x >= kMeshX / 2 !== y >= kMeshY / 2);
      const triangles = mirrored ? [a, b, b + 1, a, b + 1, a + 1] : [a, b, a + 1, a + 1, b, b + 1];
      for (const vertex of triangles) indices[i++] = vertex;
    }
  }
  return indices;
}

const kWebGpuError = 
      "WebGPU is unavailable in your browser.\n\n" +
      "Try using Google Chrome, it has excellent WebGPU support.\n\n" +
      "Safari will only work if you have macOS/iOS 26 or later.  In that case, in the menu,\n" +
      "  go to Safari -> Settings -> Advanced; make sure 'Show Features for Web Developers'\n" +
      "  is enabled; then go to 'Feature Flags' on the right; then type 'gpu' in the search\n" +
      "  box, and then make sure the following boxes are all checked:\n" +
      "    [ ] WebGPU\n" +
      //"    [ ] WebGPU support for HDR\n" +
      "    [ ] GPU Process: Canvas rendering\n" +
      "    [ ] GPU Process: DOM rendering\n" +
      "  Then completely quit Safari (Command+Q), reopen it, and try again.\n\n" +
      "Or try the Microsft Edge browser.";

export async function create_renderer(canvas, textures) {
  if (!window.isSecureContext) {
      throw new Error(
          "WebGPU requires HTTPS or localhost."
      );
  }
  if (!navigator.gpu) {
    throw new Error(kWebGpuError + "\n\n[code 1]");
  }
  const adapter = await navigator.gpu.requestAdapter();
  if (!adapter) {
    throw new Error(kWebGpuError + "\n\n[code 2]");
  }
  const device = await adapter.requestDevice();
  try {
    return await initialize_renderer(canvas, device, textures);
  } catch (error) {
    device.destroy();
    throw error;
  }
}

async function initialize_renderer(canvas, device, textures) {
  const context = canvas.getContext('webgpu');
  if (!context) throw new Error('Could not create the WebGPU canvas context.');
  const format = navigator.gpu.getPreferredCanvasFormat();
  context.configure({ device, format, alphaMode: 'opaque' });
  const shader = device.createShaderModule({ code: kShader });
  function pipeline(vertex, fragment, buffers, topology, target, blend) {
    return device.createRenderPipelineAsync({
      layout: 'auto',
      vertex: { module: shader, entryPoint: vertex, buffers },
      fragment: { module: shader, entryPoint: fragment, targets: [{ format: target, blend }] },
      primitive: { topology },
    });
  }
  const xy = { shaderLocation: 0, offset: 0, format: 'float32x2' };
  const uv = { shaderLocation: 1, offset: 8, format: 'float32x2' };
  const mesh_layout = [{ arrayStride: 16, attributes: [xy, uv] }];
  const wave_layout = [{ arrayStride: 8, attributes: [xy] }];
  function wave_pipeline(dstFactor, topology) {
    const blend = {
      color: { srcFactor: 'src-alpha', dstFactor },
      alpha: { srcFactor: 'zero', dstFactor: 'one' },
    };
    return pipeline('wave_vertex', 'wave_pixel', wave_layout, topology, kFeedbackFormat, blend);
  }
  const [warp, waves, display] = await Promise.all([
    pipeline('mesh_vertex', 'warp_pixel', mesh_layout, 'triangle-list', kFeedbackFormat),
    Promise.all(
      ['line-strip', 'point-list'].map((topology) =>
        Promise.all(['one-minus-src-alpha', 'one'].map((dst) => wave_pipeline(dst, topology))),
      ),
    ),
    pipeline('display_vertex', 'display_pixel', [], 'triangle-strip', format),
  ]);
  const shape_layout = [
    {
      arrayStride: kShapeStride,
      attributes: [
        xy,
        { shaderLocation: 1, offset: 8, format: 'unorm8x4' },
        { shaderLocation: 2, offset: 12, format: 'float32x2' },
      ],
    },
  ];
  const shape_pipelines = await Promise.all(
    [
      ['triangle-list', 'shape_pixel'],
      ['line-list', 'shape_pixel'],
      ['triangle-list', 'textured_shape_pixel'],
    ].map(([topology, fragment]) =>
      Promise.all(
        ['one-minus-src-alpha', 'one'].map((dstFactor) =>
          pipeline('shape_vertex', fragment, shape_layout, topology, kFeedbackFormat, {
            color: { srcFactor: 'src-alpha', dstFactor },
            alpha: { srcFactor: 'zero', dstFactor: 'one' },
          }),
        ),
      ),
    ),
  );
  const overlay_blend = {
    color: { srcFactor: 'src-alpha', dstFactor: 'one-minus-src-alpha' },
    alpha: { srcFactor: 'zero', dstFactor: 'one' },
  };
  const [border, darken_center] = await Promise.all([
    pipeline('border_vertex', 'shape_pixel', [], 'triangle-strip', kFeedbackFormat, overlay_blend),
    pipeline('center_vertex', 'shape_pixel', [], 'triangle-list', kFeedbackFormat, overlay_blend),
  ]);
  const vectors = new ShapeGeometry();
  let vector_buffer;
  let previous_mesh;
  let shape_buffer;
  function buffer(size, usage) {
    return device.createBuffer({ size, usage: usage | GPUBufferUsage.COPY_DST });
  }
  const mesh = buffer((kMeshX + 1) * (kMeshY + 1) * 16, GPUBufferUsage.VERTEX);
  const wave = buffer(kWaveVertices * 8, GPUBufferUsage.VERTEX);
  const indices = mesh_indices();
  const index_buffer = buffer(indices.byteLength, GPUBufferUsage.INDEX);
  device.queue.writeBuffer(index_buffer, 0, indices);
  // The programmable pass uses a triangle list with one diagonal throughout.
  const warp_indices = buffer(indices.byteLength, GPUBufferUsage.INDEX);
  device.queue.writeBuffer(warp_indices, 0, mesh_indices(false));
  const uniforms = buffer(112, GPUBufferUsage.UNIFORM | GPUBufferUsage.COPY_SRC);
  const params = new Float32Array(28);
  const uniform_entry = { binding: 0, resource: { buffer: uniforms } };
  function bind(pipeline, entries) {
    return device.createBindGroup({ layout: pipeline.getBindGroupLayout(0), entries });
  }
  const center_group = bind(darken_center, [uniform_entry]);
  const border_group = bind(border, [uniform_entry]);
  const wave_groups = waves.map((row) => row.map((p) => bind(p, [uniform_entry])));
  // Untextured fills and lines (including motion vectors) only need feedback dimensions.
  const plain_shape_groups = shape_pipelines.slice(0, 2).map(row =>
    row.map(p => bind(p, [uniform_entry]))
  );
  const samplers = ['clamp-to-edge', 'repeat'].map((address) =>
    device.createSampler({
      minFilter: 'linear',
      magFilter: 'linear',
      addressModeU: address,
      addressModeV: address,
    }),
  );
  const titles = await create_song_titles(device, format, kFeedbackFormat);
  const programmable = await create_shader_renderer(device, shader, mesh_layout, format, samplers, textures);
  let targets = [],
    read = 0,
    width = 0,
    height = 0;
  const blend_layout = [{arrayStride: 4, attributes: [{shaderLocation: 0, offset: 0, format: 'float32'}]}];
  const blend_pipeline = target =>
    pipeline('blend_vertex', 'blend_pixel', blend_layout, 'triangle-list', target, overlay_blend);
  const [mix_feedback, mix_screen] = await Promise.all([blend_pipeline(kFeedbackFormat), blend_pipeline(format)]);
  const opacity_buffer = buffer((kMeshX+1)*(kMeshY+1)*4, GPUBufferUsage.VERTEX);
  let outgoing_feedback, outgoing_screen;
  // Keep the outgoing shader registers intact until BOTH warps finish. Both
  // composite shaders then sample the same blended feedback and refreshed blur.
  const saved_classic = buffer(uniforms.size, GPUBufferUsage.COPY_SRC);
  const saved_shader = buffer(programmable.inputs.size, GPUBufferUsage.COPY_SRC);
  function release_blend() {
    outgoing_feedback?.texture.destroy();
    outgoing_screen?.texture.destroy();
    outgoing_feedback = outgoing_screen = null;
  }
  function blend_target(w, h, target_format, mix) {
    const texture = device.createTexture({size:[w,h], format:target_format,
      usage: GPUTextureUsage.RENDER_ATTACHMENT | GPUTextureUsage.TEXTURE_BINDING});
    const view = texture.createView();
    const entries = [{binding:1, resource:view}, {binding:2, resource:samplers[0]}];
    return {texture, view, group:bind(mix,entries)};
  }
  function overlay(pass, mix, source) {
    pass.setPipeline(mix);
    pass.setBindGroup(0, source.group);
    pass.setVertexBuffer(0, opacity_buffer);
    pass.setIndexBuffer(index_buffer, 'uint16');
    pass.drawIndexed(indices.length);
  }
  function resize() {
    const dpr = window.devicePixelRatio || 1;
    const limit = device.limits.maxTextureDimension2D;
    const w = Math.max(1, Math.min(limit, Math.round(canvas.clientWidth * dpr)));
    const h = Math.max(1, Math.min(limit, Math.round(canvas.clientHeight * dpr)));
    if (canvas.width !== w || canvas.height !== h) {
      release_blend();
      canvas.width = w;
      canvas.height = h;
    }
    // Warp texture size is equal to the window size.
    const tw = w;
    const th = h;
    if (tw === width && th === height) return;
    for (const target of targets) target.texture.destroy();
    programmable.resize(tw, th);
    width = tw;
    height = th;
    read = 0;
    previous_mesh = null;
    targets = Array.from({ length: 2 }, () => {
      const texture = device.createTexture({
        size: [tw, th],
        format: kFeedbackFormat,
        usage: GPUTextureUsage.RENDER_ATTACHMENT | GPUTextureUsage.TEXTURE_BINDING,
      });
      const view = texture.createView();
      function image_group(p, sampler) {
        return bind(p, [
          uniform_entry,
          { binding: 1, resource: view },
          { binding: 2, resource: sampler },
        ]);
      }
      return {
        texture,
        view,
        warp: samplers.map((s) => image_group(warp, s)),
        // Auto layouts belong to their pipelines, including the additive variant.
        shape: shape_pipelines[2].map(p => samplers.map(sampler => image_group(p, sampler))),
        display: image_group(display, samplers[0]),
      };
    });
  }
  function draw(
    state,
    mesh_data,
    wave_data,
    program,
    shapes,
    time = state.time,
    alpha = builtin_wave_alpha(state, {}, width, state),
    shader_inputs = state,
    blend = null,
  ) {
    const outgoing = blend?.outgoing;
    if (outgoing && !outgoing_feedback) {
      outgoing_feedback = blend_target(width,height,kFeedbackFormat,mix_feedback);
      outgoing_screen = blend_target(canvas.width,canvas.height,format,mix_screen);
    }
    if (blend && !outgoing) device.queue.writeBuffer(opacity_buffer, 0, blend.opacity);
    const clamp = (x) => Math.max(0, Math.min(1, x));
    let r = clamp(state.wave_r),
      g = clamp(state.wave_g),
      b = clamp(state.wave_b);
    const peak = Math.max(r, g, b);
    if (state.wave_brighten && peak > 0.01) {
      r /= peak;
      g /= peak;
      b /= peak;
    }
    // D3D packed the per-vertex diffuse color into four bytes before blending.
    const packed = (value) => Math.floor(clamp(value) * 255) / 255;
    const wrapped_channel = (value) => (Math.trunc(value * 255) & 255) / 255;
    params.set([
      packed(r),
      packed(g),
      packed(b),
      packed(alpha),
      1 / width,
      1 / height,
      // Classic warp packs decay as a D3D diffuse color. Preset equations
      // can exceed 1; the byte wraps (9.83 gives 202), retaining partial decay.
      wrapped_channel(Math.fround(state.decay)),
      // ShowToUser_NoShaders draws both echo layers once at their full mix
      // weights before any additive gamma redraws. Only the no-echo path
      // scales its first pass down when gamma is below one.
      Math.min(8, Math.max(state.echo_alpha > 0.001 ? 1 : 0, state.gamma)),
      state.echo_zoom,
      state.echo_alpha,
      state.echo_orient % 2 ? -1 : 1,
      state.echo_orient >= 2 ? -1 : 1,
      state.brighten,
      state.ob_size,
      state.ib_size,
      state.darken,
      wrapped_channel(state.ob_r),
      wrapped_channel(state.ob_g),
      wrapped_channel(state.ob_b),
      wrapped_channel(state.ob_a),
      wrapped_channel(state.ib_r),
      wrapped_channel(state.ib_g),
      wrapped_channel(state.ib_b),
      wrapped_channel(state.ib_a),
      time ?? 0,
      program.shader_amount ?? 0,
      state.solarize ?? 0,
      state.invert ?? 0,
    ]);
    device.queue.writeBuffer(uniforms, 0, params);
    device.queue.writeBuffer(mesh, 0, mesh_data);
    if (wave_data) device.queue.writeBuffer(wave, 0, wave_data);
    const blur_level = Math.max(program.warp?.blur_level ?? 0, program.comp?.blur_level ?? 0,
      blend?.old_program?.warp?.blur_level ?? 0, blend?.old_program?.comp?.blur_level ?? 0);
    if (program.warp || program.comp || blur_level) programmable.update(state, blur_level, time ?? 0, program, shader_inputs, canvas.width, canvas.height);
    if (shapes?.count) {
      if (!shape_buffer || shape_buffer.size < shapes.count * kShapeStride) {
        shape_buffer?.destroy();
        shape_buffer = buffer(shapes.data.byteLength, GPUBufferUsage.VERTEX);
      }
      device.queue.writeBuffer(shape_buffer, 0, shapes.data.buffer, 0, shapes.count * kShapeStride);
    }
    if (!outgoing) titles.prepare(time ?? 0, width, height, canvas.width, canvas.height);
    const encoder = device.createCommandEncoder();
    function begin(view, loadOp = 'clear') {
      return encoder.beginRenderPass({
        colorAttachments: [{ view, loadOp, clearValue: [0, 0, 0, 1], storeOp: 'store' }],
      });
    }
    // Feedback contains the warped previous image plus this frame's wave.
    // Echo and gamma go to the screen only, or they compound on every frame.
    // D3D9 shape draws inherit stage 0: blur leaves clamp enabled, shader
    // warp restores repeat, and classic warp leaves its frame wrap setting.
    const shape_wrap = !blur_level && (program.warp || state.wrap > 0.5);
    // DrawMotionVectors runs before the native mesh is updated. Use the mesh
    // that produced the old image, even on the first frame after a hard cut.
    build_motion_vectors(vectors, state, previous_mesh, width, height);
    if (vectors.count && !outgoing) {
      if (!vector_buffer || vector_buffer.size < vectors.count * kShapeStride) {
        vector_buffer?.destroy();
        vector_buffer = buffer(vectors.data.byteLength, GPUBufferUsage.VERTEX);
      }
      device.queue.writeBuffer(vector_buffer, 0, vectors.data.buffer, 0, vectors.count * kShapeStride);
      const trails = begin(targets[read].view, 'load');
      trails.setPipeline(shape_pipelines[1][0]);
      trails.setBindGroup(0, plain_shape_groups[1][0]);
      trails.setVertexBuffer(0, vector_buffer);
      trails.draw(vectors.count);
      trails.end();
    }
    // PresetState reuses its typed array, so retaining the reference would
    // silently substitute next frame's mesh for this one.
    previous_mesh ??= new Float32Array(mesh_data.length);
    if (!outgoing) previous_mesh.set(mesh_data);
    const next = 1 - read;
    // During a fade both warp passes sample the same previous feedback image.
    const destination = outgoing ? outgoing_feedback : targets[next];
    const feedback = begin(destination.view);
    feedback.setPipeline(program.warp?.pipeline ?? warp);
    feedback.setBindGroup(
      0,
      program.warp
        ? programmable.group(targets[read].view,program.warp)
        : targets[read].warp[state.wrap ? 1 : 0],
    );
    feedback.setVertexBuffer(0, mesh);
    feedback.setIndexBuffer(program.warp ? warp_indices : index_buffer, 'uint16');
    if (program.warp) {
      const half = indices.length / 2;
      feedback.drawIndexed(half, 1, 0, 0, 0);
      feedback.drawIndexed(half, 1, half, 0, 1);
    } else feedback.drawIndexed(indices.length);
    // Draw these first; better for feedback if the waves draw over them.
    if (shapes?.count) {
      feedback.setVertexBuffer(0, shape_buffer);
      for (const batch of shapes.batches) {
        const kind = batch.textured ? 2 : Number(batch.lines);
        feedback.setPipeline(shape_pipelines[kind][+batch.additive]);
        if (batch.textured) {
          // MilkDrop binds m_lpVS[0]. Even a preceding shape in this same
          // feedback pass must not become visible to the texture sampler yet.
          feedback.setBindGroup(0, targets[read].shape[+batch.additive][shape_wrap ? 1 : 0]);
        } else {
          feedback.setBindGroup(0, plain_shape_groups[kind][+batch.additive]);
        }
        feedback.draw(batch.count, 1, batch.first);
      }
    }
    if (wave_data && alpha >= 0.004) {
      const dots = state.wave_usedots ? 1 : 0;
      const additive = state.wave_additive ? 1 : 0;
      feedback.setPipeline(waves[dots][additive]);
      feedback.setBindGroup(0, wave_groups[dots][additive]);
      feedback.setVertexBuffer(0, wave);
      const copies = (state.wave_thick || dots) && width >= 512 ? 4 : 1;
      const count = wave_data.length / 2;
      if (builtin_wave_mode(state) === 7) {
        // Each channel is a separate strip. Joining them adds a diagonal
        // from the last left sample to the first right sample.
        feedback.draw(count / 2, copies, 0);
        feedback.draw(count / 2, copies, count / 2);
      } else feedback.draw(count, copies);
    }
    // This overlay attenuates the new wave and shapes in feedback, before borders.
    if (state.darken_center) {
      feedback.setPipeline(darken_center);
      feedback.setBindGroup(0, center_group);
      feedback.draw(12);
    }
    if ((state.ob_size && state.ob_a > 0.001) || (state.ib_size && state.ib_a > 0.001)) {
      feedback.setPipeline(border);
      feedback.setBindGroup(0, border_group);
      feedback.draw(10, 2);
    }
    if (blend && !outgoing) overlay(feedback, mix_feedback, outgoing_feedback);
    if (!outgoing) titles.draw(feedback, true);
    feedback.end();
    // BlurPasses samples m_lpVS[0]: composite sees the refreshed blur, while
    // warp samples the blur left by the preceding frame.
    if (outgoing) {
      encoder.copyBufferToBuffer(uniforms, 0, saved_classic, 0, uniforms.size);
      encoder.copyBufferToBuffer(programmable.inputs, 0, saved_shader, 0, saved_shader.size);
      device.queue.submit([encoder.finish()]);
      return;
    }
    if (blur_level) programmable.blur(encoder, targets[read].view, blur_level);
    function composite(pass, comp) {
      pass.setPipeline(comp?.pipeline ?? display);
      // Native ApplyShaderParams binds sampler_main to VS[0], the same
      // image BlurPasses just filtered. Using the warp destination here puts
      // crisp detail one motion step ahead of its relief shading. The classic
      // ShowToUser_NoShaders path explicitly presents VS[1] instead.
      pass.setBindGroup(0, comp ? programmable.group(targets[read].view, comp) : destination.display);
      if (comp) programmable.draw_composite(pass);
      else pass.draw(4);
    }
    const screen_view = context.getCurrentTexture().createView();
    let screen = begin(screen_view);
    composite(screen, program.comp);
    if (blend) {
      screen.end();
      encoder.copyBufferToBuffer(saved_classic, 0, uniforms, 0, uniforms.size);
      encoder.copyBufferToBuffer(saved_shader, 0, programmable.inputs, 0, saved_shader.size);
      const old_screen = begin(outgoing_screen.view);
      composite(old_screen, blend.old_program.comp);
      old_screen.end();
      screen = begin(screen_view, 'load');
      overlay(screen, mix_screen, outgoing_screen);
    }
    titles.draw(screen, false);
    screen.end();
    device.queue.submit([encoder.finish()]);
    read = next;
  }
  return {
    resize,
    draw,
    release_blend,
    destroy() {
      context.unconfigure();
      device.destroy();
    },
    launch_title: titles.launch,
    device,
    get width() {
      return width;
    },
    get height() {
      return height;
    },
    compile_shader: programmable.compile_shader,
    async compile(preset, name, path) {
      return { ...(await programmable.compile(preset, name, path)), shader_amount: preset.shader_amount };
    },
  };
}
