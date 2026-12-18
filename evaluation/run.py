"""Check SPL workloads against Clang C on Linux before measuring native CPU time."""
import argparse
import hashlib
import json
import os
import re
import resource
import statistics
import subprocess
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
SRC = HERE.parent / "testfile"
RUNTIME = SRC / "runtime/runtime.c"
COUNTS = {"original": 5, "challenge": 5, "macro": 15, "correctness": 10, "micro": 10,
          "holdout": 5, "stress": 10, "pressure": 5, "transfer": 5,
          "frontier": 6, "irregular": 6, "contention": 10, "reserve": 8, "patterns": 2,
          "general40": 5, "variants": 25, "transfer40": 10, "fresh40": 5, "flowtests": 8, "b04": 10,
          "relaytests": 6}
DEVELOPMENT = ("correctness", "original", "challenge", "macro", "micro",
               "stress", "pressure", "frontier", "irregular", "contention")


def workloads(suite):
    groups = {"dev": DEVELOPMENT, "all": (*DEVELOPMENT, "holdout", "transfer", "reserve"),
              "hard": ("frontier", "irregular", "contention"),
              "previous": ("original", "challenge", "macro", "holdout", "transfer", "stress", "pressure"),
              "algorithms": ("original", "challenge", "macro")}.get(suite, (suite,))
    seen = set()
    for group in groups:
        folder = HERE if group == "original" else HERE / group
        inputs = json.loads((folder / "inputs.json").read_text())
        if len(inputs) != COUNTS[group]:
            raise ValueError(f"Unexpected program count in {group}")
        for name, rows in inputs.items():
            source = folder / (name + ".spl")
            if group == "micro" and not source.is_file():
                source = SRC / "shapes" / source.name
            if name in seen or len(rows) != 10 or len(set(map(tuple, rows))) != 10:
                raise ValueError(f"Invalid workload or duplicate inputs: {name}")
            seen.add(name)
            yield group, source, rows


def run(args, data=b""):
    result = subprocess.run(args, input=data, capture_output=True, timeout=60)
    if result.returncode:
        raise RuntimeError(f"{args} exited {result.returncode}: {result.stderr.decode(errors='replace')}")
    return result


def compile_c(source, work, sanitize=False):
    # SPL ^ is power, whereas C ^ is XOR. Those two workloads supply C twins.
    header = b"int read(void); int write(int); int __spl_pow(int, int);\n"
    body = source.read_bytes()
    if b"^" in body:
        body = source.with_suffix(".c").read_bytes()
    exe = work / (source.stem + (".checked" if sanitize else ".cbin"))
    flags = ["-fsanitize=undefined", "-fsanitize-trap=all"] if sanitize else []
    run(["clang-19", "-O0", *flags, "-x", "c", "-", RUNTIME, "-o", exe],
        header + body)
    return exe


def compile_spl(source, jar, work):
    exe = work / f"{source.stem}.{jar.stem}"
    ir = work / (exe.name + ".ll")
    result = run(["java", "-Xmx128m", "-cp", f"{jar}:{os.environ['ANTLR_JAR']}",
                  "Main", "--emit-ir", source])
    ir.write_bytes(result.stdout)
    run(["opt-19", "-passes=verify", "-disable-output", ir])
    run(["clang-19", "-O0", ir, RUNTIME, "-o", exe])
    return exe, result.stderr.decode().strip(), hashlib.sha256(result.stdout).hexdigest()


def check(exe, data, expected):
    actual = run([exe], data).stdout
    if actual != expected:
        raise ValueError(f"{exe.name} input {data!r}: expected {expected!r}, got {actual!r}")


def cpu_us():
    usage = resource.getrusage(resource.RUSAGE_CHILDREN)
    return round((usage.ru_utime + usage.ru_stime) * 1_000_000)


def edge_checks(work, jar):
    source = HERE / "edges.spl"
    reference = compile_c(source, work, sanitize=True)
    exe, log, digest = compile_spl(source, jar, work)
    values = [-2147483648, -1073741825, -1025, -1024, -9, -8, -1, 0,
              1, 7, 8, 1023, 1024, 1025, 1073741824, 2147483647]
    checks = 0
    for x in values:
        for n, flag in [(0, -1), (1, 1), (2, 1), (3, 0), (12, 0)]:
            data = f"{x} {n} {flag}\n".encode()
            check(exe, data, run([reference], data).stdout)
            checks += 1
    print(f"{exe.name} {checks}/{checks} {log}", flush=True)
    source = HERE / "global_record.spl"
    reference = compile_c(source, work, sanitize=True)
    exe, global_log, global_digest = compile_spl(source, jar, work)
    counts = (0, 1, 2, 3, 4, 7, 11, 16, 17, 65)
    for n in counts:
        data = f"{n}\n".encode()
        check(exe, data, run([reference], data).stdout)
    print(f"{exe.name} {len(counts)}/{len(counts)} {global_log}", flush=True)
    return {"passed": checks, "compiler": log, "ir_sha256": digest,
            "global_record": {"passed": len(counts), "compiler": global_log, "ir_sha256": global_digest}}


