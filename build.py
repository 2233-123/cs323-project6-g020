"""Build student sources in an isolated copy of the course framework."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from zipfile import ZIP_DEFLATED, ZipFile

ROOT = Path(__file__).resolve().parent
FRAME = ROOT / "testfile"
DEFAULT = ["balanced", "aligned40", "guard40"]


def run(args, cwd):
    subprocess.run(args, cwd=cwd, check=True)


def build(name, pack_only, test):
    version = ROOT / name
    target = ROOT / "build"
    target.mkdir(exist_ok=True)
    sources = [version / "Splc.g4", *sorted((version / "src/main/java/impl").rglob("*.java"))]
    if not any(p.name == "IRGenerator.java" for p in sources):
        raise ValueError("No IRGenerator.java in " + str(version))
    archive = target / (name + ".zip")
    with ZipFile(archive, "w", compression=ZIP_DEFLATED) as z:
        for p in sources:
            z.write(p, p.relative_to(version).as_posix())
    rows = [s for p in sources for s in p.read_text("utf-8-sig").splitlines()]
    lines = [s for s in rows if not s.lstrip().startswith(("//", "/*", "*"))]
    print(name, "code", sum(bool(s.strip()) for s in lines),
          "without comment-only lines", len(lines), "total", len(rows), flush=True)
    print(archive, hashlib.sha256(archive.read_bytes()).hexdigest(), flush=True)
    if pack_only:
        return
    antlr = Path(os.getenv("ANTLR_JAR", "/usr/local/share/antlr/antlr.jar")).resolve()
    if not antlr.is_file():
        raise FileNotFoundError("Set ANTLR_JAR to the ANTLR 4.13.2 complete JAR")
    os.environ["ANTLR_JAR"] = str(antlr)
    with tempfile.TemporaryDirectory(prefix="p6-build-") as tmp:
        clean = Path(tmp) / "framework"
        shutil.copytree(FRAME, clean, ignore=shutil.ignore_patterns(".git", "target", "*.jar", "__pycache__"))
        run(["bash", "oj-compile.sh", str(archive), str(antlr)], clean)
        if test:
            run(["make", "check-data"], clean)
            run(["python3", "scripts/local_test.py"], clean)
        shutil.copyfile(clean / "project.jar", target / (name + ".jar"))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("versions", nargs="*")
    parser.add_argument("--pack-only", action="store_true")
    parser.add_argument("--test", action="store_true")
    args = parser.parse_args()
    available = {p.name for p in ROOT.iterdir() if p.is_dir() and (p / "Splc.g4").is_file()}
    for version in args.versions or DEFAULT:
        if version not in available:
            parser.error("choose one of " + ", ".join(sorted(available)))
        build(version, args.pack_only, args.test)
