#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Assembles Bug's on-device search runtime: SearXNG, a Python to run it, and their libraries, for arm64 Android.

    python3 build.py <work-dir> <out-dir>

<work-dir> holds the inputs, fetched as README.md in this folder describes:
    tx/     Termux's Android packages for Python and its libraries, unpacked
    site/   SearXNG's Python dependencies from PyPI (pure Python, plus msgspec and markupsafe built for Android)
    searx/  the `searx` folder of SearXNG at the pinned commit, with version_frozen.py added
The result is one .tar.gz that keeps its folders: bin/, lib/ (with the standard library in lib/python3.14), site/, searx/.
Nothing in SearXNG itself is changed. What is left out is listed below, and shim/ replaces two libraries.
"""
import gzip, hashlib, io, os, shutil, stat, sys, tarfile

VERSION = "2026.12.20-1"
HERE = os.path.dirname(os.path.abspath(__file__))
work, out = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
usr = os.path.join(work, "tx/data/data/com.termux/files/usr")
stage = os.path.join(out, "stage")
shutil.rmtree(stage, ignore_errors=True)

JUNK = shutil.ignore_patterns("__pycache__", "._*", ".DS_Store", "*.pyi", "*.pyc", "py.typed", "RECORD", "INSTALLER", "REQUESTED")

# --- Python and the shared libraries it loads -------------------------------------------------
os.makedirs(os.path.join(stage, "bin")); os.makedirs(os.path.join(stage, "lib"))
shutil.copy(os.path.realpath(os.path.join(usr, "bin/python3.14")), os.path.join(stage, "bin/python"))
# One real file per library, under the name programs ask the linker for.
LIBS = ["libpython3.14.so", "libandroid-support.so", "libandroid-posix-semaphore.so", "libandroid-glob.so", "libz.so.1", "libssl.so.4",
        "libcrypto.so.4", "libffi.so", "libsqlite3.so", "libexpat.so.1", "libbz2.so.1.0", "liblzma.so.5", "libzstd.so.1", "libxml2.so.16",
        "libxslt.so", "libexslt.so", "libiconv.so", "libcharset.so", "libgcrypt.so", "libgpg-error.so", "libcrypt.so"]
for name in LIBS:
    shutil.copy(os.path.realpath(os.path.join(usr, "lib", name)), os.path.join(stage, "lib", name))

# --- the standard library, without what a server never imports ---------------------------------
STD_SKIP = {"test", "idlelib", "tkinter", "turtledemo", "ensurepip", "pydoc_data", "config-3.14", "site-packages", "lib2to3", "venv",
            "turtle.py", "pydoc.py", "doctest.py", "_pyrepl", "curses", "__phello__", "idle_test"}
shutil.copytree(os.path.join(usr, "lib/python3.14"), os.path.join(stage, "lib/python3.14"), symlinks=False,
                ignore=lambda d, names: set(JUNK(d, names)) | ({n for n in names if n in STD_SKIP} if os.path.samefile(d, os.path.join(usr, "lib/python3.14")) else set())
                | ({n for n in names if n.startswith(("_test", "_ctypes_test", "xxlimited", "_xx", "_curses", "readline", "_gdbm", "_dbm", "_tkinter"))} if d.endswith("lib-dynload") else set()))

# --- dependencies -------------------------------------------------------------------------------
shutil.copytree(os.path.join(work, "site"), os.path.join(stage, "site"), ignore=JUNK)
for extra in ("lxml", "brotli.py", "_brotli.cpython-314-aarch64-linux-android.so"):
    src = os.path.join(usr, "lib/python3.14/site-packages", extra)
    (shutil.copytree(src, os.path.join(stage, "site", extra), ignore=shutil.ignore_patterns("__pycache__", "._*", "*.pyx", "*.pxd", "*.pxi", "*.h", "includes", "*.c"))
     if os.path.isdir(src) else shutil.copy(src, os.path.join(stage, "site", extra)))
for shim in os.listdir(os.path.join(HERE, "shim")):
    shutil.copytree(os.path.join(HERE, "shim", shim), os.path.join(stage, "site", shim), ignore=JUNK, dirs_exist_ok=True)
site = os.path.join(stage, "site")
# Babel ships number and date rules for every language on earth; the JSON answers Bug reads need only the base ones.
loc = os.path.join(site, "babel/locale-data")
for f in os.listdir(loc):
    if f not in ("root.dat", "en.dat", "en_US.dat", "en_001.dat", "en_150.dat", "en_GB.dat", "LICENSE.unicode"):
        os.remove(os.path.join(loc, f))
for d in ("bin", "markupsafe/_speedups.c", "pygments/lexers/_lasso_builtins.py", "pygments/lexers/_php_builtins.py"):
    p = os.path.join(site, d)
    shutil.rmtree(p) if os.path.isdir(p) else (os.remove(p) if os.path.exists(p) else None)

# --- SearXNG ------------------------------------------------------------------------------------
shutil.copytree(os.path.join(work, "searx"), os.path.join(stage, "searx"), ignore=JUNK)
sx = os.path.join(stage, "searx")
# Translations of the web pages (the pages stay English) and the pages' source maps and fonts sources.
for d in os.listdir(os.path.join(sx, "translations")):
    if d != "en" and os.path.isdir(os.path.join(sx, "translations", d)):
        shutil.rmtree(os.path.join(sx, "translations", d))
for root, _, files in os.walk(os.path.join(sx, "static")):
    for f in files:
        if f.endswith((".map", ".less", ".ts", ".woff")):
            os.remove(os.path.join(root, f))
shutil.copy(os.path.join(HERE, "bug_search.py"), os.path.join(stage, "bug_search.py"))
shutil.copy(os.path.join(HERE, "settings.yml"), os.path.join(stage, "settings.yml"))
shutil.copy(os.path.join(HERE, "NOTICE.md"), os.path.join(stage, "NOTICE.md"))
open(os.path.join(stage, "VERSION"), "w").write(VERSION + "\n")

# --- pack, the same bytes every time -------------------------------------------------------------
files = sorted(os.path.relpath(os.path.join(r, f), stage) for r, _, fs in os.walk(stage) for f in fs)
total = sum(os.path.getsize(os.path.join(stage, f)) for f in files)
name = f"bug-search-{VERSION}-android-arm64.tar.gz"
raw = io.BytesIO()
with tarfile.open(fileobj=raw, mode="w", format=tarfile.USTAR_FORMAT) as tar:
    for f in files:
        info = tarfile.TarInfo("bug-search/" + f)
        info.size, info.mtime, info.mode = os.path.getsize(os.path.join(stage, f)), 0, 0o755 if f.startswith(("bin/", "lib/")) or f.endswith(".so") else 0o644
        with open(os.path.join(stage, f), "rb") as fh:
            tar.addfile(info, fh)
with open(os.path.join(out, name), "wb") as fh:
    with gzip.GzipFile(fileobj=fh, mode="wb", compresslevel=9, mtime=0, filename="") as gz:
        gz.write(raw.getvalue())
data = open(os.path.join(out, name), "rb").read()
print(f"{name}\n  files {len(files)}  installed {total} bytes ({total / 1e6:.1f} MB)  download {len(data)} bytes ({len(data) / 1e6:.1f} MB)\n  sha256 {hashlib.sha256(data).hexdigest()}")
by = {}
for f in files:
    by[f.split("/")[0]] = by.get(f.split("/")[0], 0) + os.path.getsize(os.path.join(stage, f))
print("  " + "  ".join(f"{k} {v / 1e6:.1f}" for k, v in sorted(by.items(), key=lambda kv: -kv[1])))
