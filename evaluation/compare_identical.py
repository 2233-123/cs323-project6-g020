"""Compare source-built compilers in isolation. Reuse timings only for byte-identical IR."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import redirect_stdout
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
from compare import programs, reference_program, check_build
from run import measure, run

def digest(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()

def prepare(item, directory, jars, keep_going=False, time_valid=False):
    group, src, twin, inputs, timed = item
    name = src.stem
    work = directory / name
    work.mkdir()
    c, expected, issues = reference_program(src, twin, work, inputs)
    rec = dict(group=group, source_sha256=digest(src),
               inputs=[d.decode() for d in inputs], answers=[a.decode() for a in expected],
               ubsan_failures=issues, builds={}, shared={})
    exe_map, seen = {}, {}
    for jar in jars:
        try:
            exe, b = check_build(src, jar, work, inputs, expected)
        except (RuntimeError, subprocess.TimeoutExpired) as e:
            if not keep_going:
                raise
            b = {'errors': [['compile', str(e)[:500]]]}
        rec['builds'][jar.stem] = b
        if b['errors']:
            if keep_going:
                print("failure", name, jar.stem, b['errors'][:2], flush=True)
                continue
            raise ValueError((name, jar.stem, b['errors'][:2]))
        h = b['ir_sha256']
        if h in seen:
            rec['shared'][jar.stem] = seen[h]
        else:
            seen[h] = jar.stem
            exe_map[exe] = b
    print("verified", name, len(inputs), len(seen), issues, flush=True)
    complete = all(not b['errors'] for b in rec['builds'].values())
    batch = (c,exe_map,inputs[-1],expected[-1]) if timed and not issues and exe_map and (complete or time_valid) else None
    return name,rec,batch

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("output", type=Path)
    ap.add_argument("jars", nargs="+", type=Path)
    ap.add_argument("--suite", nargs="+", default=["all","general40","patterns","variants","team"])
    ap.add_argument("--only", nargs="+")
    ap.add_argument("--team-dir", type=Path, default=Path("peer/bench"))
    ap.add_argument("--rounds", type=int, default=10)
    ap.add_argument("--core", type=int, default=3)
    ap.add_argument("--jobs", type=int, default=3)
    ap.add_argument("--keep-going",action="store_true",help="record failures and skip incomplete comparisons")
    ap.add_argument("--time-valid",action="store_true",help="time passing compilers even if a different compiler failed")
    ap.add_argument("--check",action="store_true",help="verify all inputs without timing")
    ap.add_argument("--wait-for",type=Path,help="wait until another timing job writes this file before measuring")
    args = ap.parse_args()
    if args.output.exists() or args.rounds < 2 or len(set(p.stem for p in args.jars)) != len(args.jars):
        ap.error("need a new output path, >=2 rounds and unique compiler names")
    selected = [p for s in args.suite for p in programs(s,args.team_dir)
                if not args.only or p[1].stem in args.only]
    if args.only and set(args.only)!={p[1].stem for p in selected}:
        ap.error("some names are missing")
    report = dict(core=args.core, rounds=0 if args.check else args.rounds, clang=run(["clang-19","--version"]).stdout.decode().splitlines()[0],
                  jars={j.stem:digest(j) for j in args.jars}, cases={})
    with tempfile.TemporaryDirectory() as folder:
        with ThreadPoolExecutor(args.jobs) as pool:
            tasks = list(pool.map(lambda item:prepare(item, Path(folder), args.jars, args.keep_going, args.time_valid), selected))
        if args.wait_for:
            for _ in range(600):
                if args.wait_for.is_file() and args.wait_for.stat().st_size:
                    break
                time.sleep(1)
            else:
                raise TimeoutError(args.wait_for)
        os.sched_setaffinity(0, {args.core})
        for n,r,batch in tasks:
            if batch and not args.check:
                with redirect_stdout(io.StringIO()):
                    measure(*batch, rounds=args.rounds)
                for k,v in r['shared'].items():
                    for key in ("speedup","cpu_us_c_spl","cv_percent_c_spl"):
                        r['builds'][k][key] = r['builds'][v][key]
                print("timed",n,*[round(b['speedup'],4) if 'speedup' in b else 'FAIL' for b in r['builds'].values()],flush=True)
            report['cases'][n] = r
    args.output.write_text(json.dumps(report,indent=2)+"\n")

if __name__ == "__main__":
    main()
