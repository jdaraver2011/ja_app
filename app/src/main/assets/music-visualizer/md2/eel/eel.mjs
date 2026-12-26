// md2web JavaScript compiler for the MilkDrop NS-EEL2 preset language.
// Upstream evaluator credits and terms are in ../NS-EEL-LICENSE.txt.
// Standalone MilkDrop preset-equation compiler. Only parser-selected operators,
// numeric literals, and quoted variable keys can reach the JS emitter.
import { ops } from './runtime.mjs';
export { create_shared, create_vm } from './runtime.mjs';

const kToken = /\s+|\/\/[^\n]*|\/\*[\s\S]*?\*\/|\$x[\da-f]+|\$'(?:[^\n])'|\$(?:phi|pi|e)|(?:(?:\d*\.\d*)(?:e[+-]?\d+)?|\d+)|[a-z_]\w*|\|\||&&|[+*/%^&|!=<>-]=|[()[\],;?:+*/%^&|!=<>-]/iy;
const kLevels = [
    ['=','+=','-=','*=','/=','%=','^=','&=','|='], ['?'], ['||','&&'],
    ['==','!=','<','>','<=','>='], ['|'], ['&'], ['+','-'], ['*','/'], ['%','^'],
];
const kPrecedence = new Map(kLevels.flatMap((group, index) => group.map(op => [op, index+1])));
const kFunctionGroups = [
    'sin cos tan asin acos atan log log10 exp abs sign sqr sqrt int floor ceil bnot rand megabuf gmegabuf while',
    'min max pow atan2 sigmoid above below _aboeq _beleq equal band bor exec2 assign loop',
    'if exec3',
];
const kArity = new Map(kFunctionGroups.flatMap((group,i) => group.split(' ').map(name => [name,i+1])));
const kBinary = new Map(Object.entries({
    '+':'add','-':'sub','*':'mul','/':'div','%':'mod','^':'pow','&':'and','|':'or',
    '==':'equal','>':'above','<':'below',
}));

function parse(source) {
    let offset = 0, token, position;
    function fail(message) {
        const line = source.slice(0,position).split('\n').length;
        throw new SyntaxError(`${message} at line ${line}, offset ${position}`);
    }
    function advance() {
        do {
            position = offset;
            if (offset === source.length) { token = ''; return; }
            kToken.lastIndex = offset;
            const match = kToken.exec(source);
            if (!match) fail('Unexpected ' + JSON.stringify(source.slice(offset,offset+12)));
            token = match[0];
            offset = kToken.lastIndex;
        } while (/^(?:\s|\/\/|\/\*)/.test(token));
    }
    function take(expected) {
        if (token !== expected) fail('Expected ' + expected + ', found ' + JSON.stringify(token));
        advance();
    }
    function sequence() {
        const nodes = [];
        while (token && token !== ')' && token !== ',') {
            if (token === ';') { advance(); continue; }
            nodes.push(expression(1));
            if (token !== ';') break;
        }
        return { kind:'sequence', nodes };
    }
    function atom() {
        const raw = token;
        if (['-','+','!'].includes(raw)) {
            advance();
            return { kind:'unary', op:raw, arg:expression(9) };
        }
        if (raw === '(') { advance(); const inner = sequence(); take(')'); return inner; }
        if (/^[\d.$]/.test(raw)) {
            advance();
            let value;
            if (/^\$x/i.test(raw)) value = Number(BigInt.asIntN(32,BigInt('0x' + raw.slice(2))));
            else if (raw.startsWith("$'")) value = raw.charCodeAt(2);
            else if (raw.startsWith('$')) value = ({$pi:Math.PI,$phi:1.61803399,$e:2.71828183})[raw.toLowerCase()];
            else if (/^\d+$/.test(raw)) value = Number(BigInt.asIntN(32, BigInt(raw)));
            else value = raw === '.' ? 0 : Number(raw);
            return { kind:'literal', value };
        }
        if (!/^[a-z_]/i.test(raw)) fail('Expected expression, found ' + JSON.stringify(raw));
        advance();
        const name = raw.toLowerCase();
        if (token !== '(') return { kind:'var', name:name.slice(0,16) };
        advance();
        const args = [];
        if (token !== ')') {
            args.push(sequence());
            while (token === ',') { advance(); args.push(sequence()); }
        }
        take(')');
        if (!kArity.has(name)) fail('Unknown function ' + name);
        if (args.length !== kArity.get(name) || args.some(a=>!a.nodes.length)) fail('Wrong arity for ' + name);
        // NS-EEL2 rewrites >= and <= to these function names. Presets can
        // also call them directly, so share the existing comparison path.
        if (name === '_aboeq' || name === '_beleq')
            return { kind:'binary', op:name === '_aboeq' ? '>=' : '<=', left:args[0], right:args[1] };
        return { kind:'call', name, args };
    }
    function expression(minimum) {
        let left = atom();
        while (token === '[') {
            advance();
            const index = token === ']' ? {kind:'literal',value:0} : expression(1);
            take(']');
            left = {kind:'call',name:'megabuf',args:[{kind:'binary',op:'+',left,right:index}]};
        }
        while (kPrecedence.get(token) === 1 || (kPrecedence.get(token) || 0) >= minimum) {
            const op = token, priority = kPrecedence.get(op);
            advance();
            if (op === '?') {
                const yes = token === ':' ? {kind:'literal',value:0} : expression(1);
                let no = {kind:'literal',value:0};
                if (token === ':') {
                    advance();
                    if (token && ![')',',',';'].includes(token)) no = expression(1);
                }
                left = {kind:'call', name:'if', args:[left,yes,no]};
            } else {
                const right = expression(priority === 1 ? priority : priority + 1);
                left = { kind:'binary', op, left, right };
            }
        }
        return left;
    }
    advance();
    const root = sequence();
    if (token) fail('Unexpected ' + token);
    return root;
}

