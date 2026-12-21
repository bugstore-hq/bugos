# On-device search runtime

An optional Bug runtime that runs [SearXNG](https://github.com/searxng/searxng) on the phone, so apps can
call `ctx.web.search` with no server and no account. Bug downloads it only when the user installs it
(Models → Runtimes, or Settings → Web search), starts it on the first search, and stops it after ten quiet
minutes. About 21 MB to download and 62 MB installed. `NOTICE.md` lists every part and its licence.

## How it works

- `bin/python` is CPython 3.14 for Android from Termux's packages, started through the system linker
  (Android will not execute a downloaded file directly), with `PYTHONHOME` pointing at the runtime folder.
- `bug_search.py` serves SearXNG on `127.0.0.1` on a port Bug picks, under a secret path Bug makes at each
  start. Bug's `SearchServer` (android/core) supervises it; the host's `web.search` asks it for JSON.
- `shim/curl_cffi` replaces SearXNG's HTTP library. The real one imitates a web browser's network
  fingerprint; this one is a plain HTTPS client that says what it is. Engines that only answer browsers
  therefore fail, and SearXNG reports them as unresponsive. `settings.yml` switches off the ones known to.
- `shim/typer` stubs out SearXNG's maintenance command line, whose library has no Android build.

## Building the pack

`build.py <work> <out>` assembles and trims it. `<work>` needs three folders:

1. `tx/`: these Termux packages for `aarch64`, unpacked (each `.deb` is an `ar` archive holding `data.tar.xz`):
   python, python-lxml, python-brotli, libxml2, libxslt, openssl, libffi, zlib, libsqlite, libbz2, liblzma,
   libexpat, libandroid-posix-semaphore, libandroid-support, libandroid-glob, libiconv, libgcrypt,
   libgpg-error, libcrypt, zstd. Check each against the SHA256 in Termux's `Packages` index.
2. `site/`: `pip install --target site --only-binary=:all: --platform any --platform android_24_arm64_v8a
   --python-version 3.14 --implementation cp --abi none --abi cp314` of the versions SearXNG's
   `requirements.txt` pins, leaving out `lxml` (from Termux), `curl_cffi` and `typer` (shimmed) and
   `msgspec`; PyYAML's pure-Python `lib/yaml` from its source release; and msgspec built from source:
   `aarch64-linux-android24-clang -shared -fPIC -O2 -I tx/.../include/python3.14 msgspec/_core.c
   -L tx/.../lib -lpython3.14 -Wl,-z,max-page-size=16384 -o site/msgspec/_core.cpython-314-aarch64-linux-android.so`.
3. `searx/`: the `searx` folder of SearXNG at the commit in `NOTICE.md`, plus a `version_frozen.py`
   (SearXNG otherwise asks `git` for its version).

The pack's size and SHA-256 go into the `search` entry of `RUNTIMES` in
`android/core/src/main/kotlin/dev/localml/bugos/core/Runtimes.kt`. To try an unpublished pack, serve it
from your computer, `adb reverse tcp:8765 tcp:8765`, and build Bug with
`-Psearch.url=http://127.0.0.1:8765/<file>`.

## Testing

- `android/core` has `SearchServerTest`, which starts the real runtime and searches the live web. It needs
  `BUG_SEARCH_TEST_HOME`: a runtime folder whose `bin/python` runs on your computer (a script that execs
  your own Python 3.11+ with desktop builds of lxml and msgspec on `PYTHONPATH`).
- On a phone, without the app: unpack the pack under `/data/local/tmp`, set the environment that
  `SearchServer.env` sets, run `/system/bin/linker64 bin/python bug_search.py <port> <token>`, and
  `adb forward` the port.

## What to expect

Measured on a CPH2707 (Android 16) on home Wi-Fi, December 2026: 1.3 to 4 s to start, about 0.6 s per
search, 75 MB of memory while running. 42 of SearXNG's 77 default engines answered. General web results
came from the `google cse` engine alone; DuckDuckGo, Brave, Google News, Google Videos and Google Scholar
refused. Which engines answer depends on the network the phone is on and can change at any time.
