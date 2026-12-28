"""Build a verified, static SQLite library for a desktop Kotlin/Native target."""

import argparse
import hashlib
import io
import os
from pathlib import Path
import subprocess
import urllib.request
import zipfile

SOURCE = "https://www.sqlite.org/2026/sqlite-amalgamation-3550000.zip"
SHA3_256 = "d1ae05ff834bde94ce8d795034d3727ea12fae09711b96703539ba580b824214"
TRIPLES = {
    "linuxArm64": "aarch64-unknown-linux-gnu",
    "linuxX64": "x86_64-unknown-linux-gnu",
    "mingwX64": "x86_64-w64-mingw32",
}


def source(directory):
    archive = directory / "sqlite-amalgamation-3550000.zip"
    if archive.exists():
        data = archive.read_bytes()
    else:
        with urllib.request.urlopen(SOURCE, timeout=60) as response:
            data = response.read(4 * 1024 * 1024)
    if hashlib.sha3_256(data).hexdigest() != SHA3_256:
        raise ValueError(f"Unexpected SQLite checksum. Check {archive}")
    if not archive.exists():
        archive.write_bytes(data)
    with zipfile.ZipFile(io.BytesIO(data)) as package:
        return package.read("sqlite-amalgamation-3550000/sqlite3.c")


def tools(target, dependencies):
    if not dependencies:
        return [os.environ.get("CC", "gcc")], os.environ.get("AR", "ar")
    # Kotlin downloads the cross compiler and target sysroots on first compilation.
    triple = TRIPLES[target]
    llvm, = dependencies.glob("llvm-21-*-essentials-*/bin")
    if target == "mingwX64":
        sysroot, = dependencies.glob(f"msys2-mingw-*/{triple}")
    else:
        sysroot, = dependencies.glob(f"{triple}-gcc-*/{triple}/sysroot")
    return [llvm / "clang", f"--target={triple}", f"--sysroot={sysroot}"], llvm / "llvm-ar"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=TRIPLES)
    parser.add_argument("--konan", type=Path, help="Kotlin/Native dependencies directory for cross-compiling on macOS")
    args = parser.parse_args()
    output = Path(__file__).resolve().parents[1] / "build" / "sqlite" / args.target
    output.mkdir(parents=True, exist_ok=True)
    (output / "sqlite3.c").write_bytes(source(output.parent))
    compiler, archiver = tools(args.target, args.konan)
    flags = ["-O1", "-DSQLITE_THREADSAFE=1"]
    if args.target != "mingwX64":
        flags.append("-fPIC")
    subprocess.run([*compiler, *flags, "-c", "sqlite3.c", "-o", "sqlite3.o"], cwd=output, check=True)
    subprocess.run([archiver, "rcs", "libsqlite3.a", "sqlite3.o"], cwd=output, check=True)
    print(output / "libsqlite3.a")


if __name__ == "__main__":
    main()