// Mesh equations can contain several generations of a warp pasted together.
// Only the final motion controls escape the vertex VM, but private variables
// can carry state into the next vertex or frame. Compute those dependencies
// to a fixed point before discarding overwritten or otherwise unused stores.
function prune_vertex_stores(tree, outputs) {
    const statements = [];
    const impure_calls = new Set(['assign','rand','megabuf','gmegabuf','loop','while']);
    function pure(node, reads) {
        switch (node.kind) {
        case 'literal': return true;
        case 'var': reads.add(node.name); return true;
        case 'sequence': return node.nodes.every(n => pure(n, reads));
        case 'unary': return pure(node.arg, reads);
        case 'binary': return kPrecedence.get(node.op) !== 1 &&
            pure(node.left, reads) && pure(node.right, reads);
        case 'call': return !impure_calls.has(node.name) && node.args.every(n => pure(n, reads));
        }
    }
    for (const node of tree.nodes) {
        const reads = new Set();
        if (node.kind === 'binary' && kPrecedence.get(node.op) === 1) {
            // Shared writes, indirect destinations and side effects need the
            // full evaluator. Fall back for the entire block in those cases.
            if (node.left.kind !== 'var' || /^reg\d\d$/.test(node.left.name) || !pure(node.right, reads))
                return tree;
            const dest = node.left.name;
            if (node.op !== '=') reads.add(dest);
            statements.push({node, dest, reads});
        } else if (!pure(node, reads)) return tree;
        // A pure standalone expression has no observable result in a mesh block.
    }
    const across_vertices = new Set(outputs);
    for (;;) {
        const live = new Set(across_vertices);
        const kept = [];
        for (let i = statements.length - 1; i >= 0; --i) {
            const {node, dest, reads} = statements[i];
            if (!live.delete(dest)) continue;
            for (const name of reads) live.add(name);
            kept.push(node);
        }
        const old_size = across_vertices.size;
        for (const name of live) across_vertices.add(name);
        if (across_vertices.size === old_size) return {kind:'sequence', nodes:kept.reverse()};
    }
}

