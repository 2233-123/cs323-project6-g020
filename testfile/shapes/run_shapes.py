#!/usr/bin/env python3
"""Shape probe: SPL(our IR, clang -O0) vs equivalent C(clang -O0), per loop shape."""
import os, re, resource, statistics, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
JAR = os.environ.get("JAR", os.path.join(ROOT, "target/project.jar"))
ANTLR = os.environ.get("ANTLR", "/usr/local/share/antlr/antlr.jar")
CC = os.environ.get("P6_CC", "clang-19")
OPT = os.environ.get("P6_OPT", "opt-19")
RUNTIME = os.path.join(ROOT, "runtime/runtime.c")
ROUNDS = int(os.environ.get("ROUNDS", "5"))
LOG = os.environ.get("SPL_LOG", "")
DATA = open(os.path.join(HERE, "n.in"), "rb").read()


def sh(cmd):
    p = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if p.returncode:
        raise SystemExit(f"{cmd[-3:]} failed rc={p.returncode}\n{p.stderr.decode()[:1500]}")
    return p.stdout


def cpu():
    r = resource.getrusage(resource.RUSAGE_CHILDREN)
    return r.ru_utime + r.ru_stime


def run(exe, path):
    best = []
    for i in range(ROUNDS + 1):
        c = cpu()
        p = subprocess.run([exe], input=DATA, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=600)
        t = cpu() - c
        if p.returncode:
            raise SystemExit(f"{exe} rc={p.returncode}")
        if i:
            best.append(t)
    return statistics.median(best), p.stdout


def vec_stats(ll):
    txt = open(ll, encoding="utf-8", errors="ignore").read()
    return (txt.count("<4 x i32>"), len(txt.splitlines()), txt.count("phi ptr"))


FILTER = [s for s in os.environ.get("SHAPES", "").split(",") if s]

rows = []
for name in sorted(os.listdir(HERE)):
    if not name.endswith(".spl"):
        continue
    if FILTER and name[:-4] not in FILTER:
        continue
    base = os.path.join(HERE, name[:-4])
    tag = name[:-4]
    ll = base + ".ll"
    env = dict(os.environ, SPL_LOG=LOG) if LOG else None
    ir = subprocess.run(["java", "-Xmx512m", "-cp", f"{JAR}:{ANTLR}", "Main", "--emit-ir", base + ".spl"],
                        stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env)
    if ir.returncode:
        rows.append((tag, "COMPILE-FAIL", ir.stderr.decode()[:200], "", ""))
        continue
    open(ll, "wb").write(ir.stdout)
    sh([OPT, "-passes=verify", "-disable-output", ll])
    sh([CC, "-O0", ll, RUNTIME, "-o", base + ".spl.exe"])
    sh([CC, "-O0", base + ".c", "-o", base + ".c.exe"])
    ts, outs = run(base + ".spl.exe", base)
    tc, outc = run(base + ".c.exe", base)
    nvec, nlines, nptrphi = vec_stats(ll)
    ok = outs == outc
    rows.append((tag, f"{tc/ts:.3f}", f"{ts*1000:.0f}ms/{tc*1000:.0f}ms",
                 f"vec={nvec} phiptr={nptrphi} lines={nlines}",
                 "same" if ok else f"DIFF spl={outs[:20]} c={outc[:20]}"))

w = max(len(r[0]) for r in rows) + 2
print(f"{'shape':<{w}}{'ratio':>8}   {'t_spl/t_c':<14} {'IR':<32} output")
for r in rows:
    print(f"{r[0]:<{w}}{r[1]:>8}   {r[2]:<14} {r[3]:<32} {r[4]}")