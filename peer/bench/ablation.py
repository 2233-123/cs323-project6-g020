#!/usr/bin/env python3
"""
Pass-level ablation runner for CS323 Project 6.

Runs bench/eval.py on the selected suite with each major optimization pass
individually disabled via environment switches, printing a comparative ROI table.
"""

import argparse
import json
import math
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
EVAL = HERE / "eval.py"

PROFILES = [
    ("full", []),
    ("no_vec", ["SPL_NO_VEC=1"]),
    ("no_unroll", ["SPL_NO_UNROLL=1"]),
    ("no_vunroll", ["SPL_NO_VUNROLL=1"]),
    ("no_div", ["SPL_NO_DIV=1"]),
    ("no_hoist", ["SPL_NO_HOIST=1"]),
    ("no_ifconv", ["SPL_NO_IFCONV=1"]),
    ("no_ivsr", ["SPL_NO_IVSR=1"]),
    ("no_localg", ["SPL_NO_LOCALG=1"]),
]


def geomean(vals):
    pos = [v for v in vals if v > 0]
    return math.exp(sum(math.log(v) for v in pos) / len(pos)) if pos else 0.0


def main():
    ap = argparse.ArgumentParser(description="Pass-level ablation study")
    ap.add_argument("--suite", choices=["macro", "shapes", "all"], default="macro")
    ap.add_argument("--rounds", type=int, default=3)
    ap.add_argument("--core", type=int, default=0)
    ap.add_argument("-k", "--filter", default="")
    args = ap.parse_args()

    results = {}
    with tempfile.TemporaryDirectory(prefix="p6-abl-") as td:
        for pname, envs in PROFILES:
            out_json = Path(td) / f"{pname}.json"
            cmd = [
                sys.executable, str(EVAL),
                "--no-build",
                "--suite", args.suite,
                "--rounds", str(args.rounds),
                "--core", str(args.core),
                "--save", str(out_json),
            ]
            if args.filter:
                cmd += ["-k", args.filter]
            for e in envs:
                cmd += ["--env", e]
            print(f"  running profile [{pname}] ...", flush=True)
            subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            if out_json.is_file():
                results[pname] = json.loads(out_json.read_text(encoding="utf-8"))

    # Collect benchmarks that pass in "full" so geomean is apples-to-apples
    full_rows = {}
    for s_rows in results.get("full", {}).get("results", {}).values():
        for r in s_rows:
            if r.get("perf"):
                full_rows[r["name"]] = r

    common_ok = [n for n, r in full_rows.items() if r["status"] == "OK"]
    full_gm = geomean([full_rows[n]["speedup_mean"] for n in common_ok])

    print(f"\n=== PASS ABLATION ({args.suite}, rounds={args.rounds}, common_ok={len(common_ok)}) ===")
    print(f"{'profile':<12} {'pass':>7} {'geomean':>9} {'vs_full':>9}  biggest changes vs full")
    for pname, _ in PROFILES:
        data = results.get(pname)
        if not data:
            continue
        rmap = {}
        for s_rows in data["results"].values():
            for r in s_rows:
                if r.get("perf"):
                    rmap[r["name"]] = r
        ok_all = sum(1 for r in rmap.values() if r["status"] == "OK")
        gm = geomean([rmap[n]["speedup_mean"] for n in common_ok if n in rmap and rmap[n]["status"] == "OK"])
        delta = (gm / full_gm - 1.0) * 100.0 if full_gm > 0 else 0.0
        diffs = []
        for n in common_ok:
            if n in rmap and rmap[n]["status"] == "OK":
                d = (rmap[n]["speedup_mean"] / full_rows[n]["speedup_mean"] - 1.0) * 100.0
                if abs(d) >= 4.0:
                    diffs.append((abs(d), f"{n}:{d:+.0f}%"))
        diffs.sort(reverse=True)
        note = ", ".join(x[1] for x in diffs[:4])
        print(f"{pname:<12} {ok_all:>3}/{len(rmap):<3} {gm:>8.3f}x {delta:>+8.1f}%  {note}")


if __name__ == "__main__":
    main()
