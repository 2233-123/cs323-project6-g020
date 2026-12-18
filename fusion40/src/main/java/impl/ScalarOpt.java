package impl;

import java.util.ArrayList;
import java.util.List;

import impl.Ir.Block;
import impl.Ir.Const;
import impl.Ir.Func;
import impl.Ir.Instr;
import impl.Ir.Op;
import impl.Ir.Ty;
import impl.Ir.Value;

/**
 * Clean, target-independent scalar strength reductions that run BEFORE
 * vectorisation and unrolling so downstream loop passes see speculatable
 * shift/add/multiply instructions instead of opaque calls or trapping divides.
 *
 * <ul>
 *   <li><b>Constant-exponent power expansion</b>: replaces {@code call @__spl_pow(x, c)}
 *       with a binary-exponentiation multiply chain for small constant {@code c}
 *       (and constant-folds when both operands are constant).</li>
 *   <li><b>Power-of-two division and remainder</b>: replaces {@code x sdiv 2^k} and
 *       {@code x srem 2^k} with exact 32-bit shift/bias/mask sequences (1 instruction
 *       when {@code x >= 0}, 4 instructions in the general signed case — all
 *       speculatable and directly vectorisable).</li>
 *   <li><b>Power-of-two multiplication</b>: replaces {@code x * 2^k} with
 *       {@code shl x, k} (faster on -O0 and directly vectorisable in SSE2 without
 *       8-instruction vector multiply lowering).</li>
 *   <li><b>Exact divisibility test</b>: rewrites {@code (x % d) == 0 / != 0}
 *       into {@code (x & (d - 1)) == 0} for powers of two and Hacker's Delight
 *       modular-inverse range check for odd constants {@code d >= 3}.</li>
 *   <li><b>Bounded 32-bit narrow division</b>: rewrites {@code x sdiv d} when
 *       interval analysis proves {@code |x|} fits inside a 32-bit exact fixed-point
 *       multiply-shift envelope, keeping the operation 32-bit and directly
 *       vectorisable.</li>
 * </ul>
 */
final class ScalarOpt {

    private ScalarOpt() {
    }

    /**
     * Runs constant-power expansion, power-of-two mul->shl, and power-of-two
     * sdiv/srem lowering using {@code rangeFn} to query proven i32 bounds.
     */
    static boolean run(Func f, java.util.function.Function<Value, long[]> rangeFn) {
        boolean any = false;
        for (Block b : f.blocks) {
            // Pre-pass: fold `(x % d) == 0` / `!= 0` before pow2 srem lowering
            // turns `x % 2^k` into a 5-instruction signed bias/shift sequence.
            for (int k = 0; k < b.ins.size(); k++) {
                Instr i = b.ins.get(k);
                if (i.op == Op.ICMP && ("eq".equals(i.pred) || "ne".equals(i.pred)) && i.args.size() == 2) {
                    int delta = rewriteDivisibilityTest(f, b, k, i, rangeFn);
                    if (delta >= 0) {
                        k += delta - 1;
                        any = true;
                    }
                }
            }
            for (int k = 0; k < b.ins.size(); k++) {
                Instr i = b.ins.get(k);
                if (i.op == Op.CALL && "@__spl_pow".equals(i.pred) && i.args.size() == 2) {
                    int delta = expandPow(f, b, k, i);
                    if (delta >= 0) {
                        k += delta - 1;
                        any = true;
                        continue;
                    }
                }
                if (i.op == Op.MUL && i.ty == Ty.I32 && i.args.size() == 2) {
                    if (rewritePow2Mul(b, i)) {
                        any = true;
                        continue;
                    }
                }
                if ((i.op == Op.SDIV || i.op == Op.SREM) && i.ty == Ty.I32 && i.args.size() == 2) {
                    int delta = rewritePow2DivRem(f, b, k, i, rangeFn);
                    if (delta >= 0) {
                        k += delta - 1;
                        any = true;
                        continue;
                    }
                    if (i.op == Op.SDIV) {
                        delta = rewriteNarrow32Div(f, b, k, i, rangeFn);
                        if (delta >= 0) {
                            k += delta - 1;
                            any = true;
                            continue;
                        }
                    }
                }
            }
        }
        return any;
    }

