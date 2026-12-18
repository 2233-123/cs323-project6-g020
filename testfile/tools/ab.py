#!/usr/bin/env python3
"""Interleaved A/B timing: base jar vs current jar, same inputs, same machine.

Timings taken in different sessions are not comparable (the box gets recycled,
warm-up and frequency state differ), so every comparison here alternates the two
binaries round by round and reports the median ratio.

  python3 tools/ab.py m0_control m1_clamp ...     # names under shapes/
  python3 tools/ab.py --glob 'shapes/*.spl'
"""
import glob
import os
import statistics
import subprocess
import sys
import tempfile
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA = "java"
ANTLR = "/usr/local/share/antlr/antlr.jar"
BASE = "/tmp/base.jar"
CUR = os.path.join(ROOT, "target/project.jar")
RUNTIME = os.path.join(ROOT, "runtime/runtime.c")
ROUNDS = int(os.environ.get("ROUNDS", "9"))


def emit(jar, spl, out_ll):
    with open(out_ll, "w") as f:
        p = subprocess.run([JAVA, "-Xmx512m", "-cp", jar + ":" + ANTLR, "Main",
                            "--emit-ir", spl], stdout=f, stderr=subprocess.DEVNULL)
    return p.returncode == 0 and os.path.getsize(out_ll) > 0


def build(ll, exe):
    r = subprocess.run(["clang-19", "-O0", ll, RUNTIME, "-o", exe],
                       capture_output=True, text=True)
    return r.returncode == 0


def run(exe, inp, timeout=120):
    with open(inp, "rb") as f:
        t = time.perf_counter()
        p = subprocess.run([exe], stdin=f, stdout=subprocess.PIPE,
                           stderr=subprocess.DEVNULL, timeout=timeout)
    return (time.perf_counter() - t) * 1e3, p.stdout.strip()


def main(argv):
    names = [a for a in argv if not a.startswith("--")]
    if "--glob" in argv:
        names = [os.path.splitext(os.path.basename(p))[0]
                 for p in sorted(glob.glob(os.path.join(ROOT, "shapes/*.spl")))]
    use_c = "--vs-c" in argv
    tmp = tempfile.mkdtemp(prefix="ab")
    if use_c:
        print("%-14s %10s %10s %8s  %s" % ("program", "C -O0 ms", "ours ms", "ours/C", "output"))
    else:
        print("%-14s %10s %10s %8s  %s" % ("program", "base ms", "new ms", "new/base", "output"))
    rows = []
    for name in names:
        spl = os.path.join(ROOT, "shapes", name + ".spl")
        if not os.path.exists(spl):
            print("%-14s (missing)" % name)
            continue
        inp = os.path.join(ROOT, "shapes", "n.in")
        if not os.path.exists(inp):
            inp = os.path.join(ROOT, "shapes", name + ".in")
        exes = {}
        ok = True
        sources = [("c", CUR)]
        if use_c:
            csrc = spl[:-4] + ".c"
            if not os.path.exists(csrc):
                print("%-14s (no C reference)" % name)
                continue
            exe = os.path.join(tmp, name + ".cref.exe")
            if subprocess.run(["clang-19", "-O0", csrc, "-o", exe],
                              capture_output=True).returncode != 0:
                print("%-14s (C build failed)" % name)
                continue
            exes["b"] = exe
            sources = [("c", CUR)]
        else:
            sources = [("b", BASE), ("c", CUR)]
        for tag, jar in sources:
            ll = os.path.join(tmp, "%s.%s.ll" % (name, tag))
            exes[tag] = os.path.join(tmp, "%s.%s.exe" % (name, tag))
            if not emit(jar, spl, ll) or not build(ll, exes[tag]):
                ok = False
        if not ok:
            print("%-14s (build failed)" % name)
            continue
        tb, tc, outb, outc = [], [], None, None
        for _ in range(ROUNDS):
            for tag, acc in (("b", tb), ("c", tc)):
                ms, out = run(exes[tag], inp)
                acc.append(ms)
                if tag == "b":
                    outb = out
                else:
                    outc = out
        mb, mc = statistics.median(tb), statistics.median(tc)
        flag = "" if outb == outc else "  OUTPUT DIFFERS"
        print("%-14s %10.1f %10.1f %8.3f  %s%s"
              % (name, mb, mc, mb / mc, outc.decode(errors="replace")[:24], flag))
        rows.append((name, mb / mc))
    if rows:
        print("\nmean new/base speedup: %.3f over %d programs"
              % (statistics.mean(r[1] for r in rows), len(rows)))


if __name__ == "__main__":
    main(sys.argv[1:])