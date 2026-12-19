"""Rebuild the G020 submission without touching the archived source or ZIP."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from zipfile import ZipFile, ZIP_DEFLATED

ROOT = Path(__file__).resolve().parent
SRC = ROOT / "relay40"
FRAME = ROOT / "framework"
OUT = ROOT / "build"
ARCHIVE = SRC / "submission.zip"
SHA = "c0ab2ea2e57d94365a65e772c1ce999008b1e1f9e4a27ce97fbf58849b4c7902"


def check(files):
    if hashlib.sha256(ARCHIVE.read_bytes()).hexdigest() != SHA:
        raise SystemExit("Archived ZIP checksum mismatch")
    with ZipFile(ARCHIVE) as z:
        if sorted(z.namelist()) != sorted(files) or any(z.read(n) != f.read_bytes() for n, f in files.items()):
            raise SystemExit("Working sources differ from the submitted ZIP")
    print("Relay40: all nine sources match the archived submission.")


def java_build(work, antlr):
    """Portable IR-only build. No LLVM or Linux shell is needed."""
    tool = ["java", "-jar", str(antlr), "-Dlanguage=Java", "-package", "generated", "-o", "generated"]
    subprocess.run(tool + ["SplLexer.g4"], cwd=work, check=True)
    subprocess.run(tool + ["-visitor", "-no-listener", "-lib", "generated", "Splc.g4"], cwd=work, check=True)
    files = [str(p.relative_to(work)) for p in work.rglob("*.java")]
    subprocess.run(["javac", "--release", "17", "-encoding", "UTF-8", "-cp", str(antlr),
                    "-d", "classes", *files], cwd=work, check=True)
    subprocess.run(["jar", "--create", "--file", str(OUT/"relay40.jar"), "--main-class", "Main",
                    "-C", "classes", ".", "runtime/runtime.c"], cwd=work, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version", nargs="?", choices=["relay40"], default="relay40")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="compare every source with the final submission")
    mode.add_argument("--pack-only", action="store_true", help="create build/relay40.zip from working sources")
    mode.add_argument("--test", action="store_true", help="run the course build, public test and demos on Linux")
    mode.add_argument("--demo", action="store_true", help="emit LLVM IR for the teaching examples")
    args = parser.parse_args()
    paths = [SRC/"Splc.g4", *sorted((SRC/"src/main/java/impl").rglob("*.java"))]
    files = {p.relative_to(SRC).as_posix(): p for p in paths}
    if args.check:
        check(files)
        return
    OUT.mkdir(exist_ok=True)
    archive = OUT/"relay40.zip"
    with ZipFile(archive, "w", ZIP_DEFLATED) as z:
        for name, path in files.items():
            z.write(path, name)
    print(archive, flush=True)
    if args.pack_only:
        return
    antlr = Path(os.getenv("ANTLR_JAR", "/usr/local/share/antlr/antlr.jar")).resolve()
    if not antlr.is_file():
        parser.error("set ANTLR_JAR to the ANTLR 4.13.2 complete JAR")
    os.environ["ANTLR_JAR"] = str(antlr)
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)/"course"
        shutil.copytree(FRAME, work, ignore=shutil.ignore_patterns("target", "*.jar", "__pycache__"))
        if args.test:
            subprocess.run(["bash", "oj-compile.sh", str(archive), str(antlr)], cwd=work, check=True)
            subprocess.run(["make", "check-data"], cwd=work, check=True)
            subprocess.run(["python3", "scripts/local_test.py"], cwd=work, check=True)
            shutil.copyfile(work/"project.jar", OUT/"relay40.jar")
        else:
            for name, path in files.items():
                (work/name).parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(path, work/name)
            java_build(work, antlr)
    if args.demo or args.test:
        main_cmd = ["java", "-cp", os.pathsep.join([str(OUT/"relay40.jar"), str(antlr)]), "Main"]
        for src in sorted((ROOT/"examples").glob("*.spl")):
            ir = OUT/(src.stem+".ll")
            data = subprocess.check_output(main_cmd + ["--emit-ir", str(src)])
            ir.write_bytes(b"\n".join(line.rstrip() for line in data.splitlines()) + b"\n")
            if args.test:
                subprocess.run(["opt-19", "-passes=verify", "-disable-output", str(ir)], check=True)
                actual = subprocess.check_output(main_cmd + ["--run-spl", str(src)],
                                                 input=src.with_suffix(".in").read_bytes(), timeout=30)
                if actual != src.with_suffix(".out").read_bytes():
                    raise SystemExit("Wrong output: " + src.name)
            print(ir.name, "PASS" if args.test else "generated")


if __name__ == "__main__":
    main()
