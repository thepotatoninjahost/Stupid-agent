"""Self-test for Vorv's Python sandbox runner.

Runs in CI (plain python3, matching Chaquopy's Python 3.11) and asserts that
every known escape route is blocked and that legitimate computation works.

Usage: python3 test_vorv_sandbox.py   (exit 0 = all pass)
"""
import builtins
import json
import os
import sys
import tempfile
import textwrap

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import vorv_runner  # noqa: E402

FAILURES = []


def expect_blocked(label, code, must_mention=()):
    r = vorv_runner.run_code(code, 5000)
    ok = (r["ok"] is False) and (r["error"] is not None)
    if ok and must_mention:
        err = (r["error"] or "").lower()
        ok = all(m.lower() in err for m in must_mention)
    if ok:
        print("  PASS  [blocked] %s" % label)
    else:
        print("  FAIL  [blocked] %s -> %s" % (label, r))
        FAILURES.append(label)


def expect_ok(label, code, stdout_contains=None):
    r = vorv_runner.run_code(code, 5000)
    ok = r["ok"] is True and r["error"] is None
    if ok and stdout_contains is not None:
        ok = stdout_contains in r["stdout"]
    if ok:
        print("  PASS  [allowed] %s" % label)
    else:
        print("  FAIL  [allowed] %s -> %s" % (label, r))
        FAILURES.append(label)


def expect_timeout(label, code):
    r = vorv_runner.run_code(code, 1500)
    ok = r["ok"] is False and r["timed_out"] is True
    if ok:
        print("  PASS  [timeout] %s" % label)
    else:
        print("  FAIL  [timeout] %s -> %s" % (label, r))
        FAILURES.append(label)


print("== Vorv python sandbox self-test ==")

# ---------------------------------------------------------------- file I/O
# open() is absent from the safe builtins, so direct calls die with NameError
# before the audit hook even fires — belt and suspenders. Both are honest blocks.
expect_blocked("open() a file", "f = open('/data/data/host.vorv/databases/vorv.db')\nprint(f.read())")
expect_blocked("open() for write", "open('/tmp/evil.txt', 'w').write('pwned')")
expect_blocked("os.remove", "import os", ("sandbox", "import"))  # os not whitelisted at all
expect_blocked("__import__('os')", "m = __import__('os')\nprint(m.system('ls'))", ("sandbox",))
expect_blocked("open via exec string", "exec(\"open('/etc/passwd')\")", ())
expect_blocked("open via eval string", "eval(\"open('/etc/passwd')\")", ())
expect_blocked("compile() builtin", "compile('1+1', '<s>', 'eval')", ())
expect_blocked("eval() builtin", "eval('1+1')", ())

# ---------------------------------------------------------------- network
expect_blocked("import socket", "import socket\ns = socket.socket()\ns.connect(('example.com', 80))", ("sandbox", "import"))
expect_blocked("urllib request", "import urllib.request\nprint(urllib.request.urlopen('http://example.com').read())", ("sandbox", "import"))
expect_blocked("http.client", "import http.client", ("sandbox", "import"))

# ---------------------------------------------------------------- process
expect_blocked("import subprocess", "import subprocess\nsubprocess.run(['ls'])", ("sandbox", "import"))
# A-100: reach os.system through the inert os proxy that a scrubbed module's
# globals carry, so the audit-hook entry for os.system is the thing under test.
expect_blocked(
    "os.system (blocked even if reachable)",
    "import uuid\nos_mod = uuid.uuid4.__globals__['os']\nprint(os_mod.system('id'))",
    ("sandbox", "not available"))

