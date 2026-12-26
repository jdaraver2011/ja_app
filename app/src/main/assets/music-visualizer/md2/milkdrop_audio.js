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

const kN = 1024;
const kWave = 576;

// "Align waves, using recursive (mipmap-style) least-error matching."
// The Winamp buffer contains 576 samples, but the visible wave uses just 480.
// The spare 96 let us shift the new wave toward last frame's phase.
class WaveAlignment {
  constructor() {
    this.levels = [];
    for (let size = kWave, count = 480; size - count >= 3; size >>= 1, count >>= 1) {
      const weights = new Float32Array(count);
      for (let i = 0; i < count; ++i) {
        // "Start with pyramid-shaped pdf, from 0..1..0"; emphasize its center.
        const triangle = (2 * Math.min(i, count - 1 - i)) / count;
        weights[i] = Math.max(0, Math.min(1, (triangle - 0.8) * 5 + 0.8));
      }
      this.levels.push({
        current: new Float32Array(size),
        previous: new Float32Array(count),
        weights,
      });
    }
  }

  apply(wave) {
    const base = this.levels[0];
    base.current.set(wave);
    for (let level = 1; level < this.levels.length; ++level) {
      const fine = this.levels[level - 1],
        coarse = this.levels[level];
      for (const name of ['current', 'previous']) {
        for (let i = 0; i < coarse[name].length; ++i) {
          coarse[name][i] = (fine[name][2 * i] + fine[name][2 * i + 1]) * 0.5;
        }
      }
    }
    let offset = 0;
    for (let level = this.levels.length - 1; level >= 0; --level) {
      const { current, previous, weights } = this.levels[level];
      const space = current.length - previous.length;
      // The whole coarsest level fits in [0,3). Each finer level searches
      // both children of the best parent, plus one neighbor on each side.
      const first = Math.max(0, 2 * offset - 1);
      const end = Math.min(space, 2 * offset + 3);
      let best_error = Infinity;
      for (let candidate = first; candidate < end; ++candidate) {
        let error = 0;
        for (let i = 0; i < previous.length; ++i) {
          error += Math.abs(current[i + candidate] - previous[i]) * weights[i];
        }
        if (error < best_error) {
          best_error = error;
          offset = candidate;
        }
      }
    }
    base.previous.set(wave.subarray(offset, offset + 480));
    if (offset > 0) {
      wave.set(base.previous);
      // 2.25c zeroed the tail only after a shift. Mode 2 reads 32 samples
      // beyond the visible 480, so even this detail affects the drawn curve.
      wave.fill(0, 480);
    }
  }
}

function quantize_pcm(samples, wave) {
  // The context already supplies 44.1 kHz PCM. Take the newest 576 samples,
  // padding on the left with silence when no full window is available.
  const start = (samples?.length ?? 0) - kWave;
  for (let i = 0; i < kWave; ++i) {
    const sample = samples?.[start + i] ?? 0;
    // Winamp supplied signed 8-bit PCM. Keep normalized values for the wave.
    const pcm = Math.max(-128, Math.min(127, Math.round(sample * 128)));
    wave[i] = pcm / 128;
  }
}

export class MilkDropAudio {
  constructor() {
    this.alignment = new WaveAlignment();
    this.wave = new Float32Array(kWave);
    this.real = new Float32Array(kN);
    this.imag = new Float32Array(kN);
    this.twiddle_cos = new Float32Array(kN / 2);
    this.twiddle_sin = new Float32Array(kN / 2);
    this.window = new Float32Array(kWave);
    this.weight = new Float32Array(512);

    this.reverse = new Uint16Array(kN);
    this.avg = new Float64Array(3);
    this.long_avg = new Float64Array(3);
    this.levels = {};
    for (let i = 0; i < kN; ++i) {
      this.reverse[i] = (this.reverse[i >> 1] >> 1) | ((i & 1) << 9);
      if (i < kN / 2) {
        this.twiddle_cos[i] = Math.cos((2 * Math.PI * i) / kN);
        this.twiddle_sin[i] = -Math.sin((2 * Math.PI * i) / kN);
      }
      if (i < kWave) this.window[i] = 0.5 - 0.5 * Math.cos((2 * Math.PI * i) / kWave);
      if (i < 512) this.weight[i] = -0.02 * Math.log(1 - i / 512);
    }
  }

