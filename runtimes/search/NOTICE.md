# Bug search runtime: what is inside

This pack runs SearXNG on an Android phone for Bug. It is an aggregate of separate works, each under its own licence.

| Part | Version | Licence | From |
| --- | --- | --- | --- |
| SearXNG (`searx/`) | commit 7338ddb46, 20 Dec 2026, unmodified apart from left-out files | AGPL-3.0-or-later | https://github.com/searxng/searxng |
| CPython and its native libraries (`bin/`, `lib/`): OpenSSL, SQLite, libxml2, libxslt, libffi, zlib, bzip2, xz, zstd, expat, libiconv, libgcrypt, libgpg-error | Python 3.14.11 | PSF-2.0 and each library's own | Termux packages, https://github.com/termux/termux-packages |
| lxml, Brotli | 6.2.1, 1.2.1 | BSD-3-Clause, MIT | Termux packages |
| msgspec | 0.23.0, built from source for Android | BSD-3-Clause | https://pypi.org/project/msgspec/ |
| Flask, Werkzeug, Jinja2, MarkupSafe, Babel, Flask-Babel, Pygments, PyYAML, python-dateutil, markdown-it-py, isodate, WhiteNoise, valkey-py, certifi and their dependencies (`site/`) | as pinned by SearXNG | BSD, MIT, Apache-2.0, MPL-2.0 (certifi) | https://pypi.org |
| `site/curl_cffi`, `site/typer`, `bug_search.py`, `settings.yml` | written for Bug | Apache-2.0 | this repository, `runtimes/search/` |

## What differs from a stock SearXNG install

- **No browser impersonation.** SearXNG's HTTP library, curl_cffi, makes requests look like Chrome's. This pack replaces it
  with `site/curl_cffi`, a plain HTTPS client that names itself in its User-Agent. Search engines that only answer
  browsers refuse it, and SearXNG lists them as unresponsive.
- **No command line.** `typer` is a stub; SearXNG's maintenance commands are not available.
- **Left out to save space:** translations of the web pages other than English, all but the base Babel locale data,
  source maps, Python's test suite and GUI modules.
- It listens on 127.0.0.1 only and answers only under a secret path that Bug makes at each start.

The complete corresponding source for SearXNG is the upstream commit above. The script that assembles this pack,
and everything written for it, is in `runtimes/search/` of https://github.com/bugstore-hq/bugos.
