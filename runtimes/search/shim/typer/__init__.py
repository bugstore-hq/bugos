# SPDX-License-Identifier: Apache-2.0
"""Stand-in for typer in Bug's search runtime. SearXNG only uses typer for its maintenance command line,
which this runtime does not offer; the real package needs native code that has no Android build."""


class Typer:
    def __init__(self, *a, **kw): pass
    def command(self, *a, **kw): return lambda f: f
    def callback(self, *a, **kw): return lambda f: f
    def add_typer(self, *a, **kw): pass
    def __call__(self, *a, **kw): raise SystemExit("The command line is not part of this runtime.")


def Argument(default=None, *a, **kw): return default
def Option(default=None, *a, **kw): return default
def echo(message="", *a, **kw): print(message)
class Exit(SystemExit): pass
class Context: pass
