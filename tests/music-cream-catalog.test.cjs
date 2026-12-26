const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const catalog = JSON.parse(fs.readFileSync(path.join(__dirname,
  '../app/src/main/assets/music-visualizer/cream-catalog.json'), 'utf8'));
assert.match(catalog.revision, /^[a-f0-9]{40}$/);
assert.equal(catalog.entries.length, 9795);
const paths = new Set();
const folders = new Set();
for (const [name, sha, size] of catalog.entries) {
  assert.equal(typeof name, 'string');
  assert.match(name, /\.milk$/i);
  assert.ok(!name.startsWith('/') && !name.includes('\\'));
  assert.ok(name.split('/').every(part => part && part !== '.' && part !== '..'));
  assert.match(sha, /^[a-f0-9]{40}$/);
  assert.ok(size > 0 && size <= 1024 * 1024);
  assert.ok(!paths.has(name));
  paths.add(name);
  folders.add(name.includes('/') ? name.slice(0, name.lastIndexOf('/')) : '');
}
assert.ok(folders.size > 12, 'nested folders must be preserved');
assert.equal(new Set([...folders].map(folder => folder.split('/')[0])).size, 11);
console.log('Cream of the Crop catalog validated:', paths.size, 'presets');