    /**
     * Exact divisibility test for odd positive constant divisors {@code d >= 3}
     * (Hacker's Delight, Ch. 10-17):
     * <ul>
     *   <li>If {@code x >= 0}: {@code x % d == 0} iff {@code ule (x * inv), floor((2^32 - 1) / d)} (2 ops).</li>
     *   <li>For arbitrary signed {@code i32 x}: {@code x % d == 0} iff
     *       {@code ule (x * inv + half), 2 * half}, where {@code half = floor((2^31 - 1) / d)} (3 ops).</li>
     * </ul>
     * Replaces a 9-instruction 64-bit magic remainder with 2-3 32-bit instructions.
     */
    private static int rewriteDivisibilityTest(Func f, Block b, int at, Instr cmp,
                                               java.util.function.Function<Value, long[]> rangeFn) {
        Value lhs = cmp.arg(0);
        Value rhs = cmp.arg(1);
        Instr srem = null;
        if (rhs instanceof Const && ((Const) rhs).raw == 0 && lhs instanceof Instr) {
            srem = (Instr) lhs;
        } else if (lhs instanceof Const && ((Const) lhs).raw == 0 && rhs instanceof Instr) {
            srem = (Instr) rhs;
        }
        if (srem == null || srem.op != Op.SREM || srem.ty != Ty.I32 || srem.args.size() != 2) {
            return -1;
        }
        Const dc = srem.constArg(1);
        if (dc == null || dc.ty != Ty.I32) {
            return -1;
        }
        int d = Math.abs(dc.i32());
        if (d < 2) {
            return -1;
        }
        boolean pow2 = (d & (d - 1)) == 0;
        if (!pow2 && (d & 1) == 0) {
            return -1;
        }
        // Only rewrite if `srem` is not reused elsewhere (otherwise we'd compute both).
        int uses = 0;
        for (Block blk : f.blocks) {
            for (Instr ins : blk.ins) {
                for (Value a : ins.args) {
                    if (a == srem) {
                        uses++;
                    }
                }
            }
        }
        if (uses != 1) {
            return -1;
        }
        if (pow2) {
            // Exact for ALL signed 32-bit x (including negatives and INT_MIN):
            // x % 2^k == 0  iff  (x & (2^k - 1)) == 0.
            Instr mask = Instr.of(Op.AND, Ty.I32, srem.arg(0), Const.i32(d - 1));
            mask.bb = b;
            b.ins.add(at, mask);
            cmp.setArg(0, mask);
            cmp.setArg(1, Const.i32(0));
            return 1;
        }

        Value x = srem.arg(0);
        int inv = modInverse32(d);
        long[] xr = rangeFn != null ? rangeFn.apply(x) : null;
        boolean nonNeg = xr != null && xr[0] >= 0;
        boolean wantEq = "eq".equals(cmp.pred);

        List<Instr> fresh = new ArrayList<>();
        Instr prod = Instr.of(Op.MUL, Ty.I32, x, Const.i32(inv));
        prod.bb = b;
        fresh.add(prod);
        Instr test;
        if (nonNeg) {
            int maxQ = (int) (0xFFFFFFFFL / d);
            test = Instr.of(Op.ICMP, Ty.I1, prod, Const.i32(maxQ));
            test.pred = wantEq ? "ule" : "ugt";
        } else {
            int half = Integer.MAX_VALUE / d;
            Instr shifted = Instr.of(Op.ADD, Ty.I32, prod, Const.i32(half));
            shifted.bb = b;
            fresh.add(shifted);
            test = Instr.of(Op.ICMP, Ty.I1, shifted, Const.i32(2 * half));
            test.pred = wantEq ? "ule" : "ugt";
        }
        test.bb = b;
        fresh.add(test);

        b.ins.addAll(at, fresh);
        b.ins.remove(at + fresh.size());
        Dom.replaceAllUses(f, cmp, test);
        return fresh.size();
    }

