"""Diagnostic comparison of source-built compiler JARs on common C/SPL inputs."""
import argparse
import hashlib
import json
import os
import subprocess
import tempfile
from pathlib import Path

from run import RUNTIME, compile_c, compile_spl, measure, run, workloads


def programs(suite, archive):
    if suite != "team":
        for group, source, rows in workloads(suite):
            data = [(" ".join(map(str, row)) + "\n").encode() for row in rows]
            yield group, source, None, data, group != "correctness"
        return
    items = json.loads((archive / "manifest.json").read_text())["suites"]
    for group in ("correctness", "macro"):
        for case in items[group]:
            source = archive / "suites" / group / (case["name"] + ".spl")
            yield "team_" + group, source, source.with_suffix(".c"), [
                text.encode() for text in case["inputs"]
            ], case["perf"]


def reference_program(source, twin, work, data):
    if twin is None:
        ref = compile_c(source, work)
        checked = compile_c(source, work, sanitize=True)
    else:
        ref = work / (source.stem + ".cbin")
        checked = work / (source.stem + ".checked")
        run(["clang-19", "-O0", twin, RUNTIME, "-o", ref])
        run(["clang-19", "-O0", "-fsanitize=undefined", "-fsanitize-trap=all", twin, RUNTIME, "-o", checked])
    answers = [run([ref], row).stdout for row in data]
    issues = []
    for index, (row, expected) in enumerate(zip(data, answers), 1):
        try:
            if run([checked], row).stdout != expected:
                issues.append(index)
        except RuntimeError:
            issues.append(index)
    return ref, answers, issues


def check_build(source, jar, work, data, answers):
    exe, log, digest = compile_spl(source, jar, work)
    ir = (work / (exe.name + ".ll")).read_text()
    record = {"compiler": log, "ir_sha256": digest, "errors": [],
              "vector_lines": sum("<4 x i32>" in line or "<8 x i32>" in line for line in ir.splitlines())}
    for index, (row, expected) in enumerate(zip(data, answers), 1):
        try:
            result = run([exe], row).stdout
            if result != expected:
                record["errors"].append([index, result.decode(errors="replace")[:160]])
        except (RuntimeError, subprocess.TimeoutExpired) as error:
            record["errors"].append([index, str(error)[:160]])
    return exe, record


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("jars", type=Path, nargs="+")
    parser.add_argument("--suite", nargs="+", required=True)
    parser.add_argument("--only", nargs="+", help="time or check only these program names in the suites")
    parser.add_argument("--team-dir", type=Path)
    parser.add_argument("--rounds", type=int, default=10)
    parser.add_argument("--core", type=int, default=3)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    if len({p.stem for p in args.jars}) != len(args.jars) or args.rounds < 2:
        parser.error("need unique jar names and at least two timing rounds")
    if "team" in args.suite and not args.team_dir:
        parser.error("--team-dir must contain manifest.json and suites/")
    os.sched_setaffinity(0, {args.core})
    report = {"core": args.core, "rounds": 0 if args.check else args.rounds,
              "jars": {p.stem: hashlib.sha256(p.read_bytes()).hexdigest() for p in args.jars},
              "cases": {}}
    with tempfile.TemporaryDirectory() as folder:
        work = Path(folder)
        prepared = []
        for suite in args.suite:
            for group, source, twin, data, timed in programs(suite, args.team_dir):
                name = source.stem
                if args.only and name not in args.only:
                    continue
                if name in report["cases"]:
                    raise ValueError(f"Repeated workload {name}")
                ref, answers, issues = reference_program(source, twin, work, data)
                record = {"group": group, "source_sha256": hashlib.sha256(source.read_bytes()).hexdigest(),
                          "inputs": [x.decode() for x in data], "answers": [x.decode() for x in answers],
                          "ubsan_failures": issues, "builds": {}}
                report["cases"][name] = record
                binaries = {}
                for jar in args.jars:
                    try:
                        exe, build = check_build(source, jar, work, data, answers)
                    except (RuntimeError, subprocess.TimeoutExpired) as error:
                        build = {"errors": [["build", str(error)[:500]]]}
                    record["builds"][jar.stem] = build
                    if not build["errors"]:
                        binaries[exe] = build
                    else:
                        print(name, jar.stem, build["errors"][:2], flush=True)
                print(name, "passed", len(binaries), "/", len(args.jars), "UBSan", issues, flush=True)
                # A failed build has no timing for this program. Keep other builds for diagnosis.
                if timed and binaries and not args.check:
                    prepared.append((ref, binaries, data[-1], answers[-1]))
        missing = set(args.only or []) - report["cases"].keys()
        if missing:
            parser.error(f"unknown programs in selected suites: {sorted(missing)}")
        for batch in prepared:
            measure(*batch, rounds=args.rounds)
    args.output.write_text(json.dumps(report, indent=2) + "\n")


if __name__ == "__main__":
    main()