export function compile_eel(source, vertex_outputs) {
    const parsed = parse(source);
    const tree = vertex_outputs ? prune_vertex_stores(parsed, vertex_outputs) : parsed;
    let lines = [], serial = 0;
    function temp(expr) {
        const id = 't' + serial++;
        lines.push('const ' + id + ' = ' + expr + ';');
        return id;
    }
    function location(node) {
        if (node.kind === 'sequence' && node.nodes.length === 1) return location(node.nodes[0]);
        if (node.kind === 'var') {
            const table = /^reg\d\d$/.test(node.name) ? 'vm.shared.registers' : 'vm.vars';
            return table + '[' + JSON.stringify(node.name) + ']';
        }
        if (node.kind === 'call' && ['megabuf','gmegabuf'].includes(node.name)) {
            const index = temp('op.index(' + emit(node.args[0]) + ')');
            if (node.name === 'gmegabuf') return 'vm.shared.ram[' + index + ' & 1048575]';
            // Invalid local addresses use a disposable zero-initialized cell.
            return '((' + index + ' >= 0 && ' + index + ' < 8388608) ? vm.ram : {})[' + index + ']';
        }
        throw new SyntaxError('Expected writable variable or memory cell');
    }
    function read(loc) { return '(' + loc + ' ?? 0)'; }
    function nested(node) {
        const outer = lines;
        lines = [];
        const result = emit(node), inner = lines;
        lines = outer;
        return inner.length ? '(()=>{' + inner.join('\n') + 'return ' + result + '})()' : result;
    }
    function operation(op,a,b) {
        if (op === '!=') return '1-op.equal(' + a + ',' + b + ')';
        if (op === '>=' || op === '<=') return '+(' + a + op + b + ')';
        return 'op.' + kBinary.get(op) + '(' + a + ',' + b + ')';
    }
    function assignment(node,right,operator) {
        const dest = location(node);
        const value = emit(right);
        lines.push(dest + ' = ' + (operator === '=' ? 'op.clean(' + value + ')' :
            operation(operator[0],read(dest),value)) + ';');
        return read(dest);
    }
    function emit(node) {
        switch (node.kind) {
        case 'frame_value': return 'frame_values[' + node.slot + ']';
        case 'literal': return String(node.value);
        case 'var': return read(location(node));
        case 'sequence': {
            let result = '0';
            for (const part of node.nodes) result = emit(part);
            return result;
        }
        case 'unary': {
            const a = emit(node.arg);
            return temp(node.op === '!' ? 'op.bnot(' + a + ')' : node.op + '(' + a + ')');
        }
        case 'binary': {
            if (kPrecedence.get(node.op) === 1) return assignment(node.left,node.right,node.op);
            const a = emit(node.left);
            if (node.op === '&&' || node.op === '||') {
                return temp('+(op.truth(' + a + ')' + node.op + 'op.truth(' + nested(node.right) + '))');
            }
            return temp(operation(node.op,a,emit(node.right)));
        }
        case 'call': {
            const { name,args } = node;
            if (name === 'megabuf' || name === 'gmegabuf') return read(location(node));
            if (name === 'assign') return assignment(args[0],args[1],'=');
            if (name === 'if') return temp('op.truth(' + emit(args[0]) + ')?' + nested(args[1]) + ':' + nested(args[2]));
            if (name === 'loop' || name === 'while') {
                const id = 'r' + serial++;
                const initial = name === 'loop' ? temp(emit(args[0])) : '0';
                const limit = name === 'loop' ? 'op.loop_count(' + initial + ')' : '1048576';
                const body = nested(args.at(-1));
                lines.push('let ' + id + ' = ' + initial + ';','for(let i=0,n=' + limit + ';i<n;i++){',
                    id + '=' + body + ';', ...(name === 'while' ? ['if(!op.truth(' + id + '))break;'] : []),'}');
                return id;
            }
            const values = args.map(emit);
            if (name === 'exec2' || name === 'exec3') return values.at(-1);
            if (name === 'rand') values.unshift('vm');
            return temp('op.' + name + '(' + values.join(',') + ')');
        }
        }
    }
    // A successful pruning pass proves this block has only pure expressions
    // and direct private-variable stores. Its unwritten inputs stay constant
    // for one mesh, except for the coordinates supplied by the vertex loop.
    const can_prepare_mesh = vertex_outputs && tree !== parsed;
    const varying = new Set(['x', 'y', 'rad', 'ang', ...(vertex_outputs || [])]);
    if (can_prepare_mesh) {
        for (const statement of tree.nodes) varying.add(statement.left.name);
    }
    const frame_values = [];
    const frame_slots = new Map();
    function invariant(node) {
        switch (node.kind) {
        case 'literal': return true;
        case 'var': return !varying.has(node.name);
        case 'sequence': return node.nodes.every(invariant);
        case 'unary': return invariant(node.arg);
        case 'binary': return kPrecedence.get(node.op) !== 1 && invariant(node.left) && invariant(node.right);
        case 'call': return node.args.every(invariant);
        }
    }
    // Cache arithmetic, including the original evaluator's rounding. Keep
    // bare loads inline and share identical expressions across use sites.
    function lift(node) {
        if (node.kind === 'literal' || node.kind === 'var') return node;
        if (node.kind === 'sequence') return {...node, nodes:node.nodes.map(lift)};
        if (invariant(node)) {
            const key = JSON.stringify(node);
            if (!frame_slots.has(key)) {
                frame_slots.set(key, frame_values.length);
                frame_values.push(node);
            }
            return {kind:'frame_value', slot:frame_slots.get(key)};
        }
        if (node.kind === 'unary') return {...node, arg:lift(node.arg)};
        if (node.kind === 'binary') return {...node, left:lift(node.left), right:lift(node.right)};
        return {...node, args:node.args.map(lift)};
    }
    const mesh_tree = can_prepare_mesh ? lift(tree) : tree;
    const result = emit(tree);
    const js = '"use strict";\n' + lines.join('\n') + '\nreturn ' + result + ';';
    const fn = new Function('op','vm',js);
    const program = { js, run: vm => fn(ops,vm) };
    if (frame_values.length) {
        lines = [];
        const values = frame_values.map(emit);
        const prepare = new Function('op', 'vm', lines.join('\n') + '\nreturn [' + values.join(',') + '];');
        lines = [];
        const mesh_result = emit(mesh_tree);
        const vertex = new Function('op', 'vm', 'frame_values', lines.join('\n') + '\nreturn ' + mesh_result + ';');
        program.prepare_mesh = vm => {
            const values = prepare(ops, vm);
            return () => vertex(ops, vm, values);
        };
    }
    return program;
}
