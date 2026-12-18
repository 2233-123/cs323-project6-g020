#!/usr/bin/env python3
"""
OJ-Parity Local Evaluation Harness for CS323 Project 6.

Faithfully mirrors the official grading protocol:
  - SPL -> Java compiler (Main --emit-ir) -> opt-19 -passes=verify -> clang-19 -O0 + runtime.c
  - Reference C -> clang-19 -O0 (+ runtime.c when sharing runtime)
  - Multi-input correctness gating (all inputs must match reference stdout & rc=0)
  - Performance measurement on the last input:
      * Single pinned CPU core via taskset
      * 1 warmup round + N interleaved rounds (alternating base->student / student->base)
      * Per-process CPU time (ru_utime + ru_stime) via os.wait4
      * Official Mean Speedup = mean(base_cpu) / mean(student_cpu)
  - Diagnostics:
      * Captures [P6-OPT] lvl=... skip=... from compiler stderr (detects silent fallback)
      * Static LLVM IR stats (ins, vec, div/rem, calls, allocas, phis, blocks)
      * Optional clang -O2 ceiling comparison (--with-o2)
      * Snapshot saving (--save) and A/B diffing (--compare)
"""

import argparse
import json
import math
import os
import re
import statistics
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
TESTFILE = ROOT / "testfile"
MANIFEST = Path(__file__).resolve().parent / "manifest.json"
RUNTIME = TESTFILE / "runtime" / "runtime.c"


def find_antlr() -> str:
    candidates = [
        os.environ.get("ANTLR_JAR", ""),
        "/usr/local/share/antlr/antlr.jar",
    ]
    for c in candidates:
        if c and Path(c).is_file():
            return c
    raise SystemExit("ERROR: ANTLR_JAR not found. Set ANTLR_JAR or install /usr/local/share/antlr/antlr.jar")


