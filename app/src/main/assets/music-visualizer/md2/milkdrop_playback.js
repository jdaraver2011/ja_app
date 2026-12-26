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

// Internal playback machinery shared by the full player and the embed API.
import { create_shared } from './eel/eel.mjs';
import { create_shader_frame } from './milkdrop_shader_frame.js';
import { create_blend_pattern, blend_warp_meshes } from './milkdrop_blend.js';
import { MilkDropAudio, CustomWaveAudio } from './milkdrop_audio.js';
import {
  ModeZeroWave,
  ModeOneWave,
  SpiroWave,
  builtin_wave_mode,
  ModeFourWave,
  ModeFiveWave,
  LineWave,
  builtin_wave_alpha,
} from './milkdrop_wave.js';
import { parse_preset, PresetState } from './milkdrop_preset.js';

import { ShapeGeometry } from './milkdrop_shapes.js';

export function create_playback(canvas, renderer) {
  const shared = create_shared();
  const custom_audio = new CustomWaveAudio();
  const audio = new MilkDropAudio();
  const line_wave = new LineWave();
  const spiral_wave = new ModeOneWave();
  const script_wave = new ModeFourWave();
  const complex_wave = new ModeFiveWave();
  const circular_wave = new ModeZeroWave();
  const spiro_wave = new SpiroWave();

  const feedback_geometry = new ShapeGeometry();
  let state, program, fading_from;
  let preset_age = 0, frame = 0, started_at, previous;

  async function prepare(text, name, path = name) {
    if (!/^\s*\[preset\d+\]/im.test(text)) throw new Error('Missing preset section in ' + name);
    const preset = parse_preset(text);
    const compiled = await renderer.compile(preset, name, path);
    return { preset, compiled, text };
  }

  function activate(prepared, fade_seconds = 0) {
    const { preset, compiled } = prepared;
    const next_state = new PresetState(preset, shared, !compiled.warp);
    next_state.original_text = prepared.text;
    next_state.original_shaders = preset.shaders;
    // GPU pipelines are reusable; randomized shader registers and duration are not.
    const next_program = { ...compiled, shader_frame: create_shader_frame() };
    if (state && fade_seconds && !preset.failed && !state.preset.failed) {
      fading_from = {
        state, program, age: preset_age, duration: fade_seconds, elapsed: 0,
        pattern: create_blend_pattern(canvas.width, canvas.height),
      };
    } else {
      fading_from = null;
      renderer.release_blend();
    }
    preset_age = 0;
    state = next_state;
    program = next_program;
  }

  function render(now, waves, preset_locked = false, target_fps = 60, clock_origin = now) {
    if (!state) return;
    started_at ??= clock_origin;
    renderer.resize();
    const dt = frame ? Math.min(0.1, Math.max(0.001, (now - previous) / 1000)) : 1 / 60;
    const ax = Math.min(1, canvas.width / canvas.height),
      ay = Math.min(1, canvas.height / canvas.width);
    // Preset levels use the mono mix. DrawWave and custom waves use the same
    // capture frame's left and right channels, with independent alignment.
    const levels = audio.update(waves?.[2], dt, frame);
    const fade = fading_from;
    const elapsed = frame ? Math.max(0, (now - previous) / 1000) : 0;
    // Unlimited keeps the previous 60 FPS mesh-performance target. A stable
    // budget lets the detector recognize when vertex equations slow down rAF.
    if (!fade) state.consider_mesh(elapsed * 1000, target_fps);
    const inputs = {
      ...levels,
      time: (now - started_at) / 1000,
      frame,
      fps: 1 / dt,
      progress: 0,
      pixelsx: canvas.width,
      pixelsy: canvas.height,
      aspectx: 1 / ax,
      aspecty: 1 / ay,
      meshx: state.mesh_x,
      meshy: state.mesh_y,
    };
    // The audio simulation clamps long frames; the preset timer uses elapsed seconds.
    if (!preset_locked) preset_age += elapsed;
    const lifetime = program.shader_frame.duration;
    inputs.progress = Math.min(1, preset_age / lifetime);
    let old_inputs, old_values;
    if (fade) {
      old_inputs = {
        ...inputs,
        meshx: fade.state.mesh_x,
        meshy: fade.state.mesh_y,
        progress: Math.min(1, (fade.age + fade.elapsed) / fade.program.shader_frame.duration),
      };
      old_values = fade.state.update(old_inputs, ax, ay);
    }
    const values = state.update(inputs, ax, ay, !fade && state.mesh_step === 1);
    // Both live presets must see the same aligned PCM. Updating alignment twice
    // would advance its history twice for a single audio frame.
    if (needs_audio(state, values, levels) || (fade && needs_audio(fade.state, old_values, levels))) {
      const spectrum = wave => wave.settings.spectrum;
      custom_audio.update(waves, state.waves.some(spectrum) || !!fade?.state.waves.some(spectrum), audio);
    } else custom_audio.reset();
    if (fade) {
      const opacity = fade.pattern(fade.elapsed / fade.duration);
      blend_warp_meshes(state.mesh, fade.state.mesh, opacity);
      draw_preset(fade.state, fade.program, old_values, old_inputs, ax, ay, {outgoing:true});
      draw_preset(state, program, values, inputs, ax, ay, {opacity, old_program:fade.program});
      fade.elapsed += elapsed;
      if (fade.elapsed >= fade.duration) {
        fading_from = null;
        renderer.release_blend();
      }
    } else {
      draw_preset(state, program, values, inputs, ax, ay, null);
    }
    previous = now;
    ++frame;
  }

  function needs_audio(state, values, levels) {
    const mode = builtin_wave_mode(values);
    return state.waves.length || mode === 3 || mode === 7 ||
      builtin_wave_alpha(values, state.preset, renderer.width, levels) >= .004;
  }

  function draw_preset(state, program, values, inputs, ax, ay, blend) {
    const mode = builtin_wave_mode(values);
    let alpha = builtin_wave_alpha(values, state.preset, renderer.width, inputs);
    const [left, right] = custom_audio.channels;
    if (mode === 3) {
      alpha = builtin_wave_alpha(
        values,
        state.preset,
        renderer.width,
        inputs,
        audio.raw_treble(left.wave),
      );
    }
    let vertices = null;
    if (alpha >= 0.004) {
      if (mode === 0) {
        vertices = circular_wave.update(right.wave, state.preset, values, ax, ay, inputs.time);
      } else if (mode === 1) {
        vertices = spiral_wave.update(
          left.wave,
          right.wave,
          state.preset,
          values,
          ax,
          ay,
          inputs.time,
        );
      } else if (mode === 2 || mode === 3)
        vertices = spiro_wave.update(left.wave, right.wave, state.preset, values, ax, ay);
      else if (mode === 4) {
        vertices = script_wave.update(left.wave, right.wave, state.preset, values, renderer.width);
      } else if (mode === 5) {
        vertices = complex_wave.update(
          left.wave,
          right.wave,
          state.preset,
          values,
          ax,
          ay,
          inputs.time,
        );
      } else if (mode === 6 || mode === 7) {
        vertices = line_wave.update(left.wave, right.wave, state.preset, values, renderer.width);
      } else throw new Error('Unsupported visible built-in waveform mode ' + mode);
    }
    feedback_geometry.clear();
    for (const shape of state.shapes)
      shape.evaluate(inputs, values, (v) =>
        feedback_geometry.append(v, renderer.width, renderer.height),
      );
    // DrawCustomShapes, DrawCustomWaves, then DrawWave: the order affects blending.
    for (const custom of state.waves) {
      const field = custom.settings.spectrum ? 'spectrum' : 'wave';
      custom.update(inputs, values, left[field], right[field], state.preset.wave_scale);
      custom.append(feedback_geometry, renderer.width, renderer.height);
    }
    renderer.draw(
      values,
      state.mesh,
      vertices,
      program,
      feedback_geometry,
      inputs.time,
      alpha,
      inputs,
      blend,
    );
  }

  return {
    prepare, activate, render,
    get state() { return state; },
    get program() { return program; },
    get age() { return preset_age; },
    get fading() { return !!fading_from; },
    get frame() { return frame; },
    skip_time(ms) {
      if (started_at !== undefined) started_at += ms;
      if (previous !== undefined) previous += ms;
    },
  };
}
