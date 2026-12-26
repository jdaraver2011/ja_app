const fs = require('fs');
const vm = require('vm');
const assert = require('node:assert/strict');
const code = fs.readFileSync('app/src/main/assets/music-visualizer/visualizer.js', 'utf8');
const canvas = {
  width: 300, height: 150, dataset: {}, addEventListener() {},
  getContext() { throw Error('GPU mode must not use a 2D presenter'); },
  toDataURL() { throw Error('GPU mode must not encode frames'); }
};
const bytes = Buffer.alloc(3072, 128);
bytes[0] = 42; bytes[1024] = 255; bytes[2048] = 0;
let frame, renders = 0, playing = true, initialized = false;
const ctx = {
  document: {
    getElementById: id => id === 'visual' ? canvas : {textContent: ''},
    createElement() { throw Error('GPU mode must render directly to the visible canvas'); },
    hidden: false
  },
  innerWidth: 0, innerHeight: 0, Uint8Array,
  atob: value => Buffer.from(value, 'base64').toString('binary'),
  requestAnimationFrame(fn) { frame = fn; },
  addEventListener() {},
  window: {
    JaWave: {
      presentationMode: () => 'gpu', isTelevision: () => true,
      isPlaying: () => playing, samplesPacked: () => bytes.toString('base64'),
      present() { throw Error('GPU mode must not send bitmaps'); }
    },
    butterchurn: {createVisualizer(_audio, target, opts) {
      initialized = true;
      assert.equal(target, canvas);
      assert.equal(opts.width, 960); assert.equal(opts.height, 540);
      return {loadPreset() {}, render({audioLevels}) {
        renders++;
        assert.equal(audioLevels.timeByteArray[0], 42);
        assert.equal(audioLevels.timeByteArrayL[0], 255);
        assert.equal(audioLevels.timeByteArrayR[0], 0);
      }};
    }},
    butterchurnPresets: {getPresets: () => ({'Flexi - mindblob mix': {}})}
  }
};
vm.runInNewContext(code, ctx);
assert.equal(initialized, false, 'Wait for a measured viewport before creating WebGL');
ctx.innerWidth = 1920; ctx.innerHeight = 1080;
frame(0);
assert.ok(initialized);
assert.ok(!canvas.dataset.error);
assert.equal(canvas.width, 960); assert.equal(canvas.height, 540);
for (let i = 0; i < 60; i++) frame(i * 1000 / 59.94);
assert.equal(renders, 30);
playing = false; frame(1100); assert.equal(renders, 30);
console.log('Direct GPU canvas, TV size cap, packed PCM and 30 fps pacing passed');