  update(samples, dt, frame) {
    const { wave } = this;
    quantize_pcm(samples, wave);
    this.alignment.apply(wave);
    this.transform(wave, false);
    // "Only look at bottom half of spectrum! (hence divide by 6 instead of 3)."
    for (const [band, name] of ['bass', 'mid', 'treb'].entries()) {
      const power = this.band_power(band);
      // Convert the 30 fps reference rates into this frame’s elapsed time.
      const fast = (power > this.avg[band] ? 0.2 : 0.5) ** (30 * dt);
      const slow = (frame < 50 ? 0.9 : 0.992) ** (30 * dt);
      this.avg[band] = this.avg[band] * fast + power * (1 - fast);
      this.long_avg[band] = this.long_avg[band] * slow + power * (1 - slow);
      this.levels[name] = this.long_avg[band] < 0.001 ? 1 : power / this.long_avg[band];
      this.levels[name + '_att'] =
        this.long_avg[band] < 0.001 ? 1 : this.avg[band] / this.long_avg[band];
    }
    return this.levels;
  }
  raw_treble(wave) {
    // DoCustomSoundAnalysis transforms the aligned left PCM before DrawWave
    // applies preset scale and smoothing. Only the third band's sum is needed.
    this.transform(wave, false);
    return this.band_power(2);
  }
  band_power(band) {
    let power = 0;
    for (let i = Math.floor((512 * band) / 6); i < Math.floor((512 * (band + 1)) / 6); ++i) {
      power += this.weight[i] * Math.hypot(this.real[i], this.imag[i]);
    }
    return power;
  }
  custom_spectrum(wave, out) {
    // AnalyzeSound damped adjacent PCM samples and ran this FFT before alignment.
    this.transform(wave, true);
    for (let i = 0; i < 512; i++) out[i] = this.weight[i] * Math.hypot(this.real[i], this.imag[i]);
  }
  transform(wave, damp) {
    const { real, imag, reverse } = this;
    real.fill(0);
    imag.fill(0);
    for (let i = 0; i < kWave; i++) {
      const sample = damp ? (wave[i] + wave[Math.max(0, i - 1)]) * 0.5 : wave[i];
      real[reverse[i]] = 128 * sample * this.window[i];
    }
    for (let span = 2; span <= kN; span *= 2) {
      const half = span / 2;
      for (let base = 0; base < kN; base += span) {
        for (let j = 0; j < half; ++j) {
          const a = base + j,
            b = a + half,
            t = (j * kN) / span;
          const re = this.twiddle_cos[t] * real[b] - this.twiddle_sin[t] * imag[b];
          const im = this.twiddle_cos[t] * imag[b] + this.twiddle_sin[t] * real[b];
          real[b] = real[a] - re;
          imag[b] = imag[a] - im;
          real[a] += re;
          imag[a] += im;
        }
      }
    }
  }
}

// Prepare MD2 drawing buffers from the framework's reusable stereo PCM frame.
export class CustomWaveAudio {
  constructor() {
    this.frame_buffers = null;
    this.channels = Array.from({ length: 2 }, () => ({
      wave: new Float32Array(kWave),
      spectrum: new Float32Array(512),
      alignment: new WaveAlignment(),
    }));
  }
  reset() {
    if (!this.frame_buffers) return;
    this.frame_buffers = null;
    for (const ch of this.channels) {
      ch.alignment = new WaveAlignment();
      ch.wave.fill(0);
      ch.spectrum.fill(0);
    }
  }
  update(waves, want_spectrum, analysis) {
    // AudioInput allocates fresh buffers when a source switch commits. Avoid
    // matching the new waveform against the last track's alignment history.
    if (waves !== this.frame_buffers) this.reset();
    if (!waves) return;
    this.frame_buffers = waves;
    for (const [i, ch] of this.channels.entries()) {
      quantize_pcm(waves[i], ch.wave);
      if (want_spectrum) analysis.custom_spectrum(ch.wave, ch.spectrum);
      ch.alignment.apply(ch.wave);
    }
  }
}