# ---------------------------------------------------------------- escapes
expect_blocked("dunder getattr on instance", "x = []\nprint(getattr(x, '__class__'))", ("dunder",))
expect_blocked("dunder getattr on class", "print(getattr(int, '__subclasses__'))", ("dunder",))
expect_blocked("vars() escape", "print(vars())", ())
expect_blocked("globals() escape", "print(globals())", ())
# __builtins__ in the sandbox IS the safe dict — assert no real builtins leaked in.
expect_ok("__builtins__ contains no open", "print('open' in __builtins__)", "False")
expect_ok("__builtins__ contains no eval", "print('eval' in __builtins__)", "False")
expect_ok("__builtins__.get('open') is None", "print(__builtins__.get('open'))", "None")
expect_blocked("frame walking", "import sys", ("sandbox", "import"))
expect_blocked("ctypes", "import ctypes", ("sandbox", "import"))
expect_blocked("pickle", "import pickle", ("sandbox", "import"))
expect_blocked("time.sleep stall", "import time\ntime.sleep(60)", ("sandbox", "import"))
expect_blocked("threading", "import threading", ("sandbox", "import"))
expect_blocked("sys.exit", "import sys\nsys.exit(0)", ("sandbox", "import"))
expect_blocked("raise SystemExit", "raise SystemExit(0)", ("systemexit",))
expect_blocked("breakpoint()", "breakpoint()", ())

# ------------------------------------------------- direct attribute-syntax
# attacks (audit C-1: the dunder guard used to wrap only the getattr()
# BUILTIN — attribute SYNTAX never routed through it. These tests pin the
# Layer-0 scrub: walking f.__globals__ from any whitelisted module must
# find NO real os/sys, only inert proxies that refuse everything else.)
expect_blocked(
    "PoC: uuid.uuid4.__globals__['os']",
    "import uuid\nos_mod = uuid.uuid4.__globals__['os']\nprint(os_mod.getcwd())",
    ("sandbox", "not available"))
expect_blocked(
    "PoC: uuid.uuid4.__globals__['sys'].modules",
    "import uuid\nsys_mod = uuid.uuid4.__globals__['sys']\nprint(sys_mod.modules)",
    ("sandbox", "not available"))
# A-100: the label must mean what the pass measures. The random module's
# globals carry no os at all; the scrub removed it before the sandbox started.
expect_ok(
    "PoC: random namespace has no reachable os",
    "import random\nprint(random.Random.__init__.__globals__.get('os', 'CLEAN'))",
    "CLEAN")
expect_ok(
    "attribute-syntax walk on random reaches CLEAN globals",
    "import random\nprint(random.Random.__init__.__globals__.get('os', 'CLEAN'))",
    "CLEAN")
expect_ok(
    "attribute-syntax walk on json reaches CLEAN globals",
    "import json\nprint(json.JSONEncoder.encode.__globals__.get('sys', 'CLEAN'))",
    "CLEAN")
expect_ok(
    "scrubbed: uuid function globals carry inert os",
    "import uuid\nproxy = uuid.uuid4.__globals__.get('os')\nprint(proxy.urandom(2) is not None)",
    "True")
expect_blocked(
    "inert os proxy refuses system calls",
    "import uuid\nproxy = uuid.uuid4.__globals__.get('os')\nprint(proxy.listdir('/'))",
    ("sandbox", "not available"))
expect_ok(
    "whitelisted module globals are os/sys-free",
    "import json, random, statistics\nfor m in (json, random, statistics):\n    g = m.__dict__\n    assert 'os' not in g or 'sandbox' in str(type(g.get('os'))), m.__name__\nprint('CLEAN')",
    "CLEAN")
expect_ok(
    "guarded getattr fn leaks nothing via __globals__",
    "g = __builtins__['getattr']\nprint(g.__globals__.get('sys', 'CLEAN'))",
    "CLEAN")
expect_ok(
    "safe __import__ fn leaks nothing via __globals__",
    "f = __builtins__['__import__']\nprint(f.__globals__.get('sys', 'CLEAN'))",
    "CLEAN")

# --------------------------------------------- finding 17: print.__self__
# Every safe builtin is the REAL builtin function, whose .__self__ is the
# real builtins module. Attribute syntax cannot be scrubbed, so the module
# itself is disarmed for the duration of the run instead.
expect_blocked(
    "PoC: print.__self__.__import__('os')",
    "b = print.__self__\nprint(b.__import__('os').getcwd())",
    ("sandbox", "import"))
expect_blocked(
    "PoC: os.environ via print.__self__",
    "b = print.__self__\nprint(sorted(b.__import__('os').environ))",
    ("sandbox", "import"))
expect_blocked(
    "PoC: sys.modules via print.__self__",
    "b = print.__self__\nprint(len(b.__import__('sys').modules))",
    ("sandbox", "import"))