def build_compiler(antlr_jar: str) -> Path:
    print("[BUILD] Running make build in testfile/ ...", flush=True)
    p = subprocess.run(
        ["make", "build", f"ANTLR_JAR={antlr_jar}"],
        cwd=str(TESTFILE),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if p.returncode != 0:
        sys.stderr.write(p.stdout)
        sys.stderr.write(p.stderr)
        raise SystemExit(f"[BUILD] FAILED with exit code {p.returncode}")
    jar = TESTFILE / "target" / "project.jar"
    if not jar.is_file():
        raise SystemExit("[BUILD] target/project.jar missing after build")
    print(f"[BUILD] OK: {jar} ({jar.stat().st_size} bytes)", flush=True)
    return jar


def run_pinned_cpu(exe: Path, stdin_bytes: bytes, core: int | None, timeout: float = 30.0) -> tuple[int, bytes, float]:
    """Run executable pinned to `core`, returning (returncode, stdout, cpu_seconds via wait4)."""
    argv = [str(exe)]
    if core is not None:
        argv = ["taskset", "-c", str(core)] + argv

    r_in, w_in = os.pipe()
    r_out, w_out = os.pipe()
    r_err, w_err = os.pipe()

    pid = os.fork()
    if pid == 0:
        try:
            os.dup2(r_in, 0)
            os.dup2(w_out, 1)
            os.dup2(w_err, 2)
            for fd in (r_in, w_in, r_out, w_out, r_err, w_err):
                os.close(fd)
            os.execvp(argv[0], argv)
        except Exception:
            os._exit(127)

    os.close(r_in)
    os.close(w_out)
    os.close(w_err)

    # Write stdin in a small loop (inputs here are tiny < 64KB)
    try:
        view = memoryview(stdin_bytes)
        while view:
            n = os.write(w_in, view)
            view = view[n:]
    finally:
        os.close(w_in)

    # Read stdout & stderr with timeout polling
    import select
    out_chunks = []
    err_chunks = []
    open_fds = {r_out: out_chunks, r_err: err_chunks}
    deadline = time.monotonic() + timeout
    timed_out = False

    while open_fds:
        rem = deadline - time.monotonic()
        if rem <= 0:
            timed_out = True
            break
        ready, _, _ = select.select(list(open_fds.keys()), [], [], min(rem, 0.2))
        for fd in ready:
            data = os.read(fd, 65536)
            if not data:
                os.close(fd)
                del open_fds[fd]
            else:
                open_fds[fd].append(data)

    if timed_out:
        for fd in list(open_fds.keys()):
            os.close(fd)
        try:
            os.kill(pid, 9)
        except OSError:
            pass
        os.wait4(pid, 0)
        return (-9, b"", timeout)

    _, status, rusage = os.wait4(pid, 0)
    cpu_sec = rusage.ru_utime + rusage.ru_stime
    rc = os.WEXITSTATUS(status) if os.WIFEXITED(status) else -os.WTERMSIG(status)
    return (rc, b"".join(out_chunks), cpu_sec)


def analyze_ir(ll_text: str) -> dict:
    lines = ll_text.splitlines()
    ins = 0
    vec = 0
    divrem = 0
    calls = 0
    allocas = 0
    phis = 0
    blocks = 0
    for ln in lines:
        s = ln.strip()
        if not s or s.startswith(";") or s.startswith("define ") or s.startswith("declare ") or s in ("{", "}"):
            continue
        if s.endswith(":") and not s.startswith("%"):
            blocks += 1
            continue
        if ln.startswith("  "):
            ins += 1
            if re.search(r"<\d+ x ", s):
                vec += 1
            if re.search(r"\b(sdiv|srem|udiv|urem)\b", s):
                divrem += 1
            if re.search(r"\bcall\b", s):
                calls += 1
            if re.search(r"\balloca\b", s):
                allocas += 1
            if re.search(r"\bphi\b", s):
                phis += 1
    return {
        "ins": ins,
        "vec": vec,
        "divrem": divrem,
        "calls": calls,
        "allocas": allocas,
        "phis": phis,
        "blocks": blocks,
    }


def oj_basic_pts(speedup: float) -> int:
    if speedup <= 1.0:
        return 0
    if speedup <= 1.1:
        return 2
    return 4


def evaluate_case(
    case: dict,
    jar: Path,
    antlr_jar: str,
    rounds: int,
    core: int | None,
    with_o2: bool,
    extra_env: dict[str, str],
    work: Path,
) -> dict:
    name = case["name"]
    spl_path = ROOT / case["spl"]
    c_path = ROOT / case["c"]
    link_rt = case.get("link_runtime_c", False)

    res = {
        "name": name,
        "category": case.get("category", ""),
        "perf": case.get("perf", True),
        "status": "OK",
        "opt_diag": "",
        "error": "",
        "ir_stats": {},
        "inputs_passed": 0,
        "inputs_total": len(case["inputs"]),
    }

    ll_path = work / f"{name}.ll"
    stu_exe = work / f"{name}.stu"
    base_exe = work / f"{name}.base"
    o2_exe = work / f"{name}.o2"

    # 1. Emit IR from student compiler
    env = dict(os.environ)
    env.update(extra_env)
    t0 = time.perf_counter()
    p_emit = subprocess.run(
        ["java", "-Xmx128m", "-cp", f"{jar}:{antlr_jar}", "Main", "--emit-ir", str(spl_path)],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        env=env,
        timeout=30,
    )
    res["compile_ms"] = round((time.perf_counter() - t0) * 1000.0, 1)
    stderr_txt = p_emit.stderr.decode(errors="replace").strip()
    for ln in stderr_txt.splitlines():
        if "[P6-OPT]" in ln:
            res["opt_diag"] = ln.strip()
    if p_emit.returncode != 0 or not p_emit.stdout:
        res["status"] = "CE-JAVA"
        res["error"] = stderr_txt[-300:]
        return res

    ll_bytes = p_emit.stdout
    ll_path.write_bytes(ll_bytes)
    res["ir_stats"] = analyze_ir(ll_bytes.decode(errors="replace"))

    # 2. LLVM opt-19 verifier
    p_ver = subprocess.run(
        [os.environ.get("P6_OPT", "opt-19"), "-passes=verify", "-disable-output", str(ll_path)],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=15,
    )
    if p_ver.returncode != 0:
        res["status"] = "CE-VERIFY"
        res["error"] = p_ver.stderr.decode(errors="replace")[:300]
        return res

    # 3. Compile student IR with clang-19 -O0 + runtime.c
    cc = os.environ.get("P6_CLANG", "clang-19")
    p_cc = subprocess.run(
        [cc, "-O0", str(ll_path), str(RUNTIME), "-o", str(stu_exe)],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=20,
    )
    if p_cc.returncode != 0:
        res["status"] = "CE-CLANG"
        res["error"] = p_cc.stderr.decode(errors="replace")[:300]
        return res

    # 4. Compile baseline C with clang-19 -O0
    c_cmd = [cc, "-O0", str(c_path)]
    if link_rt:
        c_cmd.append(str(RUNTIME))
    c_cmd += ["-o", str(base_exe)]
    p_base = subprocess.run(c_cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=20)
    if p_base.returncode != 0:
        res["status"] = "BASE-FAIL"
        res["error"] = p_base.stderr.decode(errors="replace")[:300]
        return res

    if with_o2 and res["perf"]:
        o2_cmd = [cc, "-O2", str(c_path)]
        if link_rt:
            o2_cmd.append(str(RUNTIME))
        o2_cmd += ["-o", str(o2_exe)]
        subprocess.run(o2_cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True, timeout=20)

    # 5. Correctness on ALL inputs
    for idx, inp in enumerate(case["inputs"]):
        inp_bytes = inp.encode("utf-8")
        rc_b, out_b, _ = run_pinned_cpu(base_exe, inp_bytes, core)
        rc_s, out_s, _ = run_pinned_cpu(stu_exe, inp_bytes, core)
        if rc_b != 0:
            res["status"] = "BASE-RE"
            res["error"] = f"input#{idx+1} baseline rc={rc_b}"
            return res
        if rc_s != 0:
            res["status"] = "RE"
            res["error"] = f"input#{idx+1} student rc={rc_s}"
            return res
        if out_s != out_b:
            res["status"] = "WA"
            res["error"] = (
                f"input#{idx+1}: expected {out_b.decode(errors='replace').strip()!r}, "
                f"got {out_s.decode(errors='replace').strip()!r}"
            )
            return res
        res["inputs_passed"] += 1

    if not res["perf"]:
        return res

    # 6. Performance on LAST input (1 warmup + N alternating rounds, OJ protocol)
    perf_in = case["inputs"][-1].encode("utf-8")
    # Warmup
    run_pinned_cpu(base_exe, perf_in, core)
    run_pinned_cpu(stu_exe, perf_in, core)

    base_times = []
    stu_times = []
    for r in range(rounds):
        if r % 2 == 0:
            _, _, tb = run_pinned_cpu(base_exe, perf_in, core)
            _, _, ts = run_pinned_cpu(stu_exe, perf_in, core)
        else:
            _, _, ts = run_pinned_cpu(stu_exe, perf_in, core)
            _, _, tb = run_pinned_cpu(base_exe, perf_in, core)
        base_times.append(tb)
        stu_times.append(ts)

    mean_b = statistics.mean(base_times)
    mean_s = statistics.mean(stu_times)
    med_b = statistics.median(base_times)
    med_s = statistics.median(stu_times)
    cv_b = (statistics.stdev(base_times) / mean_b * 100.0) if rounds > 1 and mean_b > 0 else 0.0
    cv_s = (statistics.stdev(stu_times) / mean_s * 100.0) if rounds > 1 and mean_s > 0 else 0.0

    speedup_mean = mean_b / mean_s if mean_s > 0 else float("inf")
    speedup_med = med_b / med_s if med_s > 0 else float("inf")

    res.update({
        "base_mean_ms": round(mean_b * 1000.0, 2),
        "stu_mean_ms": round(mean_s * 1000.0, 2),
        "speedup_mean": round(speedup_mean, 4),
        "speedup_med": round(speedup_med, 4),
        "cv_base_pct": round(cv_b, 2),
        "cv_stu_pct": round(cv_s, 2),
        "oj_basic": oj_basic_pts(speedup_mean),
    })

    if with_o2:
        run_pinned_cpu(o2_exe, perf_in, core)
        o2_times = [run_pinned_cpu(o2_exe, perf_in, core)[2] for _ in range(max(3, rounds // 2))]
        mean_o2 = statistics.mean(o2_times)
        res["o2_mean_ms"] = round(mean_o2 * 1000.0, 2)
        res["o2_speedup"] = round(mean_b / mean_o2, 4) if mean_o2 > 0 else 0.0

    return res


def geomean(vals: list[float]) -> float:
    pos = [v for v in vals if v > 0]
    if not pos:
        return 0.0
    return math.exp(sum(math.log(v) for v in pos) / len(pos))


def main():
    ap = argparse.ArgumentParser(description="CS323 P6 OJ-Parity Evaluation Harness")
    ap.add_argument("--suite", choices=["correctness", "macro", "shapes", "all"], default="all")
    ap.add_argument("-k", "--filter", default="", help="Substring filter on benchmark name")
    ap.add_argument("--rounds", type=int, default=10, help="Alternating measurement rounds (OJ=10)")
    ap.add_argument("--core", type=int, default=0, help="CPU core for taskset (-1 to disable)")
    ap.add_argument("--no-build", action="store_true", help="Use existing target/project.jar")
    ap.add_argument("--jar", default="", help="Explicit path to project.jar")
    ap.add_argument("--with-o2", action="store_true", help="Also measure clang -O2 ceiling")
    ap.add_argument("--save", default="", help="Save full JSON results to file")
    ap.add_argument("--compare", default="", help="Compare against a saved baseline JSON")
    ap.add_argument("--env", action="append", default=[], help="Extra env vars KEY=VAL for compiler")
    args = ap.parse_args()

    antlr_jar = find_antlr()
    if args.jar:
        jar = Path(args.jar).resolve()
    elif args.no_build:
        jar = TESTFILE / "target" / "project.jar"
        if not jar.is_file():
            jar = TESTFILE / "project.jar"
    else:
        jar = build_compiler(antlr_jar)

    extra_env = {}
    for item in args.env:
        if "=" in item:
            k, v = item.split("=", 1)
            extra_env[k] = v

    manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
    selected_suites = ["correctness", "macro", "shapes"] if args.suite == "all" else [args.suite]

    baseline_map = {}
    if args.compare:
        bdata = json.loads(Path(args.compare).read_text(encoding="utf-8"))
        for s_res in bdata.get("results", {}).values():
            for row in s_res:
                baseline_map[row["name"]] = row

    core = None if args.core < 0 else args.core
    all_results = {}
    total_failures = 0

    with tempfile.TemporaryDirectory(prefix="p6-eval-") as td:
        work = Path(td)
        for sname in selected_suites:
            cases = [c for c in manifest["suites"][sname] if args.filter in c["name"]]
            if not cases:
                continue
            print(f"\n================ SUITE: {sname.upper()} (rounds={args.rounds}, core={core}) ================", flush=True)
            rows = []
            for c in cases:
                r = evaluate_case(c, jar, antlr_jar, args.rounds, core, args.with_o2, extra_env, work)
                rows.append(r)
                if r["status"] != "OK":
                    total_failures += 1
                    print(f"  [FAIL] {r['name']:<26} {r['status']:<10} {r['error']}", flush=True)
                    continue
                if not r["perf"]:
                    print(
                        f"  [PASS] {r['name']:<26} inputs={r['inputs_passed']}/{r['inputs_total']}  "
                        f"{r['opt_diag']}",
                        flush=True,
                    )
                else:
                    st = r["ir_stats"]
                    noise = "!" if max(r["cv_base_pct"], r["cv_stu_pct"]) > 3.5 else " "
                    o2_col = f"  O2={r['o2_speedup']:5.2f}x" if args.with_o2 else ""
                    delta_col = ""
                    if r["name"] in baseline_map and baseline_map[r["name"]].get("speedup_mean"):
                        old_s = baseline_map[r["name"]]["speedup_mean"]
                        pct = (r["speedup_mean"] / old_s - 1.0) * 100.0
                        delta_col = f"  Δ={pct:+6.1f}%"
                    lvl_tag = r["opt_diag"].replace("[P6-OPT] ", "")
                    print(
                        f"  [PASS] {r['name']:<22} {r['category']:<20} "
                        f"S={r['speedup_mean']:6.3f}x{noise}(med {r['speedup_med']:5.2f}x) "
                        f"{r['base_mean_ms']:6.1f}->{r['stu_mean_ms']:6.1f}ms "
                        f"cv={r['cv_stu_pct']:4.1f}% "
                        f"pts={r['oj_basic']}/4"
                        f"{o2_col}{delta_col} "
                        f"[vec={st['vec']:3d} div={st['divrem']:2d} call={st['calls']:2d} ins={st['ins']:4d} {lvl_tag}]",
                        flush=True,
                    )
            all_results[sname] = rows

            # Suite summary
            perf_rows = [r for r in rows if r["status"] == "OK" and r["perf"]]
            if perf_rows:
                sp = [r["speedup_mean"] for r in perf_rows]
                pts = sum(r["oj_basic"] for r in perf_rows)
                max_pts = 4 * len(perf_rows)
                fallback_cnt = sum(1 for r in perf_rows if "lvl=2 " not in (r["opt_diag"] + " ") or "safe" in r["opt_diag"])
                print(
                    f"  --- {sname.upper()} SUMMARY: "
                    f"pass={len(perf_rows)}/{len(cases)}  "
                    f"Geomean={geomean(sp):.3f}x  Mean={statistics.mean(sp):.3f}x  "
                    f"Min={min(sp):.3f}x  Max={max(sp):.3f}x  "
                    f"OJ-Basic={pts}/{max_pts}  Fallbacks={fallback_cnt}",
                    flush=True,
                )
            elif rows:
                ok_cnt = sum(1 for r in rows if r["status"] == "OK")
                print(f"  --- {sname.upper()} SUMMARY: pass={ok_cnt}/{len(rows)}", flush=True)

    payload = {
        "timestamp": time.strftime("%Y-%m-%d %H:%M:%S"),
        "rounds": args.rounds,
        "core": core,
        "extra_env": extra_env,
        "total_failures": total_failures,
        "results": all_results,
    }
    if args.save:
        Path(args.save).parent.mkdir(parents=True, exist_ok=True)
        Path(args.save).write_text(json.dumps(payload, indent=2), encoding="utf-8")
        print(f"\n[SAVED] {args.save}")

    sys.exit(1 if total_failures else 0)


if __name__ == "__main__":
    main()
