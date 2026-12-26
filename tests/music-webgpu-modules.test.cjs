const fs = require('fs');
const path = require('path');
const assert = require('node:assert/strict');
const root = 'app/src/main/assets/music-visualizer/md2';
const visited = new Set();
function visit(file) {
  if (visited.has(file)) return;
  visited.add(file);
  const source = fs.readFileSync(path.join(root, file), 'utf8');
  for (const match of source.matchAll(/(?:\bfrom\s*|\bimport\s*)['"]([^'"]+)['"]/g)) {
    assert.ok(match[1].startsWith('.'), 'WebGPU modules must be available offline');
    visit(path.normalize(path.join(path.dirname(file), match[1])));
  }
}
visit('milkdrop_embed.js');
assert.equal(visited.size, 23);
for (const notice of ['LICENSE.txt', 'MILKDROP-LICENSE.txt', 'NS-EEL-LICENSE.txt', 'NOTICE.txt', 'OUTPUTS.txt'])
  assert.ok(fs.statSync(path.join(root, notice)).size > 0);
console.log('MilkDrop WebGPU offline module graph and notices passed');