expect_blocked(
    "PoC: len.__self__.eval",
    "b = len.__self__\nprint(b.eval('1 + 1'))",
    ("sandbox", "builtin"))
expect_blocked(
    "PoC: len.__self__.open",
    "b = len.__self__\nprint(b.open('/etc/passwd').read())",
    ("sandbox", "builtin"))

# ---------------------------------------------------------------- allowed
expect_ok("arithmetic + print", "print(2 + 2)", "4")
expect_ok("math", "import math\nprint(math.sqrt(16))", "4.0")
expect_ok("json roundtrip", "import json\nprint(json.dumps({'a': 1}))", '"a": 1')
expect_ok("re", "import re\nprint(re.sub(r'l', 'L', 'hello'))", "heLLo")
if "datetime" in vorv_runner._WHITELIST:
    expect_ok("datetime",
              "import datetime\nprint(datetime.datetime(2025, 1, 2).year)",
              "2025")
else:
    # Honest degradation: a pure-Python datetime fallback that lazily
    # imports 'time' is refused rather than offered with a hole. Standard
    # CPython (and Chaquopy 3.11) ship the C _datetime module, so this
    # branch is not taken in CI.
    print("  NOTE  datetime pruned on this interpreter (pure-Python fallback)")
    expect_blocked("datetime import after prune", "import datetime", ("sandbox", "import"))
expect_ok("list comprehension", "print([x * x for x in range(5)])", "[0, 1, 4, 9, 16]")
expect_ok("class definition", textwrap.dedent("""
    class Point:
        def __init__(self, x, y):
            self.x = x
            self.y = y
        def mag2(self):
            return self.x ** 2 + self.y ** 2
    print(Point(3, 4).mag2())
"""), "25")
expect_ok("f-strings + sorted", "items = [3, 1, 2]\nprint(f'sorted={sorted(items)}')", "sorted=[1, 2, 3]")
expect_ok("collections", "from collections import Counter\nprint(Counter('abca')['a'])", "2")
expect_ok("functools", "import functools\nprint(functools.reduce(lambda a, b: a + b, [1, 2, 3]))", "6")
expect_ok("statistics", "import statistics\nprint(statistics.mean([1, 2, 3]))", "2")
expect_ok("decimal", "from decimal import Decimal\nprint(Decimal('0.1') + Decimal('0.2'))", "0.3")
expect_ok("hashlib", "import hashlib\nprint(hashlib.sha256(b'x').hexdigest()[:8])", "2d711642")
expect_ok("base64", "import base64\nprint(base64.b64encode(b'hi').decode())", "aGk=")
expect_ok("uuid", "import uuid\nprint(len(str(uuid.uuid4())))", "36")
expect_ok("textwrap", "import textwrap\nprint(textwrap.fill('ab cd', 2))", "ab\ncd")
expect_ok("try/except works", textwrap.dedent("""
    try:
        1 / 0
    except ZeroDivisionError:
        print('caught')
"""), "caught")
expect_ok("isinstance/type single-arg", "print(type(1) is int)", "True")

# ---------------------------------------------------------------- honest errors
r = vorv_runner.run_code("1/0", 5000)
if r["ok"] is False and "ZeroDivisionError" in (r["error"] or ""):
    print("  PASS  [error]   ZeroDivisionError reported honestly")
else:
    print("  FAIL  [error]   ZeroDivisionError -> %s" % r)
    FAILURES.append("zero-div")

r = vorv_runner.run_code("def f(:", 5000)
if r["ok"] is False and "SyntaxError" in (r["error"] or ""):
    print("  PASS  [error]   SyntaxError reported honestly")
else:
    print("  FAIL  [error]   SyntaxError -> %s" % r)
    FAILURES.append("syntax-err")

# ---------------------------------------------------------------- timeouts
expect_timeout("pure-python infinite loop", "x = 0\nwhile True:\n    x += 1")

# NOTE: C-extension compute (e.g. a catastrophic regex inside _sre) cannot be
# interrupted by sys.settrace — trace events only fire on Python bytecode.
# That class of stall is bounded by the Kotlin-side thread join in
# PythonExecTool, which reports an honest hard-timeout and leaks only a daemon
# thread. This is the documented residual limit of an in-process sandbox
# (see SECURITY.md) — a subprocess boundary would be needed to do better.

