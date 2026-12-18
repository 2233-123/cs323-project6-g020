#!/usr/bin/env python3
"""Regression check: current jar vs a reference jar (and vs C twin where one exists).

Every program is compiled to IR by both jars, run on the same stdin, and the
stdout must match. A mismatch means an optimisation changed program behaviour.
"""
import os, subprocess, sys, tempfile

ANTLR = os.environ.get("ANTLR", "/usr/local/share/antlr/antlr.jar")
NEW = os.environ.get("NEW", os.path.join(os.path.dirname(os.path.abspath(__file__)), "../target/project.jar"))
BASE = os.environ.get("BASE", "/tmp/base.jar")
RUNTIME = os.environ.get("RUNTIME", os.path.join(os.path.dirname(os.path.abspath(__file__)), "../runtime/runtime.c"))
CC = os.environ.get("P6_CC", "clang-19")
CBENCH = os.environ.get("CBENCH", "./cbench")
TIMEOUT = int(os.environ.get("TIMEOUT", "30"))


def emit(jar, spl, ll):
    with open(ll, "wb") as fh:
        p = subprocess.run(["java", "-Xmx512m", "-cp", f"{jar}:{ANTLR}", "Main", "--emit-ir", spl],
                           stdout=fh, stderr=subprocess.PIPE, timeout=300)
    return p.returncode, p.stderr.decode(errors="ignore")


def build_and_run(jar, spl, data, work):
    tag = os.path.basename(spl)[:-4] + "." + str(abs(hash(jar)) % 10000)
    ll = os.path.join(work, tag + ".ll")
    rc, err = emit(jar, spl, ll)
    if rc != 0:
        return ("compile-fail", err.strip()[-300:], None)
    v = subprocess.run(["opt-19", "-passes=verify", "-disable-output", ll], capture_output=True)
    if v.returncode:
        return ("ir-invalid", v.stderr.decode()[:300], None)
    exe = os.path.join(work, tag + ".exe")
    c = subprocess.run([CC, "-O0", ll, RUNTIME, "-o", exe], capture_output=True)
    if c.returncode:
        return ("clang-fail", c.stderr.decode()[:300], None)
    try:
        p = subprocess.run([exe], input=data, capture_output=True, timeout=TIMEOUT)
    except subprocess.TimeoutExpired:
        return ("timeout", "", None)
    return ("ok", p.returncode, p.stdout)


def c_twin(spl):
    base = os.path.basename(spl)
    num = base[1:3]
    p = os.path.join(CBENCH, "c" + num + ".c")
    return p if os.path.exists(p) else None


dirs = sys.argv[1:] or ["./tests"]
progs = []
for d in dirs:
    for n in sorted(os.listdir(d)):
        if n.endswith(".spl"):
            progs.append(os.path.join(d, n))

bad = 0
with tempfile.TemporaryDirectory() as work:
    for spl in progs:
        inp = spl[:-4] + ".in"
        data = open(inp, "rb").read() if os.path.exists(inp) else b""
        st_new, rc_new, out_new = build_and_run(NEW, spl, data, work)
        st_base, rc_base, out_base = build_and_run(BASE, spl, data, work)
        note = []
        flag = ""
        if st_new != "ok":
            flag = "NEW-" + st_new.upper()
            note.append(str(rc_new))
        elif st_base == "ok" and (out_new != out_base or rc_new != rc_base):
            flag = "MISMATCH-vs-base"
        twin = c_twin(spl)
        if twin and st_new == "ok":
            exe = os.path.join(work, os.path.basename(twin)[:-2] + ".c.exe")
            subprocess.run([CC, "-O0", twin, "-o", exe], capture_output=True, check=True)
            try:
                po = subprocess.run([exe], input=data, capture_output=True, timeout=TIMEOUT)
                if po.stdout != out_new:
                    flag = (flag + "+" if flag else "") + "DIFF-vs-C"
            except subprocess.TimeoutExpired:
                note.append("c-timeout")
        if flag:
            bad += 1
            print(f"{os.path.basename(spl):<22} {flag:<24} {' '.join(note)}")
print(f"\n{len(progs)} programs, {bad} problem(s)")