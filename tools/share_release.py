"""Stage the already-built, standalone sharing mod for manual release. No network access."""
import argparse
import json
import shutil
import sys
from pathlib import Path

import sdk


def stage(destination, project):
    target = sdk.load_target('neo-1.21.1-atm10')
    name = 'pbmap-share-' + target.id
    source = sdk.BUILD / 'matrix' / name
    manifest = sdk.load(source / 'manifest.json')
    jar = source / 'mod.jar'
    sdk.require(manifest['name'] == name and manifest['kind'] == 'share' and manifest['target'] == target.metadata
                and manifest['version'] == target.version and sdk.sha256(jar) == manifest['sha256'],
                'build the matching sharing artifact before staging it')
    for path, digest in manifest['sources'].items():
        sdk.require(sdk.sha256(sdk.ROOT / path) == digest, 'source changed since build: ' + path)
    mc, loader = target.metadata['minecraft'], target.metadata['neoforge']
    version = f'{target.version}+mc{mc}'
    title = f'Porter Bayou Map {target.version} for All the Mods 10'
    filename = f'pbmap-share-{version}-neoforge.jar'
    notes = f'''Install this JAR on the server, not on each player's computer. It replaces other PBMap builds.
This version supports All the Mods 10 versions 8.7 and 8.8 on Minecraft {mc} and NeoForge {loader}.
Back up your world before installation. PBMap records the TerraBlender region order in `pbmap-regions.txt`
so that it can keep that order on future starts. It cannot reconstruct the order of earlier starts.

Anyone with the link can see above-ground builds in the area that you share. The snapshot shows saved
surface colors where available and predicted terrain elsewhere. It also includes biomes and approximate
structure pins. The game may skip structures marked as possible. The snapshot does not include your seed,
world save, player positions or exact spawn coordinates.

As a level 4 operator, run `/pbmap share` in chat or in the server console. PBMap generates a map that covers
4,096 blocks per side around spawn. If PBMap asks you to verify, open the link within 30 minutes. PBMap then
uploads the map and sends the map link to the same chat or console. The verification page does not show the map.

To check the progress of your request, click `Check progress` in chat or run `/pbmap progress`. PBMap briefly
shows progress above the hotbar only when you ask for it, and only to the operator who made the request. The
server console prints the progress of its own requests.

If this world already has a shared map, `/pbmap share` returns its link and does not upload anything.

Run `/pbmap update` to refresh the whole shared area at the same link. Snapshots never refresh
automatically. You can update at most once an hour. Each successful upload renews the link for 30 days.

To add land, open the map link, select tiles and copy the `/pbmap generate x1 z1 x2 z2` command. The upload
starts when you run the command on the server. PBMap adds those tiles to the same link, refreshes the area
that you already share and counts this as an update. One command can add up to 256 tiles, and a map can hold
up to 512. If an earlier version of PBMap shared your map, run `/pbmap update` once before you add land.
`/pbmap update 4` resets the shared area to 4 by 4 tiles around spawn and removes every area that you added.
The number is the width in 512-block tiles (1–16).
If an upload ends without a reply, run the same command again. If you choose a different area instead, PBMap
first waits 150 seconds for that upload.

Run `/pbmap revoke` to delete the snapshot immediately. Run `/pbmap stop` to cancel a request before its
upload starts. `/pbmap stop` does not delete a shared map. Keep the server's `.pbmap-share` directory private. It holds
the key that allows this installation to manage its snapshot. Do not include it when sharing a world or
server pack.
'''
    destination.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(jar, destination / filename)
    sdk.require(sdk.sha256(destination / filename) == manifest['sha256'], 'staged jar differs from build')
    (destination / 'SHA256SUMS').write_text(f'{manifest["sha256"]}  {filename}\n')
    (destination / 'release.md').write_text(notes)
    drafts = {
        'github': {'tag_name': f'pbmap-share-v{version}', 'name': title, 'body': notes, 'draft': True, 'prerelease': True},
        'curseforge': {'displayName': title, 'gameVersionNames': [mc, 'NeoForge', 'Server'], 'releaseType': 'beta',
                           'changelog': notes, 'changelogType': 'markdown', 'isMarkedForManualRelease': True},
        'modrinth': {'name': title, 'version_number': version, 'game_versions': [mc], 'loaders': ['neoforge'],
                         'status': 'draft', 'version_type': 'beta', 'file_parts': ['file'], 'primary_file': 'file',
                         'environment': 'dedicated_server_only', 'dependencies': [], 'featured': False, 'changelog': notes},
    }
    if project:
        drafts['modrinth']['project_id'] = project
    for channel, data in drafts.items():
        (destination / f'{channel}.json').write_text(json.dumps(data, indent=2) + '\n')
    print(f'Staged {destination / filename}; no uploads.')
    if not project:
        print('Modrinth listing only. Supply --modrinth-project after creating the project to prepare the API data.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', type=Path, default=sdk.BUILD / 'share-release')
    parser.add_argument('--modrinth-project')
    args = parser.parse_args()
    try:
        stage(args.out, args.modrinth_project)
    except (sdk.BuildError, OSError) as failure:
        sys.exit(str(failure))
