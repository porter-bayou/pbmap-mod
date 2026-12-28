"""Load build targets and verify the locally prepared game SDKs.

The SDK is the NeoForge server installation its own installer produces, checked jar by jar against
`catalog/<id>/inputs.json`. Nothing from a running server or a modpack is on the compile classpath.
"""
import hashlib
import json
import os
import subprocess
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
BUILD = ROOT / 'build'
CATALOG = ROOT / 'catalog'
TARGETS = CATALOG / 'targets.json'
# Java picks these up from the environment and would change what the compiler or the installer does.
INHERITED = ('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS', 'CLASSPATH')


class BuildError(Exception):
    """A build input or output is not what the catalog says it must be."""


def require(condition, message):
    if not condition:
        raise BuildError(message)


def sha256(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as file:
        while block := file.read(1 << 20):
            digest.update(block)
    return digest.hexdigest()


def load(path):
    return json.loads(Path(path).read_text())


@dataclass(frozen=True)
class Target:
    id: str
    version: str
    metadata: dict

    @property
    def java(self):
        return self.metadata['java']

    @property
    def inputs(self):
        return CATALOG / self.id / 'inputs.json'

    @property
    def sdk(self):
        return BUILD / 'sdk' / self.id

    @property
    def libraries(self):
        return self.sdk / 'server' / 'libraries'

    @property
    def mixin_extras(self):
        return self.sdk / 'mixinextras.jar'


def target_argument(parser):
    catalog = load(TARGETS)
    parser.add_argument('--target', choices=catalog['targets'], help=f'target (default: {catalog["default"]})')


def load_target(target_id=None):
    catalog = load(TARGETS)
    target_id = catalog['default'] if target_id is None else target_id
    require(target_id in catalog['targets'], f'unknown target: {target_id}')
    return Target(target_id, catalog['version'], load(CATALOG / target_id / 'target.json'))


def jdk(release):
    """Use the target's JAVA<N>_HOME, or JAVA_HOME if it has the right compiler."""
    variable = f'JAVA{release}_HOME'
    home = os.environ.get(variable) or os.environ.get('JAVA_HOME')
    require(home, f'set {variable} (or JAVA_HOME) to a Java {release} JDK')
    home = Path(home)
    version = run([home / 'bin' / 'javac', '-version'], deadline=20).strip()
    expected = f'javac {release}'
    require(version == expected or version.startswith(expected + '.'),
            f'expected a Java {release} compiler, got {version!r}')
    return home, version


def run(command, deadline, cwd=None):
    """Run to completion and return stdout. Output is shown only when the command fails."""
    env = {key: value for key, value in os.environ.items() if key not in INHERITED}
    done = subprocess.run(list(map(str, command)), cwd=cwd, env=env, text=True, timeout=deadline, check=False,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if done.returncode:
        raise BuildError(f'{Path(str(command[0])).name} failed ({done.returncode}):\n{done.stdout}')
    return done.stdout


def library_digests(target):
    """{path under libraries: SHA-256} of every jar the installer left."""
    libraries = target.libraries
    return {str(jar.relative_to(libraries)): sha256(jar) for jar in sorted(libraries.rglob('*.jar'))}


def compile_classpath(target, inputs, found):
    """Check the independent pins, even when preparing a new library lock."""
    first = {}
    for jar in inputs['game']:
        path = jar['path']
        require(found.get(path) == jar['sha256'], f'{target.id}: the {jar["role"]} game jar is not the pinned file')
        first[path] = target.libraries / path
    extras = target.mixin_extras
    require(sha256(extras) == inputs['mixinExtras']['sha256'], f'{target.id}: MixinExtras is not the pinned file')
    libraries = target.libraries
    return [*first.values(), *(libraries / name for name in found if name not in first), extras]


def verify_sdk(target):
    """The prepared SDK's compile classpath after checking every jar against the catalog."""
    inputs = load(target.inputs)
    prepare = f'tools/prepare.py --target {target.id}'
    require(target.libraries.is_dir() and target.mixin_extras.is_file(), f'no SDK: run {prepare} first')
    pinned = inputs['libraries']
    require(pinned, f'{target.id} has no library lock: run {prepare} --lock once and review it')
    found = library_digests(target)
    changed = sorted(name for name in found.keys() | pinned.keys() if found.get(name) != pinned.get(name))
    require(not changed, f'{target.id} SDK libraries differ from the lock: ' + ', '.join(changed[:8]))
    return compile_classpath(target, inputs, found)
