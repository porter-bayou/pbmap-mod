#!/usr/bin/env python3
"""Run the Java 21 source linter without a project build or dependencies."""

import argparse
import hashlib
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
from collections import defaultdict
from pathlib import Path

HELPER = Path(__file__).with_name('JavaLint.java')
MIXIN_RULE = 'mixin-json-bijection'
SKIP_DIRS = {'build', 'target', 'out', 'dist', 'node_modules', 'vendor', '__pycache__'}
TEST_SETS = {'it', 'e2e', 'integrationtest', 'functionaltest', 'unittest', 'acceptancetest', 'androidtest',
             'jmh', 'benchmark', 'benchmarks'}


def production_sets(root):
    sets = defaultdict(list)
    for directory, children, _ in os.walk(root):
        children[:] = [name for name in children if not name.startswith('.') and name not in SKIP_DIRS]
        if 'src' not in children:
            continue
        children.remove('src')
        module = Path(directory)
        for source_set in sorted((module / 'src').iterdir()):
            name = source_set.name.casefold().replace('-', '').replace('_', '')
            if name.startswith(('test', '.')) or 'Test' in source_set.name or name in TEST_SETS or not source_set.is_dir():
                continue
            java = source_set / 'java'
            if java.is_dir() or (source_set / 'resources').is_dir() or name in {'main', 'share'}:
                sets[module].append(source_set)
    return sets


def module_of(path, root):
    while path.is_relative_to(root) and path != root:
        if path.name == 'src':
            return path.parent
        path = path.parent
    return root


def java_files(directory):
    return (path for path in directory.rglob('*.java') if path.is_file())


def flat_java_files(root):
    directory = root / 'src'
    for parent, children, names in os.walk(directory if directory.is_dir() else root):
        children[:] = [name for name in children if not name.casefold().startswith(('.', 'test'))
                       and name not in SKIP_DIRS and name.casefold() not in TEST_SETS and name != 'resources']
        for name in names:
            if name.endswith('.java'):
                yield (Path(parent) / name).resolve()


def run(command, **kwargs):
    env = {key: value for key, value in os.environ.items() if key not in {
        'CLASSPATH', 'JDK_JAVA_OPTIONS', 'JDK_JAVAC_OPTIONS', 'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS',
    }}
    return subprocess.run(command, env=env, encoding='utf-8', capture_output=True, check=False, **kwargs)


def jdk(java_home):
    suffix = '.exe' if os.name == 'nt' else ''
    compiler_name = 'javac' + suffix
    if java_home is not None:
        candidates = [Path(java_home) / 'bin' / compiler_name]
    else:
        candidates = [Path(home) / 'bin' / compiler_name for key in ('JAVA21_HOME', 'JAVA_HOME')
                      if (home := os.environ.get(key))]
        if compiler := shutil.which(compiler_name):
            candidates.append(Path(compiler))
    tried = set()
    for candidate in candidates:
        compiler = candidate.resolve()
        if compiler in tried or not os.access(compiler, os.X_OK):
            continue
        tried.add(compiler)
        launcher = compiler.with_name('java' + suffix)
        if not os.access(launcher, os.X_OK):
            continue
        release = compiler.parents[1] / 'release'
        if release.is_file():
            version = re.search(r'^JAVA_VERSION="21(?:[.+-][^"\n]*)?"$', release.read_text(encoding='utf-8'), re.M)
        else:
            result = run([compiler, '-version'])
            version = result.returncode == 0 and re.fullmatch(r'javac 21(?:[.+-]\S*)?', result.stdout.strip())
        if version:
            return compiler, launcher
    raise RuntimeError('Java 21 JDK not found; set JAVA21_HOME or JAVA_HOME, or put JDK 21 on PATH')


def require_success(result, action):
    if result.returncode:
        detail = result.stderr.strip() or result.stdout.strip()
        raise RuntimeError(f'{action} failed ({result.returncode}): {detail}')


def compiled_helper(compiler):
    source = HELPER.read_bytes()
    key = hashlib.sha256(source).hexdigest()
    cache = Path.home() / '.cache' / 'java-lint-21'
    cache.mkdir(mode=0o700, parents=True, exist_ok=True)
    info = cache.lstat()
    if not stat.S_ISDIR(info.st_mode) or (hasattr(os, 'getuid') and
                                        (info.st_uid != os.getuid() or info.st_mode & 0o077)):
        raise RuntimeError(f'Java lint cache must be a private directory owned by the current user: {cache}')
    target = cache / key
    class_file = target / 'JavaLint.class'
    if not class_file.is_file():
        with tempfile.TemporaryDirectory(dir=cache) as work:
            work = Path(work)
            source_file = work / HELPER.name
            source_file.write_bytes(source)
            classes = work / 'classes'
            classes.mkdir()
            result = run([compiler, '--release', '21', '-encoding', 'UTF-8', '-proc:none', '-d', classes, source_file])
            require_success(result, 'Javac')
            try:
                classes.rename(target)
            except OSError:
                if not class_file.is_file():
                    raise
    return target


def invoke(java, classes, paths):
    command = [java, '-XX:TieredStopAtLevel=1', '-XX:+UseSerialGC', '-cp', classes]
    if sum(len(os.fsencode(path)) + 1 for path in paths) < 24_000:
        return run([*command, 'JavaLint', *paths])
    with tempfile.TemporaryDirectory(dir=classes.parent) as work:
        args = Path(work) / 'sources'
        with args.open('w', encoding='utf-8') as dest:
            dest.write('JavaLint\n')
            for path in paths:
                escaped = str(path).replace('\\', '\\\\').replace('"', '\\"').replace('\n', '\\n').replace('\r', '\\r')
                dest.write(f'"{escaped}"\n')
        return run([*command, '@' + str(args)])


