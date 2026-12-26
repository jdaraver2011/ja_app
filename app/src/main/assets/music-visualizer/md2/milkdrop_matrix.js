/*
 * MilkDrop 2 Web (md2web)
 * Copyright (c) 2026 Ryan Geiss.
 * https://www.geisswerks.com/milkdrop2web/
 *
 * Licensed under the Apache License, Version 2.0. See LICENSE.txt.
 * See NOTICE.txt for project credits and OUTPUTS.txt for permissions
 * covering generated images and video.
 */

// Each HLSL row is one WGSL array element. This also represents 1xN and
// Nx1 without inventing a one-lane WGSL vector or transposing an indexed write.
const scalar_or_vector = (n) => (n === 1 ? 'f32' : 'vec' + n + 'f');
export function matrix_type(rows, cols) {
  return {
    kind: 'matrix',
    rows,
    cols,
    lanes: rows * cols,
    wgsl: `array<${cols === 1 ? 'array<f32, 1>' : scalar_or_vector(cols)}, ${rows}>`,
  };
}

export function matrix_compiler(fail, guarded_product) {
  const definitions = new Map();
  function row(v, name, r) {
    return v.kind === 'matrix' ? name + '[' + r + ']' : name;
  }
  function element(v, name, r, c) {
    const text = row(v, name, r);
    return v.kind !== 'matrix' && v.lanes === 1 ? text : text + '[' + c + ']';
  }
  function build(type, component) {
    const rows = [];
    for (let r = 0; r < type.rows; r++) {
      const fields = Array.from({ length: type.cols }, (_, c) => component(r, c));
      rows.push(
        type.cols === 1
          ? 'array<f32, 1>(' + fields[0] + ')'
          : scalar_or_vector(type.cols) + '(' + fields.join(',') + ')',
      );
    }
    return type.wgsl + '(' + rows.join(',') + ')';
  }
  function emit(type, args, body, line) {
    // Helpers evaluate each source argument once, even if a constructor
    // unpacks a vector or multiplication reads a row several times.
    const signature = args
      .map((a, i) => 'p' + i + ': ' + (a.wgsl ?? scalar_or_vector(a.lanes)))
      .join(', ');
    const result = type.wgsl ?? scalar_or_vector(type.lanes);
    const key = signature + ' -> ' + result + ' ' + body;
    if (!definitions.has(key)) {
      const name = 'matrix_op_' + definitions.size;
      definitions.set(key, {
        name,
        line,
        text: 'fn ' + name + '(' + signature + ') -> ' + result + ' { return ' + body + '; }',
      });
    }
    return {
      ...type,
      text: definitions.get(key).name + '(' + args.map((a) => a.text).join(',') + ')',
    };
  }
  function construct(type, args, line) {
    if (args.length === 1) {
      const a = args[0];
      if (a.rows === type.rows && a.cols === type.cols) return a;
      if (a.kind === 'matrix' && a.rows >= type.rows && a.cols >= type.cols)
        return emit(
          type,
          args,
          build(type, (r, c) => element(a, 'p0', r, c)),
          line,
        );
      if (a.kind !== 'matrix' && a.lanes === 1)
        return emit(
          type,
          args,
          build(type, () => 'p0'),
          line,
        );
    }
    const fields = [];
    for (const [i, a] of args.entries()) {
      for (let r = 0; r < (a.rows ?? 1); r++)
        for (let c = 0; c < (a.cols ?? a.lanes); c++) fields.push(element(a, 'p' + i, r, c));
    }
    if (fields.length !== type.lanes)
      fail(line, 'incorrect component count for matrix constructor');
    return emit(
      type,
      args,
      build(type, (r, c) => fields[r * type.cols + c]),
      line,
    );
  }
  function binary(op, a, b, line) {
    const type = a.kind === 'matrix' ? a : b;
    for (const v of [a, b]) {
      if (v.kind === 'matrix' ? v.rows !== type.rows || v.cols !== type.cols : v.lanes !== 1)
        fail(line, 'incompatible matrix dimensions for ' + op);
    }
    // Ordinary HLSL * is component-wise. Algebraic multiplication is mul().
    const body = build(type, (r, c) => {
      const x = element(a, 'p0', r, c),
        y = element(b, 'p1', r, c);
      if (op === '*') return guarded_product(x,y,line);
      if (op === '&&' || op === '||') return `select(0.,1.,(${x}!=0.) ${op} (${y}!=0.))`;
      const expr = '(' + x + ' ' + op + ' ' + y + ')';
      return ['<', '<=', '>', '>=', '==', '!='].includes(op) ? 'select(0.,1.,' + expr + ')' : expr;
    });
    return emit(type, [a, b], body, line);
  }
  function multiply(a, b, line) {
    if ((a.lanes === 1 && a.kind !== 'matrix') || (b.lanes === 1 && b.kind !== 'matrix'))
      return binary('*', a, b, line);
    const inner = Math.min(a.cols ?? a.lanes, b.rows ?? b.lanes);
    // Legacy shader dot products give a zero contribution when either factor
    // is zero, even if the other came from a divide by zero. Guard each term
    // separately so nonzero coefficients in the same row still contribute.
    function product(r, c) {
      const terms = [];
      for (let k = 0; k < inner; k++) {
        const x = element(a, 'p0', r, k);
        const y = element(b, 'p1', k, b.kind === 'matrix' ? c : k);
        terms.push(guarded_product(x,y,line));
      }
      return terms.join(' + ');
    }
    if (a.kind === 'matrix' && b.kind === 'matrix') {
      const type = matrix_type(a.rows, b.cols);
      return emit(type, [a, b], build(type, product), line);
    }
    const width = a.kind === 'matrix' ? a.rows : b.cols;
    const fields = Array.from({ length: width }, (_, i) =>
      a.kind === 'matrix' ? product(i, 0) : product(0, i),
    );
    return emit(
      { kind: 'float', lanes: width },
      [a, b],
      scalar_or_vector(width) + '(' + fields.join(',') + ')',
      line,
    );
  }
  function component_call(name, args, line) {
    const type = args.find((v) => v.kind === 'matrix');
    for (const v of args) {
      if (v.kind === 'matrix' ? v.rows !== type.rows || v.cols !== type.cols : v.lanes !== 1)
        fail(line, 'incompatible matrix dimensions for ' + name);
    }
    return emit(
      type,
      args,
      build(
        type,
        (r, c) => name + '(' + args.map((v, i) => element(v, 'p' + i, r, c)).join(',') + ')',
      ),
      line,
    );
  }
  function transpose(a, line) {
    const type = matrix_type(a.cols, a.rows);
    return emit(
      type,
      [a],
      build(type, (r, c) => element(a, 'p0', c, r)),
      line,
    );
  }
  return { emit, construct, binary, multiply, transpose, component_call, definitions };
}
