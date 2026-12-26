/*
 * MilkDrop 2 Web (md2web)
 * Copyright (c) 2026 Ryan Geiss.
 * https://www.geisswerks.com/milkdrop2web/
 *
 * Licensed under the Apache License, Version 2.0. See LICENSE.txt.
 * See NOTICE.txt for project credits and OUTPUTS.txt for permissions
 * covering generated images and video.
 */

// Preprocess each shader independently: warp and composite can reuse macro names.
// Retain the invocation row on expanded tokens so errors point into the .milk file.
export function shader_tokens(rows, fail) {
  const macros = new Map();
  const groups = [];
  const tokens = [];
  const identifier = /^[A-Za-z_]\w*$/;
  const lex = text => text.match(/(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?[fF]?|[A-Za-z_]\w*|&&|\|\||\+\+|--|[!<>=+*/%-]=|[^\s]/g) ?? [];
  let active = true;
  let in_comment = false;

  function expand(words, line) {
    if (!macros.size) return words;
    const result = [];
    let steps = 0;
    const expanding = new Set();
    function append(word) {
      // Bound both depth and total work for nested or doubling macro definitions.
      if (++steps > 65536 || expanding.size > 64) fail(line, 'macro expansion limit exceeded');
      if (!macros.has(word) || expanding.has(word)) {
        result.push(word);
        return;
      }
      expanding.add(word);
      for (const next of macros.get(word)) append(next);
      expanding.delete(word);
    }
    for (const word of words) append(word);
    return result;
  }

  function condition(arg, line) {
    const words = expand(lex(arg), line);
    if (words.length === 1 && /^[1-9]\d*$|^0$/.test(words[0])) return words[0] !== '0';
    if (words.length === 1 && identifier.test(words[0]) && !macros.has(words[0])) return false;
    fail(line, 'expected a decimal integer or integer macro in preprocessor condition');
  }

  function macro_name(arg, line) {
    if (!identifier.test(arg)) fail(line, 'expected one macro name');
    return arg;
  }

  let last_brace_row = -1;
  let macro_has_brace = false;
  const source = rows.map((raw, i) => {
    // Strip comments before recognizing directives, even in skipped branches.
    let row = '', pos = 0;
    while (pos < raw.length) {
      if (in_comment) {
        const end = raw.indexOf('*/', pos);
        if (end < 0) break;
        pos = end + 2;
        in_comment = false;
      } else {
        const comment = /\/[/\*]/g;
        comment.lastIndex = pos;
        const match = comment.exec(raw);
        row += raw.slice(pos, match?.index);
        if (!match || match[0] === '//') break;
        row += ' ';
        in_comment = true;
        pos = comment.lastIndex;
      }
    }
    // A brace in a macro definition may expand later at its invocation.
    if (row.includes('}')) {
      if (/^\s*#\s*define\b/.test(row)) macro_has_brace = true;
      last_brace_row = i;
    }
    return row;
  });

  if (macro_has_brace) last_brace_row = -1;

  let body_seen = false, body_depth = 0, body_closed = false;
  for (const [i, original] of source.entries()) {
    const line = i + 1;
    let row = original;
    // A macro may contain braces, defeating the raw last-brace heuristic.
    // Stop at the actual end of the expanded shader_body instead.
    if (body_closed) {
      if (!groups.length) break;
      if (!/^\s*#\s*(?:if|ifdef|ifndef|elif|else|endif)\b/.test(row)) continue;
    }
    // MilkDrop strips comments, then overwrites the last '}' with its return
    // and closing brace. Zen Walk's author credit never reached the compiler.
    if (last_brace_row >= 0) {
      if (i === last_brace_row)
        row = row.slice(0, row.lastIndexOf('}') + 1);
      if (i > last_brace_row) {
        // A supported preset can wrap its closing brace in #if ... #endif.
        // Finish any open conditional before discarding the rest of the footer.
        if (!groups.length) break;
        if (!row.trimStart().startsWith('#')) continue;
      }
    }
    if (!row.trimStart().startsWith('#')) {
      if (active) {
        for (const s of expand(lex(row), line)) {
          if (s.length === 1 && !/[\w\[\]{}(),;.!=<>+*/%?:-]/.test(s))
            fail(line, 'unsupported token ' + s);
          tokens.push({s, line});
          if (s === 'shader_body' && !body_seen) body_seen = true;
          else if (body_seen && s === '{') body_depth++;
          else if (body_seen && s === '}' && body_depth > 0 && --body_depth === 0) {
            body_closed = true;
            break;
          }
        }
      }
      continue;
    }

    const [, op, arg] = /^#\s*(\w*)\s*(.*)$/.exec(row.trim());
    if (op === 'if' || op === 'ifdef' || op === 'ifndef') {
      const parent = active;
      if (parent) active = op === 'if' ? condition(arg, line)
        : macros.has(macro_name(arg, line)) === (op === 'ifdef');
      groups.push({parent, taken: active, seen_else: false, line});
    } else if (op === 'elif' || op === 'else' || op === 'endif') {
      const group = groups.at(-1);
      if (!group || (op !== 'endif' && group.seen_else)) fail(line, 'unexpected #' + op);
      if (op !== 'elif' && arg) fail(line, 'unexpected text after #' + op);
      if (op === 'endif') {
        active = groups.pop().parent;
      } else {
        active = group.parent && !group.taken && (op === 'else' || condition(arg, line));
        group.taken ||= active;
        group.seen_else = op === 'else';
      }
    } else if (active) {
      if (op === 'define') {
        const match = /^([A-Za-z_]\w*)(.*)$/.exec(arg);
        if (!match) fail(line, 'expected macro name');
        if (match[2].startsWith('(')) fail(line, 'function-like macros are unsupported');
        const body = lex(match[2]);
        if (body.includes('#') || body.includes('\\')) fail(line, 'unsupported macro replacement');
        const old = macros.get(match[1]);
        if (old && old.join(' ') !== body.join(' ')) fail(line, 'conflicting definition of ' + match[1]);
        macros.set(match[1], body);
      } else if (op === 'undef') macros.delete(macro_name(arg, line));
      else fail(line, 'unsupported shader directive #' + op);
    }
  }
  if (in_comment && !body_closed && last_brace_row < 0) fail(rows.length, 'unterminated block comment');
  if (groups.length) fail(groups.at(-1).line, 'missing #endif');
  tokens.push({s: '<end>', line: Math.max(1, rows.length)});
  return tokens;
}
