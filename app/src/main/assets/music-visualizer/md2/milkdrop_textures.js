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

// Texture sources for MilkDrop's shader samplers. Keep GPU textures on the
// renderer, while each compiled shader owns its random slot selections.
export const noise_specs = {
  noise_lq: [256, 1, 2],
  noise_lq_lite: [32, 1, 2],
  noise_mq: [256, 4, 2],
  noise_hq: [256, 8, 2],
  noisevol_lq: [32, 1, 3],
  noisevol_hq: [32, 4, 3],
};

export function sampler_info(name) {
  let root = name.replace(/^sampler_/, '');
  const prefix = /^(fw|wf|fc|cf|pw|wp|pc|cp)_/i.exec(root);
  let mode = 'fw';
  if (prefix) {
    root = root.slice(3);
    const flags = prefix[1].toLowerCase();
    mode = (flags.includes('p') ? 'p' : 'f') + (flags.includes('c') ? 'c' : 'w');
  } else if (/^blur[123]$/.test(root)) mode = 'fc';
  return { root, mode };
}

function noise_pixels(size, zoom, dimensions) {
  const depth = dimensions === 3 ? size : 1;
  const bytes = new Uint8Array(size * size * depth * 4);
  const range = zoom === 1 ? 256 : 216;
  const channel = () => range / 2 + Math.floor(Math.random() * range);
  // AddNoiseTex/AddNoiseVol pack values before masking, so the high bit
  // of a channel can spill into its neighbor. Only fill interpolation knots.
  for (let z = 0; z < depth; z += zoom)
    for (let y = 0; y < size; y += zoom)
      for (let x = 0; x < size; x += zoom) {
        const p = (channel() << 24) | (channel() << 16) | (channel() << 8) | channel();
        const i = ((z * size + y) * size + x) * 4;
        bytes.set([p >>> 16, p >>> 8, p, p >>> 24], i);
      }
  if (zoom === 1) return bytes;
  // Native interpolates wrapped cubic spans in X, then Y, then Z. Quantize
  // between axes, exactly where dwCubicInterpolate writes a packed pixel.
  for (let axis = 0; axis < dimensions; axis++) {
    const stride = 4 * size ** axis;
    for (let z = 0; z < depth; z += axis < 2 ? zoom : 1)
      for (let y = 0; y < size; y += axis === 0 ? zoom : 1)
        for (let x = 0; x < size; x++) {
          const coord = axis === 0 ? x : axis === 1 ? y : z;
          const phase = coord % zoom;
          if (!phase) continue;
          const origin = ((z * size + y) * size + x) * 4 - coord * stride;
          const knot = (k) => origin + ((coord - phase + k * zoom + size) % size) * stride;
          const a = knot(-1),
            b = knot(0),
            c = knot(1),
            d = knot(2);
          const t = phase / zoom,
            dest = origin + coord * stride;
          for (let j = 0; j < 4; j++) {
            const slope = bytes[c + j] - bytes[a + j];
            const cubic = bytes[d + j] - bytes[c + j] - bytes[a + j] + bytes[b + j];
            const curve = bytes[a + j] - bytes[b + j] - cubic;
            bytes[dest + j] = Math.max(
              0,
              Math.min(255, ((cubic * t + curve) * t + slope) * t + bytes[b + j]),
            );
          }
        }
  }
  return bytes;
}

function upload(device, width, height, bytes, depth = 1) {
  const levels = depth === 1 ? 1 + Math.floor(Math.log2(Math.max(width, height))) : 1;
  const tex = device.createTexture({
    size: [width, height, depth],
    dimension: depth === 1 ? '2d' : '3d',
    format: 'rgba8unorm',
    mipLevelCount: levels,
    usage: GPUTextureUsage.TEXTURE_BINDING | GPUTextureUsage.COPY_DST,
  });
  for (let level = 0; level < levels; level++) {
    device.queue.writeTexture(
      { texture: tex, mipLevel: level },
      bytes,
      { bytesPerRow: width * 4, rowsPerImage: height },
      [width, height, depth],
    );
    if (level + 1 === levels) break;
    const w = Math.max(1, width >> 1),
      h = Math.max(1, height >> 1);
    const next = new Uint8Array(w * h * 4);
    for (let y = 0; y < h; y++)
      for (let x = 0; x < w; x++) {
        const x0 = Math.floor((x * width) / w),
          x1 = Math.floor(((x + 1) * width) / w);
        const y0 = Math.floor((y * height) / h),
          y1 = Math.floor(((y + 1) * height) / h);
        for (let c = 0; c < 4; c++) {
          let sum = 0;
          for (let j = y0; j < y1; j++)
            for (let i = x0; i < x1; i++) sum += bytes[4 * (j * width + i) + c];
          next[4 * (y * w + x) + c] = Math.round(sum / ((x1 - x0) * (y1 - y0)));
        }
      }
    bytes = next;
    width = w;
    height = h;
  }
  return tex.createView();
}

