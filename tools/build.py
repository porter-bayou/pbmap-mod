#!/usr/bin/env python3
"""Build the predictor mod.

    python3 tools/build.py [--target ID] [--out DIR] [--only NAME]

The selected target (or the default in catalog/targets.json) supplies the JDK and prepared game SDK. Artifacts
go to build/matrix/NAME/{mod.jar, manifest.json}. The archive is assembled with fixed order, times and
permissions, so the same sources and compiler give the same bytes. The manifest, written last, records what
went in and the archive's SHA-256.
"""
import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

import sdk

EPOCH = (1980, 1, 1, 0, 0, 0)
MANIFEST = 'Manifest-Version: 1.0\r\n'
SHARE_TARGET = 'neo-1.21.1-atm10'
SHARE_ARTIFACT = f'contour-share-{SHARE_TARGET}'


def javac_flags(release):
    return ('--release', str(release), '-encoding', 'UTF-8', '-Xlint:all', '-Werror', '-proc:none')


def sources(*roots):
    return sorted(path for root in roots for path in (sdk.ROOT / root).rglob('*.java'))


def product_name(target_id):
    return f'contour-{target_id}'


def recipes(target_id, *, share=False):
    """Per artifact name: what to compile, against what, and what the archive must look like."""
    product = product_name(target_id)
    predictor = {
        'kind': 'product', 'file': 'mod.jar', 'sources': sources('src/main/java'), 'resources': 'src/main/resources',
        'mixins': {'contour.mixins.json': 'contour/mixin'},
    }
    editions = {product: {**predictor, 'forbidden': ('java/net/http/', 'contour/Share', 'contour/map/Share',
                                                   'contour/map/Snapshot')}}
    if share and target_id == SHARE_TARGET:
        entry = sdk.ROOT / 'src/main/java/contour/Contour.java'
        editions[SHARE_ARTIFACT] = {
            **predictor, 'kind': 'share', 'sources': [*(p for p in predictor['sources'] if p != entry), *sources('src/share/java')],
            'forbidden': ('contour/Contour',),
        }
    return editions


def compile_sources(home, flags, files, classpath, out):
    out.mkdir(parents=True)
    command = [home / 'bin' / 'javac', *flags, '-d', out, '-classpath', os.pathsep.join(map(str, classpath))]
    sdk.run([*command, *files], deadline=300)
    return {str(path.relative_to(out)): path.read_bytes() for path in sorted(out.rglob('*.class'))}


def check(name, recipe, members):
    """The archive holds what its recipe says and nothing that belongs to another artifact."""
    for config, package in recipe['mixins'].items():
        listed = set(json.loads(members[config])['mixins'])
        compiled = {Path(entry).stem for entry in members
                    if entry.startswith(package + '/') and entry.count('/') == package.count('/') + 1 and '$' not in entry}
        sdk.require(listed == compiled, f'{name}: {config} lists {sorted(listed ^ compiled)} differently from the classes')
    for entry, data in members.items():
        for prefix in recipe['forbidden']:
            sdk.require(not entry.startswith(prefix), f'{name}: holds {entry}, which belongs to another artifact')
            sdk.require(not entry.endswith('.class') or prefix.encode() not in data, f'{name}: {entry} refers to {prefix}')


def archive(path, members):
    with zipfile.ZipFile(path, 'w') as jar:
        for entry in sorted(members):
            info = zipfile.ZipInfo(entry, EPOCH)
            info.compress_type = zipfile.ZIP_DEFLATED
            info.create_system = 3
            info.external_attr = 0o644 << 16
            jar.writestr(info, members[entry], compresslevel=9)


def digest(text):
    return hashlib.sha256(text.encode()).hexdigest()