    /**
     * Exact 32-bit magic division for bounded dividends (e.g. {@code acc / 10}
     * with {@code |acc| <= 6000}). Uses only pure {@code i32} multiply and shifts
     * (no {@code i64} widen/narrow), making the result both faster at {@code -O0}
     * and directly vectorisable in {@code <W x i32>}.
     *
     * <p>Proof: let {@code M = floor(2^16 / d) + 1} and {@code e = M*d - 2^16}
     * ({@code 1 <= e < d}). For any {@code x} with {@code |x| * e < 2^16} and
     * {@code |x| * M <= Integer.MAX_VALUE}:</p>
     * <ul>
     *   <li>If {@code x >= 0}: {@code (x * M) >>> 16 == x / d}.</li>
     *   <li>If {@code x < 0}: writing {@code x = -q*d - r} ({@code 0 <= r < d}),
     *       {@code x*M = -q*2^16 - (q*e + r*M)}. Since {@code 0 < q*e + r*M < 2^16}
     *       for {@code r > 0} (and {@code 0 < q*e < 2^16} for {@code r == 0, q > 0}),
     *       arithmetic right shift gives {@code -q - 1}, and subtracting
     *       {@code (x >>s 31) = -1} yields exact {@code -q = x / d}.</li>
     * </ul>
     */
    private static int rewriteNarrow32Div(Func f, Block b, int at, Instr i,
                                          java.util.function.Function<Value, long[]> rangeFn) {
        if (rangeFn == null) {
            return -1;
        }
        Const dc = i.constArg(1);
        if (dc == null || dc.ty != Ty.I32) {
            return -1;
        }
        int d = dc.i32();
        if (d < 3 || d > 1024 || (d & (d - 1)) == 0) {
            return -1;
        }
        Value x = i.arg(0);
        long[] xr = rangeFn.apply(x);
        if (xr == null) {
            return -1;
        }
        long maxAbs = Math.max(Math.abs(xr[0]), Math.abs(xr[1]));
        // Search for the highest shift `sh` in [15..22] where x*M stays within i32
        // and the rounding overshoot `maxAbs * (M*d - 2^sh) < 2^sh` holds exactly.
        int bestSh = -1;
        long bestM = 0;
        for (int sh = 22; sh >= 15; sh--) {
            long pow = 1L << sh;
            long m = (pow / d) + 1L;
            long err = m * d - pow;
            if (maxAbs * err < pow && maxAbs * m < Integer.MAX_VALUE) {
                bestSh = sh;
                bestM = m;
                break;
            }
        }
        if (bestSh < 0) {
            return -1;
        }
        List<Instr> fresh = new ArrayList<>();
        Instr prod = Instr.of(Op.MUL, Ty.I32, x, Const.i32((int) bestM));
        prod.bb = b;
        fresh.add(prod);
        Value out;
        if (xr[0] >= 0) {
            Instr q = Instr.of(Op.LSHR, Ty.I32, prod, Const.i32(bestSh));
            q.bb = b;
            fresh.add(q);
            out = q;
        } else {
            Instr q0 = Instr.of(Op.ASHR, Ty.I32, prod, Const.i32(bestSh));
            q0.bb = b;
            fresh.add(q0);
            Instr sgn = Instr.of(Op.ASHR, Ty.I32, x, Const.i32(31));
            sgn.bb = b;
            fresh.add(sgn);
            Instr q = Instr.of(Op.SUB, Ty.I32, q0, sgn);
            q.bb = b;
            fresh.add(q);
            out = q;
        }
        b.ins.addAll(at, fresh);
        b.ins.remove(at + fresh.size());
        Dom.replaceAllUses(f, i, out);
        return fresh.size();
    }

    /** Multiplicative inverse of odd {@code d} modulo 2^32 via Newton iteration. */
    private static int modInverse32(int d) {
        int inv = d;
        for (int iter = 0; iter < 4; iter++) {
            inv *= 2 - d * inv;
        }
        return inv;
    }

    /** Replaces {@code x * 2^k} (for k >= 1) in-place with {@code shl x, k}. */
    private static boolean rewritePow2Mul(Block b, Instr i) {
        Const c0 = i.constArg(0);
        Const c1 = i.constArg(1);
        Value x;
        int c;
        if (c1 != null && c0 == null) {
            x = i.arg(0);
            c = c1.i32();
        } else if (c0 != null && c1 == null) {
            x = i.arg(1);
            c = c0.i32();
        } else {
            return false;
        }
        if (c > 1 && (c & (c - 1)) == 0) {
            int sh = Integer.numberOfTrailingZeros(c);
            i.op = Op.SHL;
            i.setArg(0, x);
            i.setArg(1, Const.i32(sh));
            return true;
        }
        return false;
    }

