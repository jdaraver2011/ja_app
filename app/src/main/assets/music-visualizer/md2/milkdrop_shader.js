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

import { modf_call } from './milkdrop_modf.js';
import { shader_tokens } from './milkdrop_shader_preprocessor.js';
import { matrix_type, matrix_compiler } from './milkdrop_matrix.js';
import { noise_specs, sampler_info } from './milkdrop_textures.js';

// Translate the supported subset of MilkDrop preset HLSL. Values carry
// their lane count because WGSL requires explicit scalar-to-vector conversions.
const kTypes = ['', 'f32', 'vec2f', 'vec3f', 'vec4f'];
const kIntTypes = ['', 'i32', 'vec2i', 'vec3i', 'vec4i'];
const kNumericTypes = new Map();
for (const [kind, names] of [['float', kTypes], ['int', kIntTypes]]) {
  for (let lanes = 1; lanes <= 4; lanes++) {
    const type = { kind, lanes, wgsl: names[lanes] };
    kNumericTypes.set(kind + lanes, type);
    if (lanes === 1) kNumericTypes.set(kind, type);
  }
}
// D3DX distinguishes a declared float1 vector from a scalar float even though
// both occupy one WGSL f32. Keep this distinction until overload resolution.
kNumericTypes.set('float1', { ...kNumericTypes.get('float'), vector1: true });
// MilkDrop's D3D9 pixel-shader targets used float precision for HLSL doubles.
// Map half to the same portable f32 path so presets work on devices without shader-f16.
for (const suffix of ['', '1', '2', '3', '4']) {
  const type = kNumericTypes.get('float' + suffix);
  kNumericTypes.set('double' + suffix, type);
  kNumericTypes.set('half' + suffix, type);
}
// HLSL lets a bool participate in arithmetic. Store its normalized 0/1 mask
// as an integer so existing numeric expressions and branch tests can read it.
for (let lanes = 1; lanes <= 4; lanes++) {
  const type = { ...kNumericTypes.get('int' + lanes), boolean: true };
  kNumericTypes.set('bool' + lanes, type);
  if (lanes === 1) kNumericTypes.set('bool', type);
}
for (let r=1;r<=4;r++) for (let c=1;c<=4;c++)
  kNumericTypes.set('float'+r+'x'+c,matrix_type(r,c));
const wgsl_type = (kind, lanes) => (kind === 'int' ? kIntTypes : kTypes)[lanes];
const kOperators = new Map([
  ['||', 1],
  ['&&', 2],
  ['==', 3], ['!=', 3],
  ['<', 4], ['<=', 4], ['>', 4], ['>=', 4],
  ['+', 5], ['-', 5],
  ['*', 6], ['/', 6], ['%', 6],
]);
const kAssignments = new Set(['=', '+=', '-=', '*=', '/=', '%=']);
// Component-wise intrinsics share the same argument conversion path.
// The table groups them by arity so malformed calls still report the preset row.
const kComponentCalls = [
  new Set(),
  new Set('abs acos asin atan ceil cos cosh degrees exp exp2 floor frac log log2 radians rsqrt saturate sign sin sinh sqrt round tan tanh trunc'.split(' ')),
  new Set('atan2 max min pow step'.split(' ')),
  new Set('clamp lerp smoothstep'.split(' ')),
];
// Coefficients from the D3DX9 inverse-trig MAD sequence, in Horner order.
const [kAcosC3, kAcosC2, kAcosC1, kAcosC0] = [-0.0187293, 0.0742610, -0.2121144, 1.5707288];
const kShaderPi = Math.fround(Math.PI);

function folded_inverse_trig(name, x) {
  // D3DX folds literals with wider intermediates but uses its f32 pi register.
  const t = Math.abs(x);
  const p = ((kAcosC3*t + kAcosC2)*t + kAcosC1)*t + kAcosC0;
  const angle = p * Math.sqrt(1-t);
  const acos = x < 0 ? kShaderPi-angle : angle;
  return Math.fround(name === 'asin' ? kShaderPi/2-acos : acos);
}

const kWgslNames = new Map([['frac', 'fract'], ['rsqrt', 'inverseSqrt'], ['lerp', 'mix']]);
const value = (text, lanes, kind = 'float') => ({ text, lanes, kind });

