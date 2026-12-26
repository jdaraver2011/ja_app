/*
 * MilkDrop 2 Web (md2web)
 * Copyright (c) 2026 Ryan Geiss.
 * https://www.geisswerks.com/milkdrop2web/
 *
 * Licensed under the Apache License, Version 2.0. See LICENSE.txt.
 * See NOTICE.txt for project credits and OUTPUTS.txt for permissions
 * covering generated images and video.
 */

// HLSL returns the signed fraction and copies the whole part to an out
// argument. Keep both operations in a function call so evaluation stays
// at the original expression site, including inside helpers and loops.
export function modf_call(input, root, indices, suffixes, dest, convert_to, definitions, line) {
  const type_of = v => v.wgsl ?? (v.lanes === 1
    ? (v.kind === 'int' ? 'i32' : 'f32')
    : 'vec' + v.lanes + (v.kind === 'int' ? 'i' : 'f'));
  const type = type_of(input);
  const params = ['x: ' + type], args = [input.text];
  let target = root.text;
  if (!root.private) {
    // Taking the address of the whole local also works for vector swizzles:
    // WGSL does not allow passing a pointer to a vector component.
    params.push('dst: ptr<function, ' + type_of(root) + '>');
    args.push('&' + root.text);
    target = '(*dst)';
  }
  for (const [i, index] of indices.entries()) {
    params.push('idx' + i + ': i32');
    args.push(index);
    target += '[idx' + i + ']';
  }
  const body = [];
  let fraction, whole;
  if (input.kind === 'matrix') {
    body.push('var f: ' + type + ';', 'var w: ' + type + ';');
    for (let r = 0; r < input.rows; r++) {
      const lane = '[' + r + ']' + (input.cols === 1 ? '[0]' : '');
      body.push('let part' + r + ' = modf(x' + lane + ');',
        'f' + lane + ' = part' + r + '.fract;', 'w' + lane + ' = part' + r + '.whole;');
    }
    fraction = 'f';
    whole = 'w';
  } else if (input.kind === 'int') {
    // Splitting an integer directly preserves even values beyond f32 precision.
    fraction = type + '(0)';
    whole = 'x';
  } else {
    body.push('let part = modf(x);');
    fraction = 'part.fract';
    whole = 'part.whole';
  }
  const converted = convert_to({...input, text: whole}, dest, line);
  if (suffixes.length > 1) {
    body.push('let copied = ' + converted.text + ';');
    suffixes.forEach((field, i) => body.push(target + field + ' = copied[' + i + '];'));
  } else body.push(target + suffixes[0] + ' = ' + converted.text + ';');
  body.push('return ' + fraction + ';');
  const signature = '(' + params.join(', ') + ') -> ' + type + ' {\n  ' + body.join('\n  ') + '\n}';
  let helper = definitions.get(signature);
  if (!helper) {
    const name = 'md_modf_' + definitions.size;
    helper = {line, name, text: 'fn ' + name + signature};
    definitions.set(signature, helper);
  }
  return {kind: input.kind, lanes: input.lanes, rows: input.rows, cols: input.cols,
    wgsl: type, text: helper.name + '(' + args.join(', ') + ')'};
}