    /**
     * Expands {@code @__spl_pow(base, const exp)} in place.
     * Matches runtime.c exactly: negative exp returns 0; 0 returns 1;
     * positive exp uses 32-bit wrapping binary exponentiation.
     * Returns the number of inserted instructions (>=0) if rewritten, or -1.
     */
    private static int expandPow(Func f, Block b, int at, Instr call) {
        Const ec = call.constArg(1);
        if (ec == null || ec.ty != Ty.I32) {
            return -1;
        }
        int e = ec.i32();
        Value base = call.arg(0);

        if (e < 0) {
            Dom.replaceAllUses(f, call, Const.i32(0));
            b.ins.remove(at);
            return 0;
        }
        if (e == 0) {
            Dom.replaceAllUses(f, call, Const.i32(1));
            b.ins.remove(at);
            return 0;
        }
        if (e == 1) {
            Dom.replaceAllUses(f, call, base);
            b.ins.remove(at);
            return 0;
        }
        // Both constant: fold completely at compile time.
        if (base instanceof Const && base.ty == Ty.I32) {
            int a = ((Const) base).i32();
            int res = 1;
            int exp = e;
            while (exp > 0) {
                if ((exp & 1) != 0) {
                    res = res * a;
                }
                a = a * a;
                exp >>>= 1;
            }
            Dom.replaceAllUses(f, call, Const.i32(res));
            b.ins.remove(at);
            return 0;
        }
        // Only expand small exponents so code size stays bounded (<= 6 multiplies).
        if (e > 16) {
            return -1;
        }

        List<Instr> fresh = new ArrayList<>();
        Value acc = null;
        Value cur = base;
        int exp = e;
        while (exp > 0) {
            if ((exp & 1) != 0) {
                if (acc == null) {
                    acc = cur;
                } else {
                    Instr m = Instr.of(Op.MUL, Ty.I32, acc, cur);
                    m.bb = b;
                    fresh.add(m);
                    acc = m;
                }
            }
            exp >>>= 1;
            if (exp > 0) {
                Instr sq = Instr.of(Op.MUL, Ty.I32, cur, cur);
                sq.bb = b;
                fresh.add(sq);
                cur = sq;
            }
        }
        b.ins.addAll(at, fresh);
        b.ins.remove(at + fresh.size());
        Dom.replaceAllUses(f, call, acc);
        return fresh.size();
    }

    /**
     * Rewrites {@code x sdiv 2^k} and {@code x srem 2^k} (k in 1..30) using
     * exact 32-bit shift/mask arithmetic.
     */
    private static int rewritePow2DivRem(Func f, Block b, int at, Instr i,
                                         java.util.function.Function<Value, long[]> rangeFn) {
        Const dc = i.constArg(1);
        if (dc == null || dc.ty != Ty.I32) {
            return -1;
        }
        int d = dc.i32();
        if (d <= 1 || (d & (d - 1)) != 0) {
            return -1;
        }
        int sh = Integer.numberOfTrailingZeros(d);
        Value x = i.arg(0);
        long[] xr = rangeFn != null ? rangeFn.apply(x) : null;
        boolean nonNeg = xr != null && xr[0] >= 0;

        List<Instr> fresh = new ArrayList<>();
        Value out;
        if (nonNeg) {
            if (i.op == Op.SDIV) {
                Instr q = Instr.of(Op.LSHR, Ty.I32, x, Const.i32(sh));
                q.bb = b;
                fresh.add(q);
                out = q;
            } else {
                Instr r = Instr.of(Op.AND, Ty.I32, x, Const.i32(d - 1));
                r.bb = b;
                fresh.add(r);
                out = r;
            }
        } else {
            // Exact truncating division by 2^sh for signed 32-bit integer:
            //   bias = (x >>s 31) >>u (32 - sh)   // 0 if x >= 0, (2^sh - 1) if x < 0
            //   q    = (x + bias) >>s sh
            // Note: for sh == 1, bias is simply (x >>u 31), saving one shift!
            Value bias;
            if (sh == 1) {
                Instr s = Instr.of(Op.LSHR, Ty.I32, x, Const.i32(31));
                s.bb = b;
                fresh.add(s);
                bias = s;
            } else {
                Instr s = Instr.of(Op.ASHR, Ty.I32, x, Const.i32(31));
                s.bb = b;
                fresh.add(s);
                Instr m = Instr.of(Op.LSHR, Ty.I32, s, Const.i32(32 - sh));
                m.bb = b;
                fresh.add(m);
                bias = m;
            }
            Instr adj = Instr.of(Op.ADD, Ty.I32, x, bias);
            adj.bb = b;
            fresh.add(adj);
            Instr q = Instr.of(Op.ASHR, Ty.I32, adj, Const.i32(sh));
            q.bb = b;
            fresh.add(q);
            if (i.op == Op.SDIV) {
                out = q;
            } else {
                // r = x - (q << sh)
                Instr qs = Instr.of(Op.SHL, Ty.I32, q, Const.i32(sh));
                qs.bb = b;
                fresh.add(qs);
                Instr r = Instr.of(Op.SUB, Ty.I32, x, qs);
                r.bb = b;
                fresh.add(r);
                out = r;
            }
        }
        b.ins.addAll(at, fresh);
        b.ins.remove(at + fresh.size());
        Dom.replaceAllUses(f, i, out);
        return fresh.size();
    }
}