def build(name, recipe, target, home, compiler, classpath, out, work):
    flags = javac_flags(target.java)
    members = compile_sources(home, flags, recipe['sources'], classpath, work / name)
    members['META-INF/MANIFEST.MF'] = MANIFEST.encode()
    root = sdk.ROOT / recipe['resources']
    tokens = {'version': target.version, 'minecraft': target.metadata['minecraft'], 'neoforge': target.metadata['neoforge']}
    for path in sorted(p for p in root.rglob('*') if p.is_file()):
        text = path.read_text()
        for key, value in tokens.items():
            text = text.replace('${' + key + '}', str(value))
        sdk.require('${' not in text, f'{path.relative_to(sdk.ROOT)} has a placeholder the target does not define')
        members[str(path.relative_to(root))] = text.encode()
    check(name, recipe, members)
    folder = out / name
    folder.mkdir(parents=True, exist_ok=True)
    # The manifest goes last: an archive without one is unfinished.
    (folder / 'manifest.json').unlink(missing_ok=True)
    partial = folder / (recipe['file'] + '.partial')
    archive(partial, members)
    partial.replace(folder / recipe['file'])
    listed = {str(path.relative_to(sdk.ROOT)): sdk.sha256(path) for path in recipe['sources']}
    manifest = {
        'name': name, 'kind': recipe['kind'], 'version': target.version,
        'file': recipe['file'], 'sha256': sdk.sha256(folder / recipe['file']),
        'size': (folder / recipe['file']).stat().st_size,
        'target': target.metadata, 'compiler': compiler, 'javac': list(flags),
        'inputsSha256': sdk.sha256(target.inputs),
        'sourceDigest': digest(json.dumps(listed, sort_keys=True)), 'sources': listed,
        'members': {entry: hashlib.sha256(data).hexdigest() for entry, data in sorted(members.items())},
    }
    (folder / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
    return manifest


def build_all(out, only=None, target_id=None, *, include_share=False):
    target = sdk.load_target(target_id)
    all_recipes = recipes(target.id, share=include_share or only == SHARE_ARTIFACT)
    sdk.require(only is None or only in all_recipes, f'unknown artifact {only!r}; choose {", ".join(all_recipes)}')
    home, compiler = sdk.jdk(target.java)
    classpath = sdk.verify_sdk(target)
    with tempfile.TemporaryDirectory(prefix='contour-build-') as scratch:
        return {name: build(name, recipe, target, home, compiler, classpath, out, Path(scratch))
                for name, recipe in all_recipes.items() if only in (None, name)}


def witness_libraries(target):
    """Prefer the game's dependency versions over the installer's tooling dependencies."""
    libraries = sdk.verify_sdk(target)
    launch = target.libraries / f'net/neoforged/neoforge/{target.metadata["neoforge"]}/unix_args.txt'
    game = {target.libraries / path for path in re.findall(r'libraries/([^:\s]+\.jar)', launch.read_text())}
    sdk.require(game and game <= set(libraries), f'{launch.name} does not match the locked libraries')
    return sorted(libraries, key=lambda path: path not in game)


def share_witness(target, fixture, artifacts):
    sdk.require(target.id == SHARE_TARGET, f'the share witness requires {SHARE_TARGET}')
    with tempfile.TemporaryDirectory(prefix='contour-share-witness-') as scratch:
        out = Path(scratch) / 'classes'
        home, _ = sdk.jdk(target.java)
        jar = artifacts / SHARE_ARTIFACT / 'mod.jar'
        sdk.require(jar.is_file() and sdk.sha256(jar) == sdk.load(jar.with_name('manifest.json'))['sha256'],
                    f'build {SHARE_ARTIFACT} before running the witness')
        libraries = witness_libraries(target)
        print('Testing the Contour snapshot JAR…', flush=True)
        compile_sources(home, javac_flags(target.java), sources('tests/share/java'), [jar, *libraries], out)
        classpath = os.pathsep.join(map(str, [out, jar, *libraries]))
        args = [str(Path(fixture).resolve())] if fixture else []
        env = {key: value for key, value in os.environ.items() if key not in sdk.INHERITED}
        done = subprocess.run([home / 'bin/java', '-classpath', classpath, 'contour.map.ShareWitness', *args],
                              cwd=scratch, env=env, timeout=360, check=False)
        sdk.require(done.returncode == 0, f'share witness failed ({done.returncode})')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    sdk.target_argument(parser)
    parser.add_argument('--out', type=Path, default=sdk.BUILD / 'matrix')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--only', metavar='NAME', help=f'build one artifact (optional ATM10 edition: {SHARE_ARTIFACT})')
    mode.add_argument('--share-witness', nargs='?', const='', metavar='FIXTURE',
                      help='run snapshot edge checks or, with FIXTURE, publish it to the receiver at CONTOUR_TEST_API')
    args = parser.parse_args(argv)
    if args.share_witness is not None:
        share_witness(sdk.load_target(args.target), args.share_witness, args.out)
        return 0
    for name, manifest in build_all(args.out, args.only, args.target).items():
        print(f'{manifest["sha256"]}  {name}/{manifest["file"]}  ({manifest["size"]} bytes, {manifest["compiler"]})')
    return 0


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except sdk.BuildError as failure:
        print(f'build: {failure}', file=sys.stderr)
        raise SystemExit(1)
