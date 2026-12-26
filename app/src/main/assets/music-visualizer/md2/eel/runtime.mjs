// Altered JavaScript implementation of MilkDrop NS-EEL2 runtime operations,
// including the random-number generator adapted from nseel-cfunc.c.
// The original evaluator notice follows (also in ../NS-EEL-LICENSE.txt).
/*
Expression Evaluator Library (NS-EEL) v2
Copyright (C) 2004-2008 Cockos Incorporated
Copyright (C) 1999-2003 Nullsoft, Inc.

This software is provided 'as-is', without any express or implied
warranty.  In no event will the authors be held liable for any damages
arising from the use of this software.

Permission is granted to anyone to use this software for any purpose,
including commercial applications, and to alter it and redistribute it
freely, subject to the following restrictions:

1. The origin of this software must not be misrepresented; you must not
   claim that you wrote the original software. If you use this software
   in a product, an acknowledgment in the product documentation would be
   appreciated but is not required.
2. Altered source versions must be plainly marked as such, and must not be
   misrepresented as being the original software.
3. This notice may not be removed or altered from any source distribution.
*/
import { eel_sin, eel_cos, product_error } from "./trig.mjs";
// The x87 precision-control field changes the significand, not the exponent.
// Drop the low 29 fraction bits of a normal binary64 intermediate (53 -> 24).
const kBits = new DataView(new ArrayBuffer(8));
export function chop24(value) {
    kBits.setFloat64(0, value, true);
    kBits.setUint32(0, kBits.getUint32(0, true) & 0xe0000000, true);
    return kBits.getFloat64(0, true);
}
function previous_magnitude24(value) {
    kBits.setFloat64(0,value,true);
    kBits.setBigUint64(0,kBits.getBigUint64(0,true)-(1n<<29n),true);
    return kBits.getFloat64(0,true);
}
function mul24(a,b) {
    const p = a*b, t = chop24(p);
    if (p !== t || !p || !Number.isFinite(p)) return t;
    const error = product_error(a,b,p);
    return (p>0 && error<0) || (p<0 && error>0) ? previous_magnitude24(p) : t;
}
function div24(a,b) {
    const q = a/b, t = chop24(q);
    if (q !== t || !q || !Number.isFinite(q)) return t;
    const n = Math.abs(a), d = Math.abs(b), m = Math.abs(q);
    const p = m*d;
    if (p > n || (p === n && product_error(m,d,p)>0)) return previous_magnitude24(q);
    return t;
}
// Binary64 addition can land exactly on a 24-bit boundary even though the
// mathematical sum lies just below it. Recover the residual before chopping.
function add24(a, b) {
    const sum = a + b;
    const truncated = chop24(sum);
    if (sum !== truncated || !Number.isFinite(sum) || sum === 0) return truncated;
    const delta = sum - a;
    const error = (a - (sum - delta)) + (b - delta);
    if ((sum > 0 && error < 0) || (sum < 0 && error > 0)) {
        return previous_magnitude24(sum);
    }
    return sum;
}
const kEpsilon = 0.00001;
const kMinNormal = 2 ** -1022;
export const truth = x => Math.abs(x) >= kEpsilon;
const s32 = x => x >= -2147483648 && x < 2147483648 ? Math.trunc(x) : -2147483648;
const s64 = x => Math.abs(x) < 2 ** 63 ? BigInt(Math.trunc(x)) : -(1n << 63n);
export const clean = x => Number.isFinite(x) && Math.abs(x) >= kMinNormal ? x : 0;

// MT19937 with the seed used by the 2.25c evaluator.
export function create_shared() {
    const words = new Uint32Array(624);
    words[0] = 0x4141f00d;
    for (let i = 1; i < words.length; i++) {
        const prev = words[i - 1];
        words[i] = Math.imul(1812433253, prev ^ (prev >>> 30)) + i;
    }
    let cursor = words.length;
    function random_word() {
        if (cursor === words.length) {
            for (let i = 0; i < words.length; i++) {
                const pair = (words[i] & 0x80000000) | (words[(i + 1) % 624] & 0x7fffffff);
                words[i] = words[(i + 397) % 624] ^ (pair >>> 1) ^ ((pair & 1) ? 0x9908b0df : 0);
            }
            cursor = 0;
        }
        let y = words[cursor++];
        y ^= y >>> 11;
        y ^= (y << 7) & 0x9d2c5680;
        y ^= (y << 15) & 0xefc60000;
        return (y ^ (y >>> 18)) >>> 0;
    }
    return { registers: Object.create(null), ram: Object.create(null), random_word };
}
export function create_vm(shared = create_shared()) {
    return { vars: Object.create(null), ram: Object.create(null), shared };
}
// Plain assignments sanitize exceptional values. Compound arithmetic writes raw.
// A fixed method table lets the JS engine specialize hot evaluator calls.
// The emitter only selects methods from its operator and function lists.
export const ops = Object.freeze({
    clean, truth, add: add24, sub: (a,b) => add24(a,-b),
    mul: mul24, div: div24,
    mod(a,b) {
        const divisor = s32(Math.abs(b)) >>> 0;
        return divisor ? (s32(Math.abs(a)) >>> 0) % divisor : 0;
    },
    and: (a,b) => Number(s64(a) & s64(b)), or: (a,b) => Number(s64(a) | s64(b)),
    equal: (a,b) => +(!(Math.abs(add24(b,-a)) >= kEpsilon)),
    above: (a,b) => +(!(a<=b)), below: (a,b) => +(!(a>=b)),
    band: (a,b) => +(Math.abs(a)>kEpsilon && Math.abs(b)>kEpsilon),
    bor: (a,b) => +(Math.abs(a)>kEpsilon || Math.abs(b)>kEpsilon),
    bnot: a => +!truth(a), abs: Math.abs, sign: Math.sign, min: (a,b) => a>=b ? b : a, max: (a,b) => a>=b ? a : b,
    sqr: a => mul24(a,a), sqrt: a => chop24(Math.sqrt(Math.abs(a))),
    sin: eel_sin, cos: eel_cos, tan: Math.tan, atan: Math.atan, atan2: Math.atan2,
    asin: Math.asin, acos: Math.acos, log: Math.log, log10: Math.log10,
    exp: Math.exp, pow: Math.pow, int: Math.floor, floor: Math.floor, ceil: Math.ceil,
    sigmoid: (a,b) => chop24(1 / chop24(1 + Math.exp(chop24(-a*b)))),
    rand: (vm,a) => chop24(chop24(vm.shared.random_word() / 4294967295) * Math.max(1,Math.floor(a))),
    index: a => s32(add24(a,kEpsilon)),
    loop_count: a => Math.min(1048576, Math.max(0, s32(a))),
});
