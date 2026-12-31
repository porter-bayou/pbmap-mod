#!/usr/bin/env python3
"""The developer gate: everything that can be checked without a running server.

    python3 tools/check.py

1. The Python tests of the build tools.
2. Two independent builds of every default-target artifact must be the same bytes.
3. The Java witnesses (tests/java) run against the built predictor.

It does not weave the mixins into the game or generate land.
"""
import os
import subprocess
import sys
import tempfile
from pathlib import Path

import build
import sdk
from lint import java_lint


def python_tests():
    folder = 'tools/tests'
    print(f'python tests: {folder}', flush=True)
    done = subprocess.run([sys.executable, '-m', 'unittest', 'discover', '-s', folder, '-t', folder],
                          cwd=sdk.ROOT, timeout=300, check=False)
    sdk.require(done.returncode == 0, f'{folder} failed')


def reproducible(first, second):
    for name, manifest in first.items():
        sdk.require(manifest['sha256'] == second[name]['sha256'], f'{name}: two builds differ')
        print(f'reproducible: {manifest["sha256"]}  {name}', flush=True)


def witnesses(target, product, work):
    home, _ = sdk.jdk(target.java)
    libraries = build.witness_libraries(target)
    classpath = os.pathsep.join(map(str, [product, *libraries]))
    tests = sorted((sdk.ROOT / 'tests/java').rglob('*.java'))
    sdk.run([home / 'bin' / 'javac', *build.javac_flags(target.java), '-classpath', classpath, '-d', work, *tests],
            deadline=300)
    # The game's classes open a log file where they are run.
    print(sdk.run([home / 'bin' / 'java', '-classpath', f'{work}{os.pathsep}{classpath}', 'contour.Witnesses'],
                  deadline=120, cwd=work), end='', flush=True)
    # Climate and noise witnesses need vanilla registries; patched bootstrap requires a running NeoForge loader.
    named = next(jar['path'] for jar in sdk.load(target.inputs)['game'] if jar['role'] == 'named')
    density = os.pathsep.join((str(work), str(target.libraries / named), classpath))
    print(sdk.run([home / 'bin' / 'java', '-classpath', density, 'contour.Witnesses', 'density'],
                  deadline=120, cwd=work), end='', flush=True)


def main():
    python_tests()
    home, _ = sdk.jdk(sdk.load_target().java)
    sdk.require(java_lint.check(sdk.ROOT, ('src/main', 'src/share'), java_home=home) == 0, 'Java lint failed')
    with tempfile.TemporaryDirectory(prefix='contour-check-') as scratch:
        scratch = Path(scratch)
        first = build.build_all(scratch / 'first', include_share=True)
        reproducible(first, build.build_all(scratch / 'second', include_share=True))
        target = sdk.load_target()
        product = scratch / 'first' / build.product_name(target.id) / 'mod.jar'
        witnesses(target, product, scratch / 'witnesses')
        if build.SHARE_ARTIFACT in first:
            build.share_witness(target, None, scratch / 'first')
    print('check passed')
    return 0


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except sdk.BuildError as failure:
        print(f'check: {failure}', file=sys.stderr)
        raise SystemExit(1)