def measure(reference, builds, data, expected, rounds=10):
    # Reverse the entire order each round. Both versions share the same C measurement.
    executables = [reference, *builds]
    samples = {binary: [] for binary in executables}
    for binary in executables:
        check(binary, data, expected)
    for index in range(rounds):
        order = executables if index % 2 == 0 else reversed(executables)
        for binary in order:
            start = cpu_us()
            check(binary, data, expected)
            samples[binary].append(cpu_us() - start)
    c = samples[reference]
    for executable, build in builds.items():
        spl = samples[executable]
        speedup = statistics.mean(c) / statistics.mean(spl)
        cv = [100 * statistics.stdev(times) / statistics.mean(times) for times in (c, spl)]
        print(f"{executable.name}: {statistics.mean(c)/1000:.3f} / "
              f"{statistics.mean(spl)/1000:.3f} ms = {speedup:.4f}x, CV {cv[0]:.2f}/{cv[1]:.2f}%", flush=True)
        build.update(cpu_us_c_spl=list(zip(c, spl)), speedup=speedup, cv_percent_c_spl=cv)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--suite", choices=(*COUNTS, "algorithms", "previous", "hard", "dev", "all"),
                        default="original")
    parser.add_argument("--core", type=int, default=3)
    parser.add_argument("--rounds", type=int, default=10)
    parser.add_argument("--jar", type=Path, default=SRC / "target/project.jar")
    parser.add_argument("--compare", type=Path, help="also run this baseline JAR")
    parser.add_argument("--check", action="store_true", help="only run correctness checks")
    args = parser.parse_args()
    if args.rounds < 2:
        parser.error("at least two rounds are needed for timing variation")
    jars = [args.jar.resolve()]
    if args.compare:
        jars.insert(0, args.compare.resolve())
    if len({jar.stem for jar in jars}) != len(jars):
        parser.error("use distinct jar names")
    os.sched_setaffinity(0, {args.core})
    if os.sched_getaffinity(0) != {args.core}:
        raise RuntimeError("CPU pinning failed")
    report = {
        "suite": args.suite,
        "rounds": 0 if args.check else args.rounds,
        "flags": {k: v for k, v in os.environ.items() if k.startswith("SPL_NO_")},
        "core": args.core,
        "clang": run(["clang-19", "--version"]).stdout.decode().splitlines()[0],
        "jars": {jar.stem: hashlib.sha256(jar.read_bytes()).hexdigest() for jar in jars},
        "cases": {},
        "failures": {},
    }
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory)
        report["edges"] = edge_checks(work, jars[-1])
        prepared = []
        for group, source, inputs_for_case in workloads(args.suite):
            name = source.stem
            reference = compile_c(source, work)
            checked = compile_c(source, work, sanitize=True)
            cases = [(" ".join(map(str, row)) + "\n").encode() for row in inputs_for_case]
            answers = [run(reference, data).stdout for data in cases]
            for data, answer in zip(cases, answers):
                check(checked, data, answer)
            record = {
                "group": group,
                "source_sha256": hashlib.sha256(source.read_bytes()).hexdigest(),
                "inputs": inputs_for_case,
                "answers": [a.decode() for a in answers],
                "builds": {},
            }
            report["cases"][name] = record
            builds = {}
            for jar in jars:
                try:
                    exe, log, digest = compile_spl(source, jar, work)
                    for data, answer in zip(cases, answers):
                        check(exe, data, answer)
                except (ValueError, RuntimeError, subprocess.TimeoutExpired) as error:
                    key = f"{name}.{jar.stem}"
                    report["failures"][key] = str(error)[:1200]
                    print(f"FAIL {key} {str(error)[:300]}", flush=True)
                    continue
                print(f"{exe.name} 10/10 {log}", flush=True)
                ir = (work / (exe.name + ".ll")).read_text()
                build = {"compiler": log, "ir_sha256": digest,
                         "vector_lines": sum("<4 x i32>" in line or "<8 x i32>" in line for line in ir.splitlines()),
                         "pointer_phis": ir.count("phi ptr"),
                         "div_rem": len(re.findall(r" = [su](?:div|rem) ", ir))}
                record["builds"][jar.stem] = build
                builds[exe] = build
            if group != "correctness":
                prepared.append((reference, builds, cases[-1], answers[-1]))
        if not args.check and not report["failures"]:
            for reference, builds, data, answer in prepared:
                measure(reference, builds, data, answer, args.rounds)
    args.output.write_text(json.dumps(report, indent=2) + "\n")
    if report["failures"]:
        raise SystemExit(f"{len(report['failures'])} failed programs/builds, see {args.output}")


if __name__ == "__main__":
    main()