def source_digest(paths):
    digest = hashlib.sha256()
    for path in paths:
        digest.update(os.fsencode(path) + b'\0')
        digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()


def records(java, classes, paths):
    # Bound snapshot count even for temporary checkouts. Collisions only cause a reparse.
    slot = hashlib.sha256(b'\0'.join(map(os.fsencode, paths))).hexdigest()[0]
    cache = classes / (slot + '.snapshot')
    key = source_digest(paths)
    try:
        with cache.open(encoding='utf-8') as saved:
            if saved.readline().strip() == key:
                return saved.read()
    except FileNotFoundError:
        pass
    result = invoke(java, classes, paths)
    require_success(result, 'Java lint helper')
    if source_digest(paths) != key:
        raise RuntimeError('Java sources changed during lint; rerun the check')
    with tempfile.TemporaryDirectory(dir=classes) as work:
        staged = Path(work) / 'snapshot'
        staged.write_text(key + '\n' + result.stdout, encoding='utf-8')
        staged.replace(cache)
    return result.stdout


def configurations(module, source_sets):
    for source_set in (*source_sets.get(module, ()), module, module / 'src'):
        yield from sorted((source_set / 'resources').rglob('*.mixins.json'))


def mixin_diagnostics(configs, declarations, selected, suppressed):
    def issue(file, line, message):
        return file, line, MIXIN_RULE, message

    registered = set()
    packages = set()
    plugin_packages = set()
    for config in configs:
        try:
            data = json.loads(config.read_text(encoding='utf-8'))
        except json.JSONDecodeError as exc:
            yield issue(config, exc.lineno, f'invalid mixin configuration: {exc.msg}')
            continue
        package = data.get('package') if isinstance(data, dict) else None
        if not isinstance(package, str) or not package.strip():
            yield issue(config, 1, 'mixin configuration requires a package')
            continue
        package = package.removesuffix('.')
        packages.add(package + '.')
        plugin = data.get('plugin')
        if isinstance(plugin, str) and plugin.strip():
            plugin_packages.add(package + '.')
        for group in ('mixins', 'client', 'server'):
            names = data.get(group, [])
            if not isinstance(names, list):
                yield issue(config, 1, f'{group} must be an array of mixin names')
                continue
            for name in names:
                if not isinstance(name, str) or not name.strip():
                    yield issue(config, 1, f'{group} contains an invalid mixin name')
                    continue
                qualified = f'{package}.{name}'
                if qualified in registered:
                    yield issue(config, 1, f'duplicate registration for {qualified}')
                elif qualified not in declarations:
                    yield issue(config, 1, f'stale registration for {qualified}')
                registered.add(qualified)
    prefixes = tuple(packages)
    plugin_prefixes = tuple(plugin_packages)
    for name, locations in declarations.items():
        missing = (name not in registered and (not prefixes or name.startswith(prefixes))
                   and not name.startswith(plugin_prefixes))
        for index, (file, line) in enumerate(locations):
            if file not in selected or (file, line) in suppressed:
                continue
            if index:
                yield issue(file, line, f'duplicate declaration of {name}')
            if missing:
                yield issue(file, line, f'missing registration for {name}')


def check(root, sources=(), java_home=None):
    """Lint Java in source directories relative to root; return 1 on errors and 0 otherwise."""
    root = Path(root).resolve()
    try:
        if not root.is_dir():
            raise RuntimeError(f'not a repository directory: {root}')
        source_sets = production_sets(root)
        directories = [(root / source).resolve() for source in sources]
        for directory in directories:
            if not directory.is_dir():
                raise RuntimeError(f'not a source directory: {directory}')
        selected = {path for directory in directories for path in java_files(directory)}
        modules = {module_of(path, root) for path in selected}
        for directory in directories:
            modules.add(module_of(directory, root))
            modules.update(module for module in source_sets if module.is_relative_to(directory))
        if not directories:
            modules = source_sets.keys() if source_sets else {root}
        production = set()
        for module in modules:
            for source_set in source_sets.get(module, ()):
                java = source_set / 'java'
                production.update(java_files(java if java.is_dir() else source_set))
        if directories:
            paths = production | selected
        else:
            paths = selected = production if source_sets else set(flat_java_files(root))
        diagnostics = []
        declarations = defaultdict(lambda: defaultdict(list))
        suppressed = set()
        if paths:
            compiler, java = jdk(java_home)
            for row in records(java, compiled_helper(compiler), sorted(paths)).splitlines():
                kind, filename, number, *fields = row.split('\t', 4)
                file, line = Path(filename), int(number)
                if kind == 'M' and len(fields) == 1:
                    declarations[module_of(file, root)][fields[0]].append((file, line))
                elif kind == 'D' and len(fields) == 2:
                    if file in selected:
                        diagnostics.append((file, line, *fields))
                elif kind == 'S' and not fields:
                    suppressed.add((file, line))
                else:
                    raise RuntimeError(f'invalid Java lint helper record: {row!r}')
        for module in modules:
            diagnostics.extend(mixin_diagnostics(configurations(module, source_sets), declarations[module], selected, suppressed))
    except (OSError, RuntimeError, ValueError) as exc:
        print(f'java lint: {exc}', file=sys.stderr)
        return 1
    for file, line, rule, message in sorted(diagnostics):
        display = file.relative_to(root) if file.is_relative_to(root) else file
        print(f'{display}:{line}: {rule}: {message}')
    return int(bool(diagnostics))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('root', type=Path)
    parser.add_argument('sources', nargs='*', type=Path)
    args = parser.parse_args()
    return check(args.root, args.sources)


if __name__ == '__main__':
    sys.exit(main())