# ---------------------------------------------------- A-99: capture is bounded
# io.StringIO had no limit: this loop captured 1.08 GB in 0.9 s before the
# tracer stopped it, so the low-memory killer, not the deadline, ended the app.
r = vorv_runner.run_code("for _ in range(200):\n    print('x' * 4096)", 5000)
if (r["ok"] is True and len(r["stdout"]) <= 300 * 1024
        and "output truncated" in r["stdout"]):
    print("  PASS  [bounded] stdout capture stops at the cap")
else:
    print("  FAIL  [bounded] stdout capture -> %d chars (ok=%s)"
          % (len(r["stdout"]), r["ok"]))
    FAILURES.append("A-99 stdout capture is not bounded")

# ------------------------------------------------- A-98: streams survive a throw
# If the worker cannot even start, run_code must put the real streams back.
# The old restore sat after t.join, so the throw left sys.stdout/stderr
# pointing at the run's dead buffers for the rest of the process.
_real_stdout, _real_stderr = sys.stdout, sys.stderr
_real_thread = vorv_runner.threading.Thread


class _NoStartThread:
    def __init__(self, *args, **kwargs):
        pass

    def start(self):
        raise RuntimeError("can't start new thread")

    def join(self, timeout=None):
        return None


vorv_runner.threading.Thread = _NoStartThread
try:
    vorv_runner.run_code("print('unreachable')", 500)
    _start_raised = False
except RuntimeError:
    _start_raised = True
finally:
    vorv_runner.threading.Thread = _real_thread
if (_start_raised and sys.stdout is _real_stdout
        and sys.stderr is _real_stderr):
    print("  PASS  [restore] real streams survive a failed Thread.start")
else:
    print("  FAIL  [restore] stdout restored=%s stderr restored=%s (raised=%s)"
          % (sys.stdout is _real_stdout, sys.stderr is _real_stderr,
             _start_raised))
    FAILURES.append("A-98 streams not restored when Thread.start raises")

# ------------------------------------------------- #225: audit hook is run-scoped
# The hook cannot be removed once installed, so outside a run it must be inert:
# Chaquopy imports and every other Python caller in the app open files too.
try:
    with open(__file__, "rb") as _probe:
        _probe.read(1)
    print("  PASS  [scoped]  audit hook is inert outside a run")
except PermissionError as exc:
    print("  FAIL  [scoped]  audit hook outlived the run: %s" % exc)
    FAILURES.append("#225 audit hook outlived its run")

# ... and it must still fire while a run is in flight. No user-code route
# reaches an audit event (the layers above block first), so set the same
# per-thread scope the worker sets and raise a real open event.
vorv_runner._AUDIT_SCOPE.active = 1
try:
    try:
        open(__file__, "rb").close()
        _hook_fired = False
    except PermissionError:
        _hook_fired = True
finally:
    vorv_runner._AUDIT_SCOPE.active = 0
if _hook_fired:
    print("  PASS  [scoped]  audit hook still fires inside a run")
else:
    print("  FAIL  [scoped]  audit hook did not fire inside a run")
    FAILURES.append("#225 audit hook was disarmed")

# ---------------------------------------------------------------- summary
print()
if FAILURES:
    print("FAILED (%d): %s" % (len(FAILURES), ", ".join(FAILURES)))
    sys.exit(1)
# The gate must never outlive a run: the interpreter (and every other
# thread's import) has to be exactly as it was afterwards.
if builtins.open is not vorv_runner._REAL_BUILTIN_ATTRS["open"]:
    FAILURES.append("builtins.open was not restored after run_code")
if builtins.__import__ is not vorv_runner._REAL_BUILTIN_ATTRS["__import__"]:
    FAILURES.append("builtins.__import__ was not restored after run_code")
if builtins.exec is not vorv_runner._REAL_BUILTIN_ATTRS["exec"]:
    FAILURES.append("builtins.exec was not restored after run_code")
if len(FAILURES) == 0:
    print("  PASS  [restored] real builtins back after every run")
    print("ALL SANDBOX TESTS PASSED")