export function translate_shader(rows, preset, stage, uniformity_retry = false) {
  function fail(line, message) {
    throw new SyntaxError(`${preset}, ${stage}_${line}: ${message}\n${rows[line - 1] ?? ''}`);
  }
  const matrices = matrix_compiler(fail, (a,b,line) => guarded_product(a,b,1,line));
  const tokens = shader_tokens(rows, fail);
  let at = 0;
  const peek = () => tokens[at].s;
  function take(expected) {
    if (peek() !== expected) fail(tokens[at].line, 'expected ' + expected + ', found ' + peek());
    at++;
  }
  function identifier() {
    if (!/^[A-Za-z_]\w*$/.test(peek())) fail(tokens[at].line, 'expected an identifier');
    return tokens[at++].s;
  }
  let symbols = new Map(
    Object.entries({
      // MilkDrop's include.fx uses M_PI_2 for a full turn (2*pi).
      M_PI: value('f32(3.14159265359)', 1),
      M_PI_2: value('f32(6.28318530718)', 1),
      M_INV_PI_2: value('f32(0.159154943091895)', 1),
      true: {...value('1i', 1, 'int'), literal: true},
      false: {...value('0i', 1, 'int'), literal: true},
      ret: value('ret', 3),
      uv: value('uv', 2),
      rad: value('radius', 1),
      ang: value('angle', 1),
      ...(stage === 'comp' ? { hue_shader: value('hue', 3) } : {}),
      // Native composite shaders define both names as the same input.
      uv_orig: value(stage === 'comp' ? 'uv' : 'original_uv', 2),
    }),
  );
  const math_helpers = new Map();
  const module_rows = [];
  let statements = [];
  let writable = new Set(['ret','uv','uv_orig','rad','ang']);
  const written = new Set();
  const written_again = new Set();
  function record_write(name) {
    if (written.has(name)) written_again.add(name);
    written.add(name);
  }
  // An intrinsic's out argument writes through the same register aliases
  // as an assignment. Find its top-level comma before choosing register storage.
  for (let i = 0; i < tokens.length; i++) {
    if (!['modf', 'sincos'].includes(tokens[i].s) || tokens[i+1]?.s !== '(') continue;
    let depth = 0;
    for (let j = i+2; j < tokens.length; j++) {
      const token = tokens[j].s;
      if (!depth && (token === ',' || token === ')')) {
        if (token === ')') break;
        record_write(tokens[j+1]?.s);
      }
      if (token === '(' || token === '[') depth++;
      if (token === ')' || token === ']') depth--;
    }
  }
  // Discover possible writes before translating reads: a helper defined earlier
  // can read a register after shader_body has changed it. False positives only
  // allocate an extra copy; lexical writability is still checked by the parser.
  for (let i=0; i<tokens.length; i++) {
    if (!/^[A-Za-z_]\w*$/.test(tokens[i].s)) continue;
    let j = i+1;
    while (tokens[j]?.s === '[') {
      let depth = 1;
      for (j++; depth && j<tokens.length; j++) {
        if (tokens[j].s === '[') depth++;
        if (tokens[j].s === ']') depth--;
      }
    }
    if (tokens[j]?.s === '.') j+=2;
    const op = tokens[j]?.s;
    if (kAssignments.has(op) || op === '++' || op === '--') record_write(tokens[i].s);
  }
  // HLSL warp inputs are writable by-value copies. Composite uv_orig
  // already aliases the writable uv variable. Preserve untouched warp reads.
  if (stage === 'warp' && written.has('uv_orig')) {
    symbols.set('uv_orig', value('mutable_original_uv', 2));
    statements.push({text:'var mutable_original_uv = original_uv;'});
  }
  // include.fx aliases refer to the same register. Copy the entire register
  // once per invocation so writes through any alias reach all later reads.
  function bind_register(id, source, aliases) {
    const mutable = aliases.some(([name]) => written.has(name));
    const bank = mutable ? 'private_' + id : source;
    if (mutable) {
      module_rows.push({text:'var<private> '+bank+': vec4f;'});
      statements.push({text:bank+' = '+source+';'});
    }
    for (const [name, lane] of aliases) {
      symbols.set(name, {...value(bank+(lane ? '.'+lane : ''),lane ? 1 : 4), private:mutable});
      if (mutable) writable.add(name);
    }
    return bank;
  }
  const registers = Array.from({length:14}, (_,i) => [['_c'+i]]);
  for (const [reg,names] of [
    [2,['time','fps','frame','progress']], [3,['bass','mid','treb','vol']],
    [4,['bass_att','mid_att','treb_att','vol_att']], [12,['mip_x','mip_y','mip_avg']],
    [13,['blur2_min','blur2_max','blur3_min','blur3_max']],
  ]) names.forEach((name,i) => registers[reg].push([name,'xyzw'[i]]));
  for (const [name,reg] of Object.entries({aspect:0,texsize:7,roam_cos:8,roam_sin:9,
    slow_roam_cos:10,slow_roam_sin:11})) registers[reg].push([name]);
  registers[6].push(['blur1_min','z'],['blur1_max','w']);
  registers[12].push(['mip_xy','x']);
  const frame_banks = registers.map((aliases,i) => bind_register('c_'+i,'u.c['+i+']',aliases));
  for (let i=0; i<8; i++) {
    const aliases = [['_q'+'abcdefgh'[i]]];
    for (let j=0; j<4; j++) aliases.push(['q'+(4*i+j+1),'xyzw'[j]]);
    bind_register('q_'+i,'u.q['+i+']',aliases);
  }
  bind_register('rand_frame','u.random',[['rand_frame']]);
  bind_register('rand_preset','u.preset_random',[['rand_preset']]);
  for (const [name,size] of Object.entries({noise_lq:256, noise_mq:256, noise_hq:256,
    noise_lq_lite:32, noisevol_lq:32, noisevol_hq:32})) {
    const input = 'texsize_'+name;
    bind_register(input,`vec4f(${size},${size},1./${size}.,1./${size}.)`,[[input]]);
  }
  const rotations = new Set();
  for (const [group,prefix] of ['s','d','f','vf','uf','rand'].entries()) {
    for (let j=0;j<4;j++) {
      const index=4*group+j+(stage==='comp' && group===5 ? 4 : 0);
      const type=matrix_type(4,3);
      const native='transpose(u.rot['+index+'])';
      const rows=Array.from({length:4},(_,r)=>native+'['+r+']');
      const name = 'rot_'+prefix+(j+1);
      let text = type.wgsl+'('+rows.join(',')+')';
      if (written.has(name)) {
        const local = 'private_'+name;
        module_rows.push({text:'var<private> '+local+': '+type.wgsl+';'});
        statements.push({text:local+' = '+text+';'});
        rotations.add(index);
        writable.add(name);
        text = local;
      }
      symbols.set(name,{...type,text,index,private:written.has(name)});
    }
  }
  const builtins = new Map(symbols);
  let local_names = new Set();
  // HLSL permits an inner declaration to hide an outer variable. Keep the
  // names declared here separate from the bindings visible for lookup.
  function enter_scope() {
    const outer = {symbols, writable, local_names};
    symbols = new Map(symbols);
    writable = new Set(writable);
    local_names = new Set();
    return outer;
  }
  function leave_scope(outer) {
    ({symbols, writable, local_names} = outer);
  }
  const functions = new Map();
  const function_ranges = new Map();
  let return_type = null;
  let next_local = 0;
  let helper_calls = 0;
  let blur_level = 0;
  const textures = new Map();
  const declared = new Map();
  const size_names = new Set();
  // Only populated on the uniformity retry. Each entry is a pure texture read
  // whose coordinates can also be evaluated on the untaken side of an if.
  const movable_samples = [];
  function texture(root) {
    // Native texsize_randNN refers to the file picked for randNN_prefix.
    const slot = /^rand(0[0-9]|1[0-5])(?:_|$)/.exec(root);
    const key = slot ? slot[0].slice(0,6) : root;
    if (!textures.has(key)) textures.set(key,{root, index:textures.size});
    const info = textures.get(key);
    if (slot && root.length>6) info.root=root;
    return 'image_'+info.index;
  }
  function sample(name,coords,line,operation='textureSample',extra='') {
    const {root,mode}=sampler_info(name);
    const dim=noise_specs[root]?.[2] ?? 2;
    if (/^blur[123]$/.test(root)) blur_level=Math.max(blur_level,Number(root[4]));
    // The feedback and blur targets have only mip zero. Explicit LOD also
    // permits a native lookup inside a pixel-dependent branch in WGSL.
    // upload() also creates 3D noise volumes with a single mip level.
    if (operation==='textureSample' && (root==='main' || /^blur[123]$/.test(root) || (uniformity_retry && dim===3))) {
      operation='textureSampleLevel';
      extra=',0.0';
    }
    const uv=convert(coords,dim,line).text;
    return operation+'('+texture(root)+',filter_'+mode+','+uv+extra+')';
  }
  function convert(v, lanes, line, kind = 'float') {
    if (v.kind === 'matrix') fail(line, 'expected a numeric scalar or vector');
    let { text, lanes: width } = v;
    // HLSL narrowing keeps the leading components; only scalars can expand.
    if (width > lanes) {
      text = '(' + text + ').' + 'xyzw'.slice(0, lanes);
      width = lanes;
    }
    if (v.kind !== kind) text = wgsl_type(kind, width) + '(' + text + ')';
    if (width !== lanes) {
      if (width !== 1 || v.vector1) fail(line, 'incompatible vector widths');
      text = wgsl_type(kind, lanes) + '(' + text + ')';
    }
    const result = value(text, lanes, kind);
    if (v.known) {
      const parts = Array.from({length:lanes}, (_, i) => v.known[v.lanes === 1 ? 0 : i]);
      // Only carry conversions whose numeric meaning is unambiguous.
      if (kind === 'float') result.known = parts.map(Math.fround);
      else if (parts.every(x => Number.isFinite(x) && x >= -2147483648 && x <= 2147483647))
        result.known = parts.map(Math.trunc);
    }
    return result;
  }
  function as_float(v,line) {
    return v.kind==='matrix' ? v : {...convert(v,v.lanes,line), vector1:v.vector1};
  }
  function convert_to(v,type,line) {
    if (type.boolean) {
      // Test before conversion to integer: fractional nonzero values are true.
      const input = convert(v, type.lanes, line, v.kind);
      const zero = wgsl_type(v.kind, type.lanes) + '(0)';
      const mask = kIntTypes[type.lanes];
      return value(`select(${mask}(0), ${mask}(1), ${input.text} != ${zero})`, type.lanes, 'int');
    }
    if (type.kind === 'matrix') return matrices.construct(type,[as_float(v,line)],line);
    return {...convert(v,type.lanes,line,type.kind), vector1:type.vector1};
  }
  function common_width(args) {
    const vectors = args.filter(v => v.lanes > 1 || v.vector1);
    return vectors.length ? Math.min(...vectors.map(v => v.lanes)) : 1;
  }
  // Speculation is safe for ordinary arithmetic and division by a nonzero
  // literal. An index, a data-dependent divisor, or a call may need its guard.
  function safe_sample_expression(start, end, allow_texture = false) {
    for (let i=start; i<end; i++) {
      const s = tokens[i].s;
      if (/^[0-9.]/.test(s) || ['(',')','+','-','*',','].includes(s)) continue;
      if (s === '/' && Number.isFinite(Number(tokens[i+1].s)) && Number(tokens[i+1].s) !== 0) continue;
      if (tokens[i-1]?.s === '.' && /^[xyzwrgba]+$/.test(s)) continue;
      if (tokens[i+1]?.s === '(') {
        if (allow_texture && /^tex[23]d$/i.test(s)) continue;
        return false;
      }
      if (symbols.has(s)) continue;
      if (allow_texture && /^sampler_/.test(s) && /^tex[23]d$/i.test(tokens[i-2]?.s)) continue;
      return false;
    }
    return true;
  }
  // A write through an index or swizzle must still normalize each bool lane.
  function components(v, text, lanes) {
    return {...value(text, lanes, v.kind), boolean:v.boolean};
  }
  function output_argument(name, line) {
    const output = identifier();
    if (!writable.has(output)) fail(line, name + ' requires a writable output: ' + output);
    const root = symbols.get(output);
    let dest = root;
    const indices = [];
    while (peek() === '[') {
      take('[');
      const index = expression();
      if (index.lanes !== 1 || (!dest.element && dest.kind !== 'matrix' && dest.lanes === 1))
        fail(line, 'invalid ' + name + ' output subscript');
      indices.push(convert(index, 1, line, 'int').text);
      take(']');
      if (dest.element) { dest = dest.element; continue; }
      if (dest.kind === 'matrix' && dest.cols === 1) {
        let column = '0';
        if (peek() === '[') {
          take('[');
          const col = expression();
          if (col.lanes !== 1) fail(line, 'invalid column subscript');
          column = convert(col, 1, line, 'int').text;
          take(']');
        }
        indices.push(column);
      }
      dest = dest.kind === 'matrix' ? value('', dest.cols) : components(dest, '', 1);
    }
    if (dest.element) fail(line, 'expected an array subscript');
    let suffixes = [''];
    if (peek() === '.') {
      take('.');
      const mask = identifier();
      if (dest.kind === 'matrix') suffixes = matrix_components(dest, mask, line);
      else {
        const alphabet = /^[rgba]+$/.test(mask) ? 'rgba' : 'xyzw';
        if (![...mask].every(c => alphabet.slice(0,dest.lanes).includes(c)))
          fail(line, 'invalid ' + name + ' output swizzle ' + mask);
        suffixes = [...mask].map(c => dest.lanes === 1 ? '' : '.' + c);
      }
      if (new Set(suffixes).size !== suffixes.length) fail(line, 'repeated ' + name + ' output component');
      dest = dest.kind === 'matrix' ? value('', suffixes.length) : components(dest, '', suffixes.length);
    }
    return {root, indices, suffixes, dest};
  }
  function call(name, line) {
    take('(');
    if (name === 'modf' && !functions.has(name)) {
      let input = expression();
      take(',');
      const {root, indices, suffixes, dest} = output_argument(name, line);
      take(')');
      helper_calls++;
      // The out parameter participates in overload resolution. A float1
      // output selects a scalar split; a true scalar output can take .x
      // after the vector split. Widths must also permit copying back.
      if (input.kind === 'float' && dest.kind === 'float') {
        if (input.lanes > 1 && dest.lanes > 1 && input.lanes !== dest.lanes)
          fail(line, 'incompatible modf vector widths');
        if (input.vector1 && dest.lanes > 1) fail(line, 'cannot widen float1 modf output');
        if (dest.vector1) input = convert(input,1,line);
      }
      return modf_call(input, root, indices, suffixes, dest, convert_to, math_helpers, line);
    }
    const lookup=/^tex([23])d(bias|lod|proj)?$/i.exec(name);
    if (lookup) {
      const sampler=identifier(), {root}=sampler_info(sampler);
      const builtin = /^(?:sampler_(?:(?:[fp][wc]|[FP][WC])_)?main|sampler_blur[123])$/.test(sampler)
        || (sampler === 'sampler_'+root && Object.hasOwn(noise_specs,root));
      if (!builtin && !declared.has(sampler)) fail(line,'undeclared sampler '+sampler);
      const dim=Number(lookup[1]);
      if (dim !== (noise_specs[root]?.[2] ?? 2) || (declared.get(sampler) && declared.get(sampler)!==dim))
        fail(line,'texture dimension mismatch for '+sampler);
      take(',');
      const coord_start = at;
      const coords=expression();
      const coord_end = at;
      take(')');
      const modifier=lookup[2]?.toLowerCase();
      if (coords.lanes !== 1 && coords.lanes < (modifier ? 4 : dim)) fail(line,'insufficient texture coordinates for '+name);
      if (!modifier) {
        const read = sample(sampler,coords,line);
        if (uniformity_retry && read.startsWith('textureSample(')) {
          if (safe_sample_expression(coord_start, coord_end)) movable_samples.push({read, line});
        }
        return value(read,4);
      }
      const v=convert(coords,4,line).text;
      const xyz=value('('+v+').'+('xyz'.slice(0,dim)),dim);
      if (modifier==='proj') return value(sample(sampler,value('('+xyz.text+'/('+v+').w)',dim),line),4);
      return value(sample(sampler,xyz,line,modifier==='lod'?'textureSampleLevel':'textureSampleBias',',('+v+').w'),4);
    }
    const args = [];
    const args_start = at;
    if (peek() !== ')') {
      args.push(expression());
      while (peek() === ',') {
        take(',');
        args.push(expression());
      }
    }
    take(')');
    const overloads = functions.get(name);
    if (overloads) {
      const candidates = overloads.filter(fn => fn.params.length === args.length);
      if (!candidates.length) fail(line, 'wrong argument count for ' + name);
      // Keep the ordinary conversion path when arity decides the call. With
      // competing overloads, resolve exact float-vector signatures only. Some
      // scalar HLSL type distinctions disappear during expression lowering.
      const fn = candidates.length === 1 ? candidates[0] :
        candidates.find(fn => fn.params.every((p, i) => p.kind === 'float' &&
          p.lanes >= 2 && same_type(p, args[i])));
      if (!fn) fail(line, 'no exact overload for ' + name);
      const actual = args.map((v, i) => convert_to(v,fn.params[i],line).text);
      const read = fn.id+'('+actual.join(', ')+')';
      if (fn.movable && safe_sample_expression(args_start, at-1))
        movable_samples.push({read, line});
      else helper_calls++;
      return {...fn.type,text:read};
    }
    // HLSL fmod and WGSL floating-point % both use a truncated quotient.
    if (name === 'fmod' && args.length === 2)
      return arithmetic('%', args[0], args[1], common_width(args), 'float', line);
    if (name==='mul' && args.length===2) {
      const [a,b]=args.map(v=>as_float(v,line));
      if (a.kind==='matrix' || b.kind==='matrix') return matrices.multiply(a,b,line);
      const width=common_width([a,b]);
      if ((a.lanes === 1 && !a.vector1) || (b.lanes === 1 && !b.vector1)) return arithmetic('*',args[0],args[1],width,'float',line);
      return guarded_dot(a,b,width,line);
    }
    if (args.length===1 && args[0].kind==='matrix') {
      const a=args[0];
      if (name==='transpose') return matrices.transpose(a,line);
      if (name==='determinant' && a.rows===a.cols) {
        if (a.rows===1) return value(a.text+'[0][0]',1);
        // The determinant is invariant under transpose.
        const columns=Array.from({length:a.rows},(_,i)=>'p0['+i+']');
        return matrices.emit({kind:'float',lanes:1},[a],
          'determinant(mat'+a.rows+'x'+a.cols+'f('+columns.join(',')+'))',line);
      }
    }
    const type = kNumericTypes.get(name);
    if (type) {
      if (type.kind==='matrix') return matrices.construct(type,args.map(v=>as_float(v,line)),line);
      if (args.length === 1) return convert_to(args[0], type, line);
      if (args.reduce((sum, a) => sum + a.lanes, 0) !== type.lanes)
        fail(line, 'invalid constructor ' + name);
      const parts = args.map(a => type.boolean
        ? convert_to(a, {...type, lanes:a.lanes}, line)
        : convert(a, a.lanes, line, type.kind));
      const result = value(type.wgsl + '(' + parts.map(p => p.text).join(',') + ')', type.lanes, type.kind);
      if (parts.every(p => p.known)) result.known = parts.flatMap(p => p.known);
      return result;
    }
    if (name === 'GetMain' || name === 'GetPixel' || /^GetBlur[123]$/.test(name)) {
      // Acid Mandala passes a sampled color as a UV. Let sample() apply the
      // same float2 conversion as tex2D, which takes red and green from RGBA.
      if (args.length !== 1) fail(line, name + ' expects one coordinate argument');
      if (name === 'GetPixel' || name === 'GetMain') return value(sample('sampler_main',args[0],line)+'.rgb',3);
      const level = Number(name.slice(-1));
      blur_level = Math.max(blur_level, level);
      const range = [frame_banks[5]+'.xy',frame_banks[5]+'.zw',frame_banks[6]+'.xy'][level-1];
      return value(`(${sample('sampler_blur'+level,args[0],line)}.rgb*${range}.x+${range}.y)`, 3);
    }
    if (args.length === 1 && ['log', 'log2', 'log10', 'asin', 'acos'].includes(name)) {
      const v = as_float(args[0], line);
      const logarithm = name.startsWith('log');
      const scalar = logarithm ? 'md_log2' : 'md_' + name;
      if (!logarithm && v.known?.every(x => Math.abs(x) <= 1)) {
        const known = v.known.map(x => folded_inverse_trig(name, x));
        return {...value(kTypes[v.lanes] + '(' + known.join(',') + ')', v.lanes), known};
      }
      if (!logarithm && !math_helpers.has('md_acos')) {
        // D3DX implements sqrt using RSQ then RCP. RSQ takes the magnitude,
        // so the curve turns back beyond |x|=1. Mandelverse can sample this region.
        // The Intel D3D9 readback also treats NaN as zero and flushes subnormals.
        const text = `fn md_acos(input_value: f32) -> f32 {
  let bits = bitcast<u32>(input_value) & 0x7fffffffu;
  let x = select(input_value, 0.0, bits > 0x7f800000u || bits < 0x00800000u);
  let t = abs(x);
  let limit = 0x1.fffffep+127f;
  // Above this bound the polynomial times the root already exceeds FLT_MAX.
  // Avoid WGSL overflow even for the -FLT_MAX produced by a black log sample.
  if (t >= 1e12) { return select(-limit, 0.0, x < 0.0); }
  let p = fma(fma(fma(${kAcosC3}, t, ${kAcosC2}), t, ${kAcosC1}), t, ${kAcosC0});
  let root = sqrt(abs(1.0 - t));
  var angle: f32;
  if (t > 1e10 && p <= -limit / max(root, 1.0)) { angle = -limit; }
  else { angle = p * root; }
  if (x < 0.0) {
    // Preserve the two D3DX MADs: the first can saturate before the second adds angle.
    if (angle < -0.5 * limit) { return limit + angle; }
    return fma(-2.0, angle, ${kShaderPi}) + angle;
  }
  return angle;
}`;
        math_helpers.set('md_acos', {line, text});
      }
      if (!math_helpers.has(scalar)) {
        // DX9 LOG ignores the sign bit and returns -FLT_MAX for zero.
        const body = logarithm
          ? 'if (x == 0.0) { return -0x1.fffffep+127f; } return log2(abs(x));'
          : 'return ' + kShaderPi/2 + ' - md_acos(x);';
        math_helpers.set(scalar, {line, text: 'fn ' + scalar + '(x:f32)->f32 { ' + body + ' }'});
      }
      let result;
      if (v.kind === 'matrix') result = matrices.component_call(scalar, [v], line);
      else if (v.lanes === 1) result = value(scalar + '(' + v.text + ')',1);
      else {
        const components = Array.from({length:v.lanes}, (_,i) => scalar + '(p0[' + i + '])');
        result = matrices.emit({kind:'float', lanes:v.lanes}, [v],
          kTypes[v.lanes] + '(' + components.join(',') + ')', line);
      }
      if (name !== 'log' && name !== 'log10') return result;
      const scale = value(name === 'log' ? '0.69314718056' : '0.301029995664',1);
      return result.kind === 'matrix' ? matrices.binary('*',result,scale,line)
                                      : value('('+result.text+' * '+scale.text+')',result.lanes);
    }
    // A signed gradient can feed sqrt in native presets. Use its magnitude
    // component by component so negative samples don't poison the feedback.
    const magnitude_sqrt = name === 'sqrt' && args.length === 1;
    // DX9 POW also uses the magnitude, except that literal integer powers
    // can compile to multiplies that preserve the sign of an odd power.
    const magnitude_pow = name === 'pow' && args.length === 2 && !args[1].integer_literal;
    if (magnitude_sqrt || magnitude_pow) {
      const base = as_float(args[0], line);
      args[0] = base.kind === 'matrix' ? matrices.component_call('abs',[base],line)
                                      : {...base, text:'abs('+base.text+')'};
    }
    // HLSL all/any accept numeric scalars and vectors; WGSL reductions
    // require a boolean vector. Keep the translator's numeric bool convention.
    if ((name === 'all' || name === 'any') && args.length === 1) {
      const v = args[0];
      if (v.kind === 'matrix' || v.element) fail(line, 'expected a numeric scalar or vector for ' + name);
      const zero = wgsl_type(v.kind, v.lanes) + '(0)';
      const mask = '(' + v.text + ' != ' + zero + ')';
      const test = v.lanes === 1 ? mask : name + '(' + mask + ')';
      return value('select(0i, 1i, ' + test + ')', 1, 'int');
    }
    if (kComponentCalls[args.length]?.has(name)) {
      if (args.some(v=>v.kind==='matrix')) {
        let operation = kWgslNames.get(name) ?? name;
        if (name === 'clamp') {
          // Matrix operations call a scalar function for each element.
          operation = 'md_clamp_component';
          math_helpers.set(operation, {line, text:
            'fn md_clamp_component(x:f32, lo:f32, hi:f32) -> f32 { return min(max(x, lo), hi); }'});
        }
        return matrices.component_call(operation,args.map(v=>as_float(v,line)),line);
      }
      const lanes = common_width(args);
      const kind = ['min', 'max', 'clamp', 'abs', 'sign'].includes(name) &&
        args.every(a => a.kind === 'int') ? 'int' : 'float';
      const operands = args.map(a => convert(a, lanes, line, kind).text);
      // WGSL rejects reversed constant bounds. Spell out the two comparisons
      // so even bounds that cross in just one lane compile without reordering them.
      if (name === 'clamp') {
        const [x, lo, hi] = operands;
        return value(`min(max(${x},${lo}),${hi})`, lanes, kind);
      }
      return value(`${kWgslNames.get(name) ?? name}(${operands.join(',')})`, lanes, kind);
    }
    // Geometric intrinsics have different result widths. In particular a
    // scalar norm is an absolute value, and WGSL normalize takes a vector.
    if ((name === 'length' || name === 'normalize') && args.length === 1) {
      const v = convert(args[0], args[0].lanes, line);
      const scalar = name === 'length' ? 'abs' : 'sign';
      return value(`${v.lanes === 1 ? scalar : name}(${v.text})`, name === 'length' ? 1 : v.lanes);
    }
    // MilkDrop's include.fx expands lum into dot. With float2 input, dot
    // truncates the weights to .xy, as used by grid wars and Aqua Lumens.
    if (name === 'lum' && args.length === 1) {
      name = 'dot';
      args.push(value('vec3f(0.32,0.49,0.29)', 3));
    }
    if ((name === 'dot' || name === 'distance') && args.length === 2) {
      const lanes = common_width(args);
      if (name === 'dot') return guarded_dot(args[0],args[1],lanes,line);
      const [a,b] = args.map(v => convert(v, lanes, line).text);
      if (lanes === 1) return value(`abs(${a} - ${b})`, 1);
      return value(`${name}(${a},${b})`, 1);
    }
    if (name==='reflect' && args.length===2) {
      const width=common_width(args);
      const [i,n]=args.map(a=>convert(a,width,line).text);
      return value(width===1?'('+i+'-2.0*'+n+'*'+n+'*'+i+')':'reflect('+i+','+n+')',width);
    }
    if (name === 'cross' && args.length === 2) {
      const operands = args.map(v => convert(v, 3, line).text);
      return value(`cross(${operands.join(',')})`, 3);
    }
    fail(line, 'unsupported function or argument list: ' + name);
  }
  function atom() {
    const { s, line } = tokens[at];
    let v;
    if (s==='!') {
      at++;
      const operand=atom();
      if (operand.kind==='matrix') return matrices.binary('==',operand,value('0.0',1),line);
      const zero=wgsl_type(operand.kind,operand.lanes)+'(0)';
      const type=kTypes[operand.lanes];
      return {...value('select('+type+'(0),'+type+'(1),'+operand.text+' == '+zero+')',operand.lanes), vector1:operand.vector1};
    }
    if (s === '-' || s === '+') {
      at++;
      v = atom();
      if (v.kind === 'matrix') return s === '+' ? v : matrices.binary('*',v,value('-1.0',1),line);
      return {...value('(' + s.replace('+', '') + v.text + ')', v.lanes, v.kind), known:v.known?.map(x => s === '-' ? -x : x), vector1:v.vector1, literal: v.literal, integer_literal: v.integer_literal, nonzero_literal: v.nonzero_literal};
    }
    if (s === '(' && kNumericTypes.has(tokens[at + 1]?.s) && tokens[at + 2]?.s === ')') {
      const type = kNumericTypes.get(tokens[at + 1].s);
      at += 3;
      return convert_to(atom(),type,line);
    }
    if (s === '(') {
      at++;
      const effects = [];
      let calls_before = helper_calls;
      v = expression();
      // Inferno's (q3,q3) yields the last operand. Keep earlier helper calls
      // inside the expression so their writes occur in order, even in loops.
      while (peek() === ',') {
        if (helper_calls !== calls_before) effects.push(v);
        take(',');
        calls_before = helper_calls;
        v = expression();
      }
      take(')');
      if (effects.length) {
        const typed = [...effects, v].map(a => ({
          ...a, wgsl: a.wgsl ?? wgsl_type(a.kind, a.lanes),
        }));
        const last = typed[effects.length];
        v = matrices.emit({ ...last, known: undefined, literal: false }, typed, 'p' + effects.length, line);
      }
    } else if (/^[.\d]/.test(s) && s !== '.') {
      at++;
      const number = Number(s.replace(/[fF]$/, ''));
      if (!Number.isFinite(number)) fail(line, 'invalid number');
      const kind = /^\d+$/.test(s) ? 'int' : 'float';
      if (kind === 'int' && number > 2147483647) fail(line, 'integer literal outside signed range');
      v = {...value(wgsl_type(kind, 1) + '(' + String(number) + ')', 1, kind), known:[kind === 'float' ? Math.fround(number) : number], literal: true, integer_literal:Number.isInteger(number), nonzero_literal:Math.fround(number) !== 0};
    } else {
      const name = identifier();
      v = peek() === '(' ? call(name, line) : symbols.get(name);
      if (!v && size_names.has(name)) {
        const image=texture(name.slice(8));
        const size='vec2f(textureDimensions('+image+',0).xy)';
        v=value('vec4f('+size+',1.0/'+size+')',4);
      }
      if (!v) fail(line, 'unknown name ' + name);
      if (v.element && peek() !== '[') fail(line, 'expected an array subscript');
      if (v.index !== undefined) rotations.add(v.index);
    }
    while (peek() === '.' || peek() === '[') {
      if (peek()==='[') { v=indexed(v,line); continue; }
      take('.');
      const mask = identifier();
      if (v.kind==='matrix') {
        const parts=matrix_components(v,mask,line).map(component=>'p0'+component);
        const body=kTypes[parts.length]+'('+parts.join(',')+')';
        v=matrices.emit({kind:'float',lanes:parts.length},[v],body,line);
        continue;
      }
      const alphabet = /^[rgba]+$/.test(mask) ? 'rgba' : 'xyzw';
      if (mask.length > 4 || [...mask].some((c) => !alphabet.slice(0, v.lanes).includes(c)))
        fail(line, 'invalid swizzle ' + mask);
      // HLSL permits scalar.xxx. WGSL expresses that broadcast with vec3f(scalar).
      const known = v.known && [...mask].map(c => v.known[alphabet.indexOf(c)]);
      v = v.lanes === 1 ? convert(value(v.text,1,v.kind), mask.length, line, v.kind) : value('(' + v.text + ').' + mask, mask.length, v.kind);
      if (known) v.known = known;
    }
    return v;
  }
  function matrix_components(v,mask,line) {
    const zero_based=mask.startsWith('_m');
    const syntax=zero_based ? /^(?:_m[0-3][0-3]){1,4}$/ : /^(?:_[1-4][1-4]){1,4}$/;
    if (!syntax.test(mask)) fail(line,'invalid matrix component selector '+mask);
    return mask.slice(1).split('_').map(part=>{
      const [r,c]=part.slice(-2).split('').map(d=>Number(d)-(zero_based?0:1));
      if (r>=v.rows || c>=v.cols) fail(line,'matrix component outside declared dimensions');
      return '['+r+']['+c+']';
    });
  }
  function indexed(v,line) {
    take('[');
    const index=expression();
    if (index.lanes!==1 || (!v.element && v.kind!=='matrix' && v.lanes===1)) fail(line,'invalid subscript');
    take(']');
    let text=v.text+'['+convert(index,1,line,'int').text+']';
    if (v.element) return {...v.element, text};
    if (v.kind==='matrix' && v.cols===1) {
      if (peek()!=='[') return value(text+'[0]',1);
      take('[');
      const col=expression();
      if (col.lanes!==1) fail(line,'expected scalar column index');
      take(']');
      return value(text+'['+convert(col,1,line,'int').text+']',1);
    }
    return v.kind==='matrix'?value(text,v.cols):components(v,text,1);
  }
  function guarded_product(a, b, lanes, line) {
    const type = kTypes[lanes];
    const name = 'md_product_' + lanes;
    if (!math_helpers.has(name)) {
      // Check each lane separately. In a legacy dot product a zero factor
      // suppresses even a nonfinite partner, without masking the other terms.
      const text = `fn ${name}(a: ${type}, b: ${type}) -> ${type} { let zero = ${type}(0); ` +
        'return select(a * b, zero, (a == zero) | (b == zero)); }';
      math_helpers.set(name, {line, text});
    }
    return `${name}(${a}, ${b})`;
  }
  function guarded_dot(a, b, lanes, line) {
    const terms = guarded_product(convert(a,lanes,line).text, convert(b,lanes,line).text, lanes, line);
    // Sum the already-guarded components. Each HLSL argument is evaluated once.
    return value(lanes === 1 ? terms : `dot(${terms}, ${kTypes[lanes]}(1.0))`, 1);
  }
  function arithmetic(op, left, right, lanes, kind, line) {
    const numerator = convert(left, lanes, line, kind);
    const divisor = convert(right, lanes, line, kind);
    const a = numerator.text, b = divisor.text;
    // A finite nonzero literal cannot introduce a zero-times-infinity case.
    if (op === '*' && kind === 'float' && !left.nonzero_literal && !right.nonzero_literal)
      return value(guarded_product(a,b,lanes,line),lanes);
    if (op !== '/' || kind !== 'float' || right.nonzero_literal || divisor.known?.every(x => x !== 0))
      return value('(' + a + ' ' + op + ' ' + b + ')', lanes, kind);

    const type = wgsl_type(kind, lanes);
    // D3DX folds literal divisions by either signed zero to positive zero.
    // Fold only proven constant operands, lane by lane for mixed vectors.
    const folded = numerator.known && divisor.known?.map((x, i) =>
      x === 0 && Number.isFinite(numerator.known[i]));
    if (folded?.every(Boolean))
      return {...value(type + '(0)', lanes), known:Array(lanes).fill(0)};

    const name = 'md_div_' + lanes;
    if (!math_helpers.has(name)) {
      const uint = lanes === 1 ? 'u32' : 'vec' + lanes + 'u';
      // D3D9 computes rcp then mul. For a zero divisor its reciprocal is
      // signed FLT_MAX. Clamp the numerator before multiplying to avoid overflow.
      // Read the sign bit because -0 compares equal to +0. Preserve the
      // numerator's signed zero for 0/0 as in the original division guard.
      const body = [
        'let bits = bitcast<' + uint + '>(b);',
        'let zero_div = ((bits & ' + uint + '(0x7fffffffu)) == ' + uint + '(0)) & (abs(a) <= ' + type + '(0x1.fffffep+127f));',
        'let reciprocal = bitcast<' + type + '>((bits & ' + uint + '(0x80000000u)) | ' + uint + '(0x7f7fffffu));',
        'let limited = clamp(a, ' + type + '(-1), ' + type + '(1)) * reciprocal;',
        'let ordinary = a / select(b, ' + type + '(1), zero_div);',
        'return select(ordinary, select(limited, a, a == ' + type + '(0)), zero_div);',
      ];
      math_helpers.set(name, {line, text:'fn ' + name + '(a: ' + type + ', b: ' + type +
        ') -> ' + type + ' { ' + body.join(' ') + ' }'});
    }
    let text = name + '(' + a + ', ' + b + ')';
    if (folded?.some(Boolean))
      text = 'select(' + text + ', ' + type + '(0), vec' + lanes + '<bool>(' + folded.join(',') + '))';
    return value(text, lanes);
  }
  function expression(min = 1) {
    // Mandelbox assigns a blur sample inside lerp's argument list. An HLSL
    // assignment yields the stored value, after conversion to the target type.
    if (min === 1 && tokens[at+1]?.s === '=' && /^[A-Za-z_]\w*$/.test(peek())) {
      const line = tokens[at].line;
      const name = identifier();
      if (!writable.has(name)) fail(line, 'unknown or read-only target ' + name);
      take('=');
      const dest = symbols.get(name);
      if (dest.element) fail(line, 'expected an array subscript');
      const rhs = convert_to(expression(), dest, line);
      const type = dest.wgsl ?? wgsl_type(dest.kind, dest.lanes);
      const param = dest.private ? '' : ', dst: ptr<function, ' + type + '>';
      const target = dest.private ? dest.text : '(*dst)';
      const signature = '(v: ' + type + param + ') -> ' + type +
        ' { ' + target + ' = v; return v; }';
      if (!math_helpers.has(signature)) {
        const id = 'md_assign_' + math_helpers.size;
        math_helpers.set(signature, {name:id, line, text:'fn ' + id + signature});
      }
      helper_calls++;
      return {...dest, text:math_helpers.get(signature).name + '(' + rhs.text +
        (dest.private ? '' : ', &' + dest.text) + ')'};
    }
    let left = atom();
    while ((kOperators.get(peek()) ?? 0) >= min) {
      const { s: op, line } = tokens[at++];
      const right = expression(kOperators.get(op) + 1);
      if (left.kind==='matrix' || right.kind==='matrix') {
        left=matrices.binary(op,as_float(left,line),as_float(right,line),line);
        continue;
      }
      const lanes = common_width([left, right]);
      const vector1 = lanes === 1 && (left.vector1 || right.vector1);
      const kind = left.kind === right.kind ? left.kind : 'float';
      const {text:a, known:lhs_known} = convert(left, lanes, line, kind);
      const {text:b, known:rhs_known} = convert(right, lanes, line, kind);
      const binary = '(' + a + ' ' + op + ' ' + b + ')';
      if (op === '&&' || op === '||') {
        // Legacy HLSL evaluates both operands, per component. Selecting the
        // right-hand mask also keeps a texture lookup out of short-circuit flow.
        const zero = kTypes[lanes] + '(0)';
        const one = kTypes[lanes] + '(1)';
        const operand_zero = wgsl_type(kind, lanes) + '(0)';
        const right_mask = `select(${zero}, ${one}, ${b} != ${operand_zero})`;
        const mask = op === '&&'
          ? `select(${zero}, ${right_mask}, ${a} != ${operand_zero})`
          : `select(${right_mask}, ${one}, ${a} != ${operand_zero})`;
        left = value(mask, lanes);
      } else if (['<', '<=', '>', '>=', '==', '!='].includes(op)) {
        // HLSL lets presets multiply by a comparison. WGSL requires an explicit
        // numeric mask, with an independent zero or one for each vector lane.
        const type = kTypes[lanes];
        left = value(`select(${type}(0), ${type}(1), ${binary})`, lanes);
      } else {
        left = (op === '/' || op === '*') ? arithmetic(op, left, right, lanes, kind, line) : value(binary, lanes, kind);
      }
      if (lhs_known && rhs_known && ['+', '-', '*', '/'].includes(op) && kind === 'float') {
        const parts = lhs_known.map((x, i) => {
          const y = rhs_known[i];
          if (op === '+') return x + y;
          if (op === '-') return x - y;
          if (op === '*') return x * y;
          return y === 0 ? 0 : x / y;
        }).map(Math.fround);
        if (parts.every(Number.isFinite)) left.known = parts;
      }
      // Keep a one-component vector expression distinct when it feeds another overload.
      if (vector1) left.vector1 = true;
    }
    // Legacy HLSL evaluates both choices. WGSL select takes the false choice first.
    if (min === 1 && peek() === '?') {
      const line = tokens[at++].line;
      const yes = expression();
      take(':');
      const no = expression();
      // D3DX resolves the branches first. A vector condition must then have
      // the same width, unless the combined branch result is a scalar.
      // For the one-lane float/float1 tie D3DX keeps the first branch's shape.
      const branch_width = common_width([yes, no]);
      const branch_vector1 = branch_width === 1 &&
        (yes.vector1 || (yes.lanes > 1 && no.vector1));
      const vector_condition = left.lanes > 1 || left.vector1;
      if (vector_condition && (branch_width > 1 || branch_vector1) && left.lanes !== branch_width)
        fail(line, 'dimension of conditional does not match value');
      const lanes = vector_condition ? left.lanes : branch_width;
      const kind = yes.kind === no.kind ? yes.kind : 'float';
      const mask_width = left.lanes === 1 ? 1 : lanes;
      const mask = convert(left, mask_width, line, left.kind);
      const zero = wgsl_type(mask.kind, mask_width) + '(0)';
      left = value('select(' + convert(convert(no,branch_width,line,kind), lanes, line, kind).text + ', ' +
        convert(convert(yes,branch_width,line,kind), lanes, line, kind).text + ', ' + mask.text + ' != ' + zero + ')', lanes, kind);
      if (lanes === 1 && (branch_vector1 || vector_condition)) left.vector1 = true;
    }
    return left;
  }
  function branch() {
    // WGSL requires braces even for a one-statement HLSL branch. Keep locals
    // declared inside either form out of the enclosing symbol table.
    const outer = enter_scope();
    if (peek() === '{') {
      take('{');
      while (peek() !== '}') statement();
      take('}');
    } else statement();
    leave_scope(outer);
    statements.push({ line: tokens[at - 1].line, text: '}' });
  }
  function statement() {
    // Consume exactly one empty statement: in "if (x); else ..." it is the entire then branch.
    if (peek() === ';') {
      take(';');
      return;
    }
    const line = tokens[at].line;
    if (peek() === '{') {
      statements.push({line, text: '{'});
      branch();
      return;
    }
    if (peek() === 'return' && return_type) {
      take('return');
      const result = convert_to(expression(),return_type,line);
      take(';');
      statements.push({line, text: 'return ' + result.text + ';'});
      return;
    }
    if (peek()==='for') {
      take('for'); take('(');
      if (peek() === ';') take(';');
      else if (is_declaration()) {
        // D3DX keeps the newest header binding visible after the loop, even
        // when it shadows an outer counter. Emit it in the enclosing WGSL
        // block; declaration() gives each incarnation its own WGSL name.
        const enclosing_names = local_names;
        local_names = new Set();
        declaration();
        local_names = enclosing_names;
      } else { assignment(); take(';'); }
      const condition=expression();
      if (condition.lanes!==1) fail(line,'expected scalar loop condition');
      take(';');
      // Reuse the ordinary assignment path, including HLSL type conversions.
      // A multi-component write needs a WGSL continuing block rather than
      // the single statement permitted in a for header.
      const update_start = statements.length;
      assignment();
      take(')');
      const updates = statements.splice(update_start);
      if (updates.length === 1) {
        statements.push({line,text:'for (; '+condition.text+' != 0; '+updates[0].text.slice(0,-1)+') {'});
        branch();
      } else {
        statements.push({line,text:'loop {'});
        statements.push({line,text:'if (!('+condition.text+' != 0)) { break; }'});
        statements.push({line,text:'{'});
        branch();
        statements.push({line,text:'continuing {'}, ...updates, {line,text:'}'}, {line,text:'}'});
      }
      return;
    }
    if (peek() === 'if' || peek() === 'while') {
      const keyword = peek();
      take(keyword);
      take('(');
      const condition = expression();
      if (condition.lanes !== 1) fail(line, keyword + ' requires a scalar condition');
      take(')');
      const start = statements.length;
      const first_sample = movable_samples.length;
      const calls_before = helper_calls;
      statements.push({ line, text: keyword + ' (' + condition.text + ' != 0) {' });
      branch();
      const body = statements[start+1];
      if (keyword === 'if' && statements.length === start+3 && body.simple_write &&
          helper_calls === calls_before && movable_samples.length > first_sample) {
        // Exactly one assignment, with no helper/out-parameter writes. Evaluate
        // the condition first (it can have side effects), then only the reads.
        // The destination, remaining RHS arithmetic, and any else stay guarded.
        const flag = 'condition_' + next_local++;
        const before = [{line, text:'let '+flag+' = '+condition.text+' != 0;'}];
        for (const {read,line:sample_line} of movable_samples.slice(first_sample)) {
          if (!body.text.includes(read)) continue;
          const temp = 'sample_' + next_local++;
          before.push({line:sample_line, text:'let '+temp+' = '+read+';'});
          body.text = body.text.replaceAll(read,temp);
        }
        statements[start].text = 'if ('+flag+') {';
        statements.splice(start,0,...before);
      }
      if (keyword === 'if' && peek() === 'else') {
        statements.push({ line: tokens[at].line, text: 'else {' });
        take('else');
        branch();
      }
      return;
    }
    if (is_declaration()) {
      declaration();
      return;
    }
    // HLSL evaluates a comma statement left to right, even under an unbraced if.
    // Bass Zoom's trailing arithmetic is unused, but a helper may write a global.
    do {
      if (peek() === 'sincos' && tokens[at+1]?.s === '(' && !functions.has('sincos'))
        sincos_statement(tokens[at].line);
      else if (starts_assignment()) assignment();
      else {
        const operand_line = tokens[at].line;
        const calls_before = helper_calls;
        const result = expression();
        if (helper_calls !== calls_before)
          statements.push({line: operand_line, text: '_ = ' + result.text + ';'});
      }
      if (peek() !== ',') break;
      take(',');
      // Some legacy shaders end their final statement with a comma. The
      // closing brace makes this unambiguous; commas inside calls still parse normally.
      if (peek() === '}') return;
    } while (true);
    take(';');
  }
  function sincos_statement(line) {
    take('sincos');
    take('(');
    const input = as_float(expression(), line);
    if (input.kind === 'matrix' || input.element) fail(line, 'sincos expects a scalar or vector');
    // Snapshot the angle and both destination indices before either copy-out.
    // In sincos(x, x, c), cosine must still see the original x.
    const angle = 'angle_' + next_local++;
    statements.push({line, text: 'let ' + angle + ' = ' + input.text + ';'});
    const writes = [];
    for (const fn of ['sin', 'cos']) {
      take(',');
      const {root, indices, suffixes, dest} = output_argument('sincos', line);
      let target = root.text;
      for (const index of indices) {
        const slot = 'index_' + next_local++;
        statements.push({line, text: 'let ' + slot + ' = ' + index + ';'});
        target += '[' + slot + ']';
      }
      const result = convert_to({...input, text: fn + '(' + angle + ')'}, dest, line);
      if (suffixes.length === 1) {
        writes.push(target + suffixes[0] + ' = ' + result.text + ';');
      } else {
        // WGSL requires a separate store for each lane of an output swizzle.
        const temp = 'trig_' + next_local++;
        statements.push({line, text: 'let ' + temp + ' = ' + result.text + ';'});
        suffixes.forEach((suffix, i) => writes.push(target + suffix + ' = ' + temp + '[' + i + '];'));
      }
    }
    take(')');
    for (const text of writes) statements.push({line, text});
  }
  function starts_assignment() {
    if (!/^[A-Za-z_]\w*$/.test(peek())) return false;
    // Look past an indexed or swizzled target without evaluating its indices twice.
    let i = at + 1;
    while (tokens[i].s === '[') {
      let depth = 1;
      while (depth) {
        const token = tokens[++i].s;
        if (token === '<end>') return false;
        if (token === '[') depth++;
        if (token === ']') depth--;
      }
      i++;
    }
    if (tokens[i].s === '.') i += 2;
    const op = tokens[i]?.s;
    return kAssignments.has(op) || op === '++' || op === '--';
  }
  function assignment() {
    const line = tokens[at].line;
    const name = identifier();
    let lhs = symbols.get(name);
    if (!writable.has(name)) fail(line, 'unknown or read-only target ' + name);
    if (lhs.element && peek() !== '[') fail(line, 'expected an array subscript');
    while (peek()==='[') lhs=indexed(lhs,line);
    // The stars loop in Stratospheric Turbulences increments a standalone counter.
    if (peek() === '++' || peek() === '--') {
      if (lhs.boolean) fail(line, 'unsupported increment or decrement of bool');
      if (lhs.kind === 'matrix' || lhs.lanes !== 1) fail(line, 'expected scalar counter');
      statements.push({line, text: lhs.text + (tokens[at++].s === '++' ? ' += 1;' : ' -= 1;')});
      return;
    }
    let swizzle;
    if (peek() === '.') {
      take('.');
      const mask = identifier();
      // WGSL disallows assignment through a multi-component swizzle. An
      // identity swizzle (ret.xyz) is simply assignment to the whole vector.
      if (lhs.kind==='matrix') {
        const targets=matrix_components(lhs,mask,line).map(component=>lhs.text+component);
        if (new Set(targets).size!==targets.length) fail(line,'repeated matrix write component');
        if (targets.length===1) lhs=value(targets[0],1);
        else {
          swizzle=targets;
          lhs=value(kTypes[targets.length]+'('+targets.join(',')+')',targets.length);
        }
      } else if (mask.length === 1 && lhs.lanes > 1 &&
          ('xyzw'.slice(0, lhs.lanes) + 'rgba'.slice(0, lhs.lanes)).includes(mask))
        lhs = components(lhs, lhs.text + '.' + mask, 1);
      else if (mask !== 'xyzw'.slice(0, lhs.lanes) && mask !== 'rgba'.slice(0, lhs.lanes))
        {
          const alphabet=/^[rgba]+$/.test(mask)?'rgba':'xyzw';
          if (mask.length<2 || new Set(mask).size!==mask.length ||
              [...mask].some(c=>!alphabet.slice(0,lhs.lanes).includes(c))) fail(line,'unsupported write swizzle '+mask);
          swizzle=[...mask].map(c=>lhs.text+'.'+c);
          lhs=components(lhs,lhs.text+'.'+mask,mask.length);
        }
    }
    const op = peek();
    if (!kAssignments.has(op)) fail(line, 'expected assignment');
    at++;
    let rhs = expression();
    if (op !== '=' && (lhs.kind==='matrix' || rhs.kind==='matrix')) {
      rhs=matrices.binary(op[0],as_float(lhs,line),as_float(rhs,line),line);
    } else if (op !== '=') {
      // Evaluate in the common type before converting back to the destination.
      const kind = lhs.kind === rhs.kind ? lhs.kind : 'float';
      const lanes = common_width([lhs, rhs]);
      const vector1 = lanes === 1 && (lhs.vector1 || rhs.vector1);
      rhs = arithmetic(op[0], lhs, rhs, lanes, kind, line);
      if (vector1) rhs.vector1 = true;
    }
    const assigned=convert_to(rhs,lhs,line).text;
    if (swizzle) {
      // Evaluate before writing any lanes, including when RHS aliases the target.
      const temp='write_'+next_local++;
      statements.push({line,text:'let '+temp+' = '+assigned+';'});
      swizzle.forEach((target,i)=>statements.push({line,text:target+' = '+temp+'['+i+'];'}));
    } else statements.push({line,text:lhs.text+' = '+assigned+';', simple_write:true});
  }
  function is_declaration() {
    return kNumericTypes.has(peek()) || peek() === 'const' || peek() === 'static';
  }
  function array_initializer(type, line) {
    const element = type.element;
    const entries = [], parts = [];
    let lanes = 0;
    take('{');
    while (peek() !== '}') {
      const grouped = peek() === '{';
      if (grouped) {
        if (lanes) fail(tokens[at].line, 'misaligned array element initializer');
        take('{');
      }
      do {
        const row = tokens[at].line;
        const part = expression();
        if (part.kind === 'matrix' || lanes + part.lanes > element.lanes)
          fail(row, 'too many components in array element');
        parts.push(convert_to(part, {...element, lanes:part.lanes}, row).text);
        lanes += part.lanes;
        if (!grouped || peek() !== ',') break;
        take(',');
      } while (peek() !== '}');
      if (grouped) {
        if (lanes !== element.lanes) fail(tokens[at].line, 'incomplete array element');
        take('}');
      }
      // HLSL brace elision lets ORB supply one flat list of scalar components.
      // Pack each consecutive group into one array element, independent of rows.
      if (lanes === element.lanes) {
        entries.push(parts.length === 1 ? parts[0] : element.wgsl + '(' + parts.join(', ') + ')');
        parts.length = 0;
        lanes = 0;
      }
      if (peek() !== ',') break;
      take(',');
    }
    take('}');
    if (lanes || entries.length !== type.size) fail(line, 'array initializer size mismatch');
    return type.wgsl + '(' + entries.join(', ') + ')';
  }
  function declaration(global = false) {
    let constant = false;
    while (peek() === 'const' || peek() === 'static') {
      if (peek() === 'const') constant = true;
      at++;
    }
    const type = kNumericTypes.get(identifier());
    if (!type) fail(tokens[at - 1].line, 'expected numeric type');
    do {
      const line = tokens[at].line;
      const name = identifier();
      if (global && peek() === '(') {
        define_function(name, type, line);
        return;
      }
      if (local_names.has(name) || (builtins.has(name) && symbols.get(name) === builtins.get(name)))
        fail(line, 'duplicate variable ' + name);
      let declared_type = type;
      if (peek() === '[') {
        take('[');
        const size = Number(peek());
        if (!/^\d+$/.test(peek()) || !Number.isSafeInteger(size) || size < 1 || size > 0xffffffff)
          fail(line, 'expected a positive literal array length');
        at++;
        take(']');
        if (type.kind === 'matrix') fail(line, 'arrays of matrices are unsupported');
        declared_type = {kind:'array', element:type, size, wgsl:'array<' + type.wgsl + ', ' + size + '>'};
      }
      const lhs = {...declared_type,text:'local_'+next_local++, private: global};
      let initializer = '';
      let module_const = false;
      if (peek() === '=') {
        take('=');
        if (lhs.element) {
          const start = at;
          initializer = ' = ' + array_initializer(lhs, line);
          // Literal arithmetic is safe in a module const. A table that reads a
          // frame input must instead be initialized for this fragment.
          module_const = global && constant && !/md_(div|product)_/.test(initializer) && tokens.slice(start, at).every(({s}) =>
            /^[.\d]/.test(s) || ['{','}',',','(',')','+','-','*','/','%'].includes(s));
        } else if (type.kind==='matrix' && peek()==='{') {
          const parts=[];
          function aggregate() {
            take('{');
            while (peek()!=='}') {
              if (peek()==='{') aggregate();
              else parts.push(as_float(expression(),line));
              if (peek()!==',') break;
              take(',');
            }
            take('}');
          }
          aggregate();
          initializer=' = '+matrices.construct(type,parts,line).text;
        } else {
          const rhs = expression();
          const initial = convert_to(rhs, type, line);
          initializer = ' = ' + initial.text;
          // A literal initializer can fold through a local, provided no assignment
          // or out parameter can change it. The initializer counts as one write.
          if (initial.known && !written_again.has(name)) lhs.known = initial.known;
          // Push AX samples mipmapped noise inside a loop bounded by a literal.
          // Preserve that constant so WGSL can prove the loop is uniform.
          module_const = global && constant && rhs.literal && type.kind !== 'matrix';
        }
      } else if (constant) fail(line, 'const requires an initializer');
      if (module_const) {
        module_rows.push({line, text: 'const ' + lhs.text + ': ' + lhs.wgsl + initializer + ';'});
      } else if (global) {
        // Private WGSL storage is per fragment. Initialize inside the entry
        // point since an HLSL initializer can read a live uniform.
        module_rows.push({line, text: 'var<private> ' + lhs.text + ': ' + lhs.wgsl + ';',
          ...(uniformity_retry ? {scratch_name:lhs.text} : {})});
        if (initializer) statements.push({line, text: lhs.text + initializer + ';'});
      } else {
        statements.push({line, text: (constant ? 'let ' : 'var ') + lhs.text + ': ' + lhs.wgsl + initializer + ';'});
      }
      symbols.set(name, lhs);
      local_names.add(name);
      if (constant) writable.delete(name);
      else writable.add(name);
      if (peek() !== ',') break;
      take(',');
    } while (true);
    take(';');
  }
  function same_type(a, b) {
    return a.kind === b.kind && a.lanes === b.lanes && a.rows === b.rows &&
      a.cols === b.cols && !!a.vector1 === !!b.vector1 && !!a.boolean === !!b.boolean;
  }
  function define_function(name, type, line) {
    const outer_rows = statements;
    const outer = enter_scope();
    // Native per-vertex inputs are parameters of shader_body. Helpers get
    // them through arguments; frame uniforms and preset globals remain visible.
    for (const input of ['ret','uv','uv_orig','ang','rad','hue_shader']) {
      symbols.delete(input);
      writable.delete(input);
    }
    statements = module_rows;
    return_type = type;
    const params = [], signature = [], copies = [];
    take('(');
    while (peek() !== ')') {
      let constant = false;
      while (peek() === 'const' || peek() === 'in') {
        if (peek() === 'const') constant = true;
        at++;
      }
      const param_line = tokens[at].line;
      const param_type = kNumericTypes.get(identifier());
      if (!param_type) fail(param_line, 'expected numeric input parameter in ' + name);
      const param_name = identifier();
      if (local_names.has(param_name)) fail(param_line, 'duplicate parameter ' + param_name);
      local_names.add(param_name);
      const id = 'arg_' + params.length;
      signature.push(id + ': ' + param_type.wgsl);
      params.push(param_type);
      // WGSL parameters are immutable. HLSL input parameters are writable
      // copies, so assignment inside a helper must leave its caller untouched.
      const local = constant ? id : 'local_' + next_local++;
      if (!constant) copies.push({line:param_line, text:'var ' + local + ' = ' + id + ';'});
      symbols.set(param_name, {...param_type,text:local});
      if (constant) writable.delete(param_name);
      else writable.add(param_name);
      if (peek() === ')') break;
      take(',');
      if (peek() === ')') fail(param_line,'expected another parameter');
    }
    take(')');
    take('{');
    const body_start = at;
    const overloads = functions.get(name) ?? [];
    if (overloads.some(fn => fn.params.length === params.length &&
        fn.params.every((p, i) => same_type(p, params[i]))))
      fail(line, 'duplicate shader function signature ' + name);
    const id = 'helper_' + function_ranges.size;
    const first_row = statements.length;
    statements.push({line, text:'fn ' + id + '(' + signature.join(', ') + ') -> ' + type.wgsl + ' {'}, ...copies);
    while (peek() !== '}') statement();
    take('}');
    statements.push({line:tokens[at-1].line, text:'}'});
    // A single return wrapping a texture lookup can move just like a direct
    // sample. Inspect the parsed body before leaving the parameter scope.
    const movable = uniformity_retry && tokens[body_start].s === 'return' &&
      tokens[at-2].s === ';' && tokens.slice(body_start+1,at-2).some(t=>/^tex[23]d$/i.test(t.s)) &&
      safe_sample_expression(body_start+1, at-2, true);
    overloads.push({id, type, params, movable});
    functions.set(name, overloads);
    function_ranges.set(id, [first_row, statements.length]);
    return_type = null;
    statements = outer_rows;
    leave_scope(outer);
  }
  // Native presets often put writable scratch variables before shader_body.
  // Give each fragment invocation its own copy, in source initialization order.
  while (true) {
    // Sphery Tales ends a global declaration with ';;'. The extra semicolon
    // is empty here just as it is between statements inside the shader.
    if (peek() === ';') take(';');
    else if (/^sampler(?:2D|3D)?$/i.test(peek())) {
      const type=identifier();
      do {
        const name=identifier();
        declared.set(name,Number(type[7]) || 0);
        if (peek()==='=') {
          take('='); take('sampler_state'); take('{');
          // ApplyShaderParams overrides address and filter states at draw time.
          while (peek()!=='}') { identifier(); take('='); identifier(); take(';'); }
          take('}');
        }
        if (peek()!==',') break;
        take(',');
      } while (true);
      take(';');
    } else if (peek()==='float4' && tokens[at+1]?.s.startsWith('texsize_') && tokens[at+2]?.s===';') {
      take('float4');
      const name = identifier();
      take(';');
      size_names.add(name);
      if (written.has(name) && !symbols.has(name)) {
        const image = texture(name.slice(8));
        const size = 'vec2f(textureDimensions('+image+',0).xy)';
        bind_register(name,'vec4f('+size+',1.0/'+size+')',[[name]]);
      }
    } else if (is_declaration()) declaration(true);
    else break;
  }
  take('shader_body');
  const outer = enter_scope();
  take('{');
  while (peek() !== '}') statement();
  take('}');
  leave_scope(outer);
  take('<end>');
  // WGSL validates unused functions too, unlike the legacy HLSL compiler.
  // Retain only preset helpers reachable from the entry point or other live code.
  const owners = new Map();
  for (const [id, [start, end]] of function_ranges)
    for (let i = start; i < end; i++) owners.set(i, id);
  const generated = [...math_helpers.values(), ...matrices.definitions.values()];
  const live = new Set();
  const pending = [];
  function find_calls(rows) {
    for (const row of rows) {
      for (const match of row.text.matchAll(/\b(helper_\d+)\s*\(/g)) {
        const id = match[1];
        if (function_ranges.has(id) && !live.has(id)) {
          live.add(id);
          pending.push(id);
        }
      }
    }
  }
  find_calls(statements);
  find_calls(generated);
  find_calls(module_rows.filter((_, i) => !owners.has(i)));
  while (pending.length) {
    const [start, end] = function_ranges.get(pending.pop());
    find_calls(module_rows.slice(start, end));
  }
  let definitions = [...generated, ...module_rows.filter((_, i) =>
    !owners.has(i) || live.has(owners.get(i)))];
  if (uniformity_retry) {
    // A private load is conservatively nonuniform in WGSL. If no function
    // outside the entry point references a scratch global, a function-local
    // variable has the same lifetime and lets the validator track its value.
    // Include generated write/modf helpers: they can reference globals too.
    const references = new Set();
    for (const row of definitions) {
      if (row.scratch_name) continue;
      for (const name of row.text.match(/\blocal_\d+\b/g) ?? []) references.add(name);
    }
    const locals = [];
    definitions = definitions.filter(row => {
      if (!row.scratch_name || references.has(row.scratch_name)) return true;
      locals.push({line:row.line, text:row.text.replace('var<private>', 'var')});
      return false;
    });
    // Keep all initializers in their original order after the zeroed declarations.
    statements = [...locals, ...statements];
  }
  return { statements, module_rows:definitions, blur_level, rotations, textures: [...textures.values()] };
}