const extensions = ['jpg', 'dds', 'png', 'tga', 'bmp', 'dib'];
// Keep the original Files for this tab. A second drop with the same sampler
// name updates that one texture, even if the image format changes.
const imported_images = new Map();
const image_stem = name => name.replace(/\.[^.]+$/, '').toLowerCase();

export function add_dropped_textures(entries) {
  let added = false;
  for (const {file} of entries) {
    if (!/\.(?:jpe?g|png)$/i.test(file.name)) continue;
    imported_images.set(image_stem(file.name), file);
    added = true;
  }
  return added;
}

export function create_texture_loader(device, options = {}) {
  const directory = new URL(options.texture_base_url ?? './textures/', import.meta.url);
  const overrides = options.imported_images ?? imported_images;
  const noise = new Map(),
    images = new Map();
  let catalog;
  function files() {
    if (options.texture_files) return options.texture_files;
    catalog ??= fetch(new URL('./milkdrop_texture_files.json', import.meta.url))
      .then(async (r) => {
        if (!r.ok) throw Error('Could not read milkdrop_texture_files.json');
        return (await r.json()).filter((f) => typeof f === 'string' && !/[\\/]/.test(f));
      })
      .catch((e) => {
        catalog = null;
        throw e;
      });
    return catalog;
  }
  async function load(source) {
    let blob = source;
    if (source instanceof URL) {
      const response = await fetch(source);
      if (!response.ok || response.headers.get('content-type')?.includes('text/html')) return null;
      blob = await response.blob();
    }
    let bitmap;
    try {
      bitmap = await createImageBitmap(blob, {
        colorSpaceConversion: 'none',
        premultiplyAlpha: 'none',
      });
    } catch {
      throw Error(
        'Could not decode ' +
          (source instanceof URL ? decodeURIComponent(source.pathname.split('/').pop()) : source.name) +
          '. Use a browser-readable image such as PNG or JPEG.',
      );
    }
    try {
      const ctx = new OffscreenCanvas(bitmap.width, bitmap.height).getContext('2d', {
        willReadFrequently: true,
      });
      ctx.drawImage(bitmap, 0, 0);
      return upload(
        device,
        bitmap.width,
        bitmap.height,
        ctx.getImageData(0, 0, bitmap.width, bitmap.height).data,
      );
    } finally {
      bitmap.close();
    }
  }
  async function cached(source) {
    // File identity distinguishes a newer drop from an older GPU view.
    const key = source instanceof URL ? source.href : source;
    if (images.has(key)) return images.get(key);
    const task = load(source);
    images.set(key, task);
    try {
      const result = await task;
      if (!result) images.delete(key);
      // Evict the JS reference only: active stages and in-flight draws retain their views.
      if (images.size > 64) images.delete(images.keys().next().value);
      return result;
    } catch (e) {
      images.delete(key);
      throw e;
    }
  }
  return async function resolve(root, preset_dir) {
    if (Object.hasOwn(noise_specs, root)) {
      if (!noise.has(root)) {
        const [size, zoom, dim] = noise_specs[root];
        noise.set(
          root,
          upload(device, size, size, noise_pixels(size, zoom, dim), dim === 3 ? size : 1),
        );
      }
      return noise.get(root);
    }
    const random = /^rand(0[0-9]|1[0-5])(?:_(.*))?$/.exec(root);
    if (random) {
      const prefix = (random[2] ?? '').toLowerCase();
      const local = [...overrides.values()].filter(file => file.name.toLowerCase().startsWith(prefix));
      let names;
      try {
        names = await files();
      } catch (error) {
        if (!local.length) throw error;
        names = [];
      }
      // An imported override gets one chance in the draw, just like its disk counterpart.
      const pool = names.filter(name => name.toLowerCase().startsWith(prefix) &&
        !overrides.has(image_stem(name))).concat(local);
      // A user may have only part of the stock pack. Pick uniformly among
      // installed matching files, without using preset preview images.
      while (pool.length) {
        const i = Math.floor(Math.random() * pool.length);
        const file = pool[i];
        pool[i] = pool[pool.length - 1];
        pool.pop();
        const view = await cached(typeof file === 'string' ?
          new URL(encodeURIComponent(file), directory) : file);
        if (view) return view;
      }
      throw Error('No installed texture matches sampler_' + root + ' in textures/');
    }
    const imported = overrides.get(root.toLowerCase());
    if (imported) return cached(imported);
    const names = await files();
    for (const ext of extensions) {
      const filename = root + '.' + ext;
      const indexed = names.find((f) => f.toLowerCase() === filename.toLowerCase()) ?? filename;
      for (const path of [
        new URL(encodeURIComponent(indexed), directory),
        preset_dir + encodeURIComponent(filename),
      ]) {
        const view = await cached(new URL(path, import.meta.url));
        if (view) return view;
      }
    }
    throw Error(
      'Missing texture for sampler_' + root + ' (searched textures/ and ' + preset_dir + ')',
    );
  };
}
