"""Boundary checks for read-only min/max and ordered, signed remainder loops."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import random
import tempfile

from run import check, compile_c, compile_spl, run


SIZES = (0, 1, 7, 8, 9, 15, 16, 17, 23, 24, 25, 31, 32, 33, 63, 64, 65)
MODULI = (1, 10, 97, 1000003, 2**30, 2**30 + 1, 2**31 - 1)
DOT = """int main0() {
    int a[80]; int b[80]; int n=read(); int s=read(); int i=3;
    while (i<n+3) { a[i]=read(); b[i]=read(); i=i+1; }
    i=3;
    while (i<n+3) { s=(s+a[i]*b[i])%MOD; i=i+1; }
    write(s); write(i); return 0;
}"""
COLUMN = """int main0() {
    int a[72][13]; int w[72]; int n=read(); int col=read(); int best=read();
    int k=0;
    while (k<72) {
        w[k]=(19*k+5)%47-23;
        int j=0;
        while (j<13) { a[k][j]=(31*k+7*j)%53-26; j=j+1; }
        k=k+1;
    }
    k=START;
    while (TEST) {
        int v=a[ROW][col] + w[k]*w[col+1] EXTRA;
        if (v CMP best) { best=v; }
        k=STEP;
    }
    write(best); write(k); return 0;
}"""


def signed_rows(m):
    rng = random.Random(m)
    for n in SIZES:
        bound = min(m, 1000003)
        for start in (0, m-1, 1-m, -m, m):
            # When the seed is already near INT_MAX, point the first step inward.
            pairs = [(rng.randint(-20, 20), rng.randint(-15, 15)) for _ in range(n)]
            if n:
                pairs[0] = (-1 if start > 0 else 1, 1)
            if m > 2**30:
                pairs = [(-1 if start > 0 else 1, 1)] * n
            yield [n, start, *(x for pair in pairs for x in pair)]
        # Hit +m and -m exactly, including when m=1 or m is near INT_MAX.
        yield [n, 0, *(x for i in range(n) for x in (m, (-1)**i))]
        yield [n, 0, *(x for i in range(n) for x in (bound, (-1)**i))]
    # An outlier forces a scalar restart, possibly after several full groups.
    if m <= 2**30:
        for pos in (0, 1, 7, 8, 9, 15, 16, 23, 30, 31, 32):
            for sign in (-1, 1):
                terms = [(-1)**i * (i % 3) for i in range(33)]
                terms[pos] = sign*(m+1)
                yield [33, 0, *(x for v in terms for x in (v, 1))]
    if m == 10:
        yield [8, 0, 6, 1, 6, 1, -3, 1, *([0, 1]*5)]
    for value in (-2**31, 2**31-1):
        yield [16, 0, value, 1, *([0, 1]*15)]


def programs():
    for m in MODULI:
        yield f"dot_{m}", DOT.replace("MOD", str(m)), list(signed_rows(m)), m <= 2**30
    for name, reverse, row, cmp, extra in (
            ("min_forward", False, "k+2", "<", ""),
            ("max_reverse", True, "k+1", ">", ""),
            ("min_column", False, "k", "<", ""),
            ("dependent", False, "k+1", "<", "+best")):
        code = COLUMN.replace("ROW", row).replace("CMP", cmp).replace("EXTRA", extra)
        code = code.replace("START", "n+2" if reverse else "3")
        code = code.replace("TEST", "k>=3" if reverse else "k<n+3")
        code = code.replace("STEP", "k-1" if reverse else "k+1")
        rows = [[n,c,s] for n in SIZES for c in (0, 7, 12) for s in (-999, 0, 999)]
        yield name, code, rows, not extra


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--core", type=int, default=2)
    args = parser.parse_args()
    os.sched_setaffinity(0, {args.core})
    report = {"jar": hashlib.sha256(args.jar.read_bytes()).hexdigest(), "cases": {}}
    with tempfile.TemporaryDirectory() as folder:
        work = Path(folder)
        for name, code, rows, optimized in programs():
            src = work/(name+".spl")
            src.write_text(code)
            ref = compile_c(src, work, sanitize=True)
            data = [(" ".join(map(str, row))+"\n").encode() for row in rows]
            answers = [run([ref], row).stdout for row in data]
            modes = {}
            for mode in ("native", "portable"):
                if mode == "native":
                    os.environ.pop("SPL_NO_AVX2", None)
                else:
                    os.environ["SPL_NO_AVX2"] = "1"
                exe, _, digest = compile_spl(src, args.jar, work)
                ir = (work/(exe.name+".ll")).read_text()
                marker = "small." if name.startswith("dot_") else "insertelement <8 x i32> poison"
                assert (marker in ir) == optimized, (name, mode)
                assert mode == "native" or "+avx2" not in ir
                for row, answer in zip(data, answers):
                    check(exe, row, answer)
                modes[mode] = digest
            report["cases"][name] = {"checked":len(rows), "optimized":optimized,
                                     "ir_sha256":modes, "source":code, "inputs":rows}
            print(name, len(rows), "both modes", flush=True)
    args.output.write_text(json.dumps(report, indent=2)+"\n")


if __name__ == "__main__":
    main()
