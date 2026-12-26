const fs = require('fs');
const vm = require('vm');
const assert = require('node:assert/strict');
const code = fs.readFileSync('app/src/main/assets/music-visualizer/visualizer.js', 'utf8');
function testPacing(television) {
const canvas = {
  width: 300, height: 150, dataset: {}, addEventListener() {},
  style: {},
  getContext(type, options) {
    assert.equal(type, 'webgl2', 'GPU mode must not use a 2D presenter');
    assert.equal(options.preserveDrawingBuffer, true);
    return {};
  },
  toDataURL() { throw Error('GPU mode must not encode frames'); }
};
const bytes = Buffer.alloc(3072, 128);
bytes[0] = 42; bytes[1024] = 255; bytes[2048] = 0;
let frame, renders = 0, playing = true, initialized = false, resizes = [], clock = 0, cost = 0;
let viewport = '0,0';
const ctx = {
  document: {
    getElementById: id => id === 'visual' ? canvas : {textContent: ''},
    createElement() { throw Error('GPU mode must render directly to the visible canvas'); },
    hidden: false
  },
  innerWidth: 0, innerHeight: 0, Uint8Array,
  performance: {now: () => (clock += cost)},
  atob: value => Buffer.from(value, 'base64').toString('binary'),
  requestAnimationFrame(fn) { frame = fn; },
  addEventListener() {},
  window: {
    JaWave: {
      presentationMode: () => 'gpu', isTelevision: () => television,
      viewportSize: () => viewport,
      isPlaying: () => playing, samplesPacked: () => bytes.toString('base64'),
      present() { throw Error('GPU mode must not send bitmaps'); }
    },
    butterchurn: {createVisualizer(_audio, target, opts) {
      initialized = true;
      assert.equal(target, canvas);
      assert.equal(opts.width, television ? 960 : 1280); assert.equal(opts.height, television ? 540 : 720);
      return {loadPreset() {}, setRendererSize(w, h) { resizes.push([w, h]); }, render({audioLevels}) {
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
viewport = '1920,1080';
frame(0);
assert.ok(initialized);
assert.equal(canvas.style.width, '1920px');
assert.equal(canvas.style.height, '1080px');
assert.ok(!canvas.dataset.error);
assert.equal(canvas.width, television ? 960 : 1280); assert.equal(canvas.height, television ? 540 : 720);
for (let i = 0; i < 60; i++) frame(i * 1000 / 59.94);
assert.equal(renders, television ? 30 : 60);
for (let i = 60; i < 450; i++) frame(i * 1000 / 59.94);
assert.ok(resizes.length > 0, 'Stable frame delivery should increase resolution');
assert.ok(canvas.width > (television ? 960 : 1280) && canvas.height > (television ? 540 : 720));
const widerWidth = canvas.width;
cost = 40;
for (let i = 450; i < 610; i++) frame(i * 1000 / 59.94);
assert.ok(canvas.width < widerWidth, 'Sustained expensive rendering should reduce resolution');
const beforePause = renders;
playing = false; frame(11000); assert.equal(renders, beforePause);
}
testPacing(true);
testPacing(false);
console.log('Direct GPU canvas, adaptive resolution, packed PCM and TV/phone pacing passed');
