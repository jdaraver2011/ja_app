// md2web numeric helpers for reproducing the x87 behavior of MilkDrop NS-EEL2.
// Upstream evaluator credits and terms are in ../NS-EEL-LICENSE.txt.
// x87 FSIN/FCOS compute at extended precision, then FSTP stores toward zero.
// A binary64 Math.sin/cos can round the other way. Keep a low component
// through range reduction and the Taylor polynomial before the directed store.
const kSplitter = 134217729;
export function product_error(a, b, product) {
    const ca = kSplitter*a, cb = kSplitter*b;
    const ah = ca-(ca-a), bh = cb-(cb-b);
    const al = a-ah, bl = b-bh;
    return ((ah*bh-product) + ah*bl + al*bh) + al*bl;
}
const kBits = new DataView(new ArrayBuffer(8));
function toward_zero(hi, lo) {
    if ((hi > 0 && lo < 0) || (hi < 0 && lo > 0)) {
        kBits.setFloat64(0,hi);
        kBits.setBigUint64(0,kBits.getBigUint64(0)-1n);
        return kBits.getFloat64(0);
    }
    return hi;
}
// Paired high/low components of (-1)^k / (2k+1)!.
const kSin = [
    1.0, 0.0,
    -0.16666666666666666, -9.25185853854297e-18,
    0.008333333333333333, 1.1564823173178714e-19,
    -0.0001984126984126984, -1.7209558293420705e-22,
    2.7557319223985893e-06, -1.858393274046472e-22,
    -2.505210838544172e-08, 1.448814070935912e-24,
    1.6059043836821613e-10, 1.2585294588752098e-26,
    -7.647163731819816e-13, -7.03872877733453e-30,
    2.8114572543455206e-15, 1.6508842730861433e-31,
    -8.22063524662433e-18, -2.2141894119604265e-34,
    1.9572941063391263e-20, -1.3643503830087908e-36,
    -3.868170170630684e-23, 8.843177655482344e-40,
];
// Paired high/low components of (-1)^k / (2k)!.
const kCos = [
    1.0, 0.0,
    -0.5, 0.0,
    0.041666666666666664, 2.3129646346357427e-18,
    -0.001388888888888889, 5.300543954373577e-20,
    2.48015873015873e-05, 2.1511947866775882e-23,
    -2.755731922398589e-07, -2.3767714622250297e-23,
    2.08767569878681e-09, -1.20734505911326e-25,
    -1.1470745597729725e-11, -2.0655512752830745e-28,
    4.779477332387385e-14, 4.399205485834081e-31,
    -1.5619206968586225e-16, -1.1910679660273754e-32,
    4.110317623312165e-19, 1.4412973378659527e-36,
    -8.896791392450574e-22, 7.911402614872376e-38,
];
function trig(x, cosine) {
    if (x === 0) return cosine ? 1 : x;
    if (!Number.isFinite(x)) return NaN;
    // FSIN/FCOS leave ST(0) unchanged outside their hardware input range.
    if (Math.abs(x) >= 2 ** 63) return x;
    if (Math.abs(x) > 65536) return cosine ? Math.cos(x) : Math.sin(x);
    const half_pi = Math.PI/2;
    const n = Math.round(x / half_pi);
    const base = n*half_pi;
    const correction = -product_error(n,half_pi,base) - n*6.123233995736766e-17;
    const reduced = x-base;
    const r = reduced+correction;
    const rl = (reduced-r)+correction;
    const z = r*r;
    const zl = product_error(r,r,z) + 2*r*rl;
    const quadrant = (n + (cosine ? 1 : 0)) & 3;
    const coeff = quadrant & 1 ? kCos : kSin;
    let hi = coeff.at(-2), lo = coeff.at(-1);
    for (let i=coeff.length-4;i>=0;i-=2) {
        const p = hi*z;
        const pe = product_error(hi,z,p) + (hi*zl + lo*z);
        const sum = coeff[i]+p;
        const tail = ((coeff[i]-sum)+p) + (coeff[i+1]+pe);
        hi = sum+tail;
        lo = (sum-hi)+tail;
    }
    if (!(quadrant & 1)) {
        const p = r*hi;
        const tail = product_error(r,hi,p) + (rl*hi + r*lo);
        hi = p+tail;
        lo = (p-hi)+tail;
    }
    const result = toward_zero(hi,lo);
    return quadrant >= 2 ? -result : result;
}
export const eel_sin = x => trig(x,false);
export const eel_cos = x => trig(x,true);
