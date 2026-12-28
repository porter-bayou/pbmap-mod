#!/usr/bin/env python3
"""Prepare the game SDK the mod compiles against.

    python3 tools/prepare.py [--target ID] [--lock]

The target defaults to the entry selected by catalog/targets.json. The pinned NeoForge installer fetches Mojang's
server and its libraries under build/sdk/<id>/server. `--lock` records the SHA-256 of every jar left in the
libraries into catalog/<id>/inputs.json: do that once per target and review the change.
"""
import argparse
import json
import sys
import urllib.request
import zipfile

import sdk


def fetch(url, path, digest):
    if not path.exists():
        print(f'fetching {url}', flush=True)
        partial = path.with_name(path.name + '.partial')
        with urllib.request.urlopen(url, timeout=60) as response, open(partial, 'wb') as file:
            while block := response.read(1 << 20):
                file.write(block)
        partial.replace(path)
    sdk.require(sdk.sha256(path) == digest, f'{path.name} is not the pinned file')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    sdk.target_argument(parser)
    parser.add_argument('--lock', action='store_true', help='record the target SDK library digests')
    args = parser.parse_args(argv)
    target = sdk.load_target(args.target)
    inputs = sdk.load(target.inputs)
    home, version = sdk.jdk(target.java)
    target.sdk.mkdir(parents=True, exist_ok=True)
    source = inputs['installer']
    installer = target.sdk / source['url'].rsplit('/', 1)[1]
    fetch(source['url'], installer, source['sha256'])
    libraries = target.libraries
    game = [libraries / jar['path'] for jar in inputs['game']]
    if not all(jar.is_file() for jar in game):
        print(f'installing the NeoForge server with {version} (bound 900 s)', flush=True)
        server = target.sdk / 'server'
        server.mkdir(exist_ok=True)
        # The installer writes its log into the directory it is run from.
        sdk.run([home / 'bin' / 'java', '-jar', installer, '--installServer', server], deadline=900, cwd=target.sdk)
    for jar in game:
        sdk.require(jar.is_file(), f'the installer left no {jar.relative_to(libraries)}')
    if not target.mixin_extras.exists():
        extras = inputs['mixinExtras']
        with zipfile.ZipFile(libraries / extras['jar']) as jar:
            target.mixin_extras.write_bytes(jar.read(extras['member']))
    if args.lock:
        found = sdk.library_digests(target)
        classpath = sdk.compile_classpath(target, inputs, found)
        inputs['libraries'] = found
        target.inputs.write_text(json.dumps(inputs, indent=2) + '\n')
        print(f'locked {len(found)} libraries into {target.inputs.relative_to(sdk.ROOT)}')
    else:
        classpath = sdk.verify_sdk(target)
    print(f'SDK ready: {len(classpath)} jars under {target.sdk.relative_to(sdk.ROOT)}')
    return 0


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except sdk.BuildError as failure:
        print(f'prepare: {failure}', file=sys.stderr)
        raise SystemExit(1)
