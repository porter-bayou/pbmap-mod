<img src="docs/pbmap-icon.png" width="64" height="64" alt="">

# PBMap

PBMap is a free server mod for All the Mods 10.
Install it and run one command to get a link to a map of your world's biomes and structures.

**[Download PBMap 0.1.0](https://porterbayou.com/pbmap)** or [see an example map](https://porterbayou.com/atm-map).

![How PBMap works. 1: Put the JAR in your server's mods folder. 2: Run /pbmap share as an operator. 3: Pass a check in your browser. 4: Open the link to your map.](docs/how-pbmap-works.png)

| | |
|---|---|
| Modpack | All the Mods 10, versions 8.7 and 8.8 |
| Minecraft | 1.21.1 |
| Loader | NeoForge 21.1.268 |
| Install on | The server only |

## Quick start

1. Back up your world and stop the server.
2. Put the JAR in the server's `mods` folder, delete any older PBMap JAR there and start the server. Don't install PBMap on players' computers.
3. As a level 4 operator, run `/pbmap share` in chat or in the server console.
4. If PBMap asks you to verify the upload, open its link within 30 minutes and pass the check. That page doesn't show your map.
5. PBMap uploads the map, then sends you the link in the same chat or console. Open the link to see your map.

The first map covers 4,096 by 4,096 blocks around spawn. To see its progress, click **Check progress** in chat or run `/pbmap progress`.

Anyone with the link can see above-ground builds in the shared area. Before you send the link to players, read [What the link shows](#what-the-link-shows).

## Commands

Run every command as a level 4 operator, in chat or in the server console.

| Command | What it does | Limit |
|---|---|---|
| `/pbmap share` | Creates your map and sends you the link. The first map covers 8 by 8 tiles around spawn. If this world already has a shared map, PBMap sends you its link and doesn't upload anything. | |
| `/pbmap progress` | Briefly shows the progress of your request above the hotbar. If you made the request in the server console, the console prints its progress. | Only the operator who made the request sees it |
| `/pbmap update` | Refreshes the whole shared area. The link stays the same. | Once an hour |
| `/pbmap update 4` | Resets your map to 4 by 4 tiles around spawn and removes all the land that you added. You can choose any width from 1 to 16 tiles. | Counts as the hourly update |
| `/pbmap generate x1 z1 x2 z2` | Adds the tiles that you selected on your map. Copy this command from the map. | 256 tiles per command, 512 per map |
| `/pbmap stop` | Cancels a request if its upload hasn't started. It doesn't delete a shared map. | |
| `/pbmap revoke` | Deletes the shared map immediately. | |

Each tile is 512 blocks per side.

### Update your map

Your shared map is a snapshot and never refreshes automatically. Run `/pbmap update` to refresh it. PBMap accepts one upload an hour for each map. The first share counts, so you can update your map or add land an hour after you share it.

The link expires 30 days after your last successful upload. After that, `/pbmap update` can't restore the map. Run `/pbmap share` again to create a new link.

### If PBMap does not reply

- If an upload ends without a reply, run the same command again. If you choose a different area instead, PBMap first waits 150 seconds for the earlier upload. If PBMap then says that the shared map changed, run the same command again.
- If your verification link has expired, run `/pbmap share` again to get a new one.

## Add land to your map

1. Open your map link.
2. Press a blank tile, then drag its corners to draw a rectangle over the tiles that you want. You can add up to 256 tiles at a time.
3. Press **Copy command**.
4. Run the command on your server to start the upload.

The new land appears at the same link. PBMap also refreshes the area that you already share. This counts as your hourly update.

If you shared your map with an earlier version of PBMap, run `/pbmap update` once before you add land. You can add land an hour after that update.

To remove the land that you added, run `/pbmap update 8`. Your map goes back to 8 by 8 tiles around spawn.

## Delete your map

Run `/pbmap revoke`. PBMap deletes the shared map immediately, and the old link stops working. If you share the same world again later, you get a new link.

### Remove PBMap from your server

1. Run `/pbmap revoke` first, because you can't run it after you remove PBMap.
2. Stop the server.
3. Delete the PBMap JAR from the `mods` folder.
4. Delete the `.pbmap-share` folder from the server folder.
5. Start the server.

If you remove the JAR, the chunks that your world already generated don't change, and `pbmap-regions.txt` in the world folder is no longer used.

## What the link shows

Anyone with the link can see:

- above-ground builds in the shared area
- the saved surface in explored areas and predicted terrain everywhere else
- biomes
- approximate structure pins

The map does not include:

- your seed
- your world save
- player positions
- exact spawn coordinates

**Sure** pins are solid. Minecraft has recorded a structure at that spot, or PBMap predicts one there. **Possible** pins are dashed rings. There may be a structure nearby or none at all.

Keep the server's `.pbmap-share` folder private, because it holds the key that manages your shared map. Don't include it when you share a world or a server pack.

## Why PBMap needs your server

Two All the Mods 10 worlds with the same seed can have biomes and structures in different places, because TerraBlender can arrange them differently in each world. A map that uses only the seed can therefore show places that don't exist in your world. PBMap reads your server's world generation settings to map your specific world.

`pbmap-regions.txt` in the world folder records the TerraBlender region order so that PBMap can keep the same order when the server starts again. PBMap can't reconstruct the order that earlier starts used.

## Check the downloaded file

Compare the SHA-256 of your file with this value, which is also in the release's `SHA256SUMS`.

```text
cc0c60142ccfaaffe50df81ea44257816f77d992b561225f5638e9a5529944b4  pbmap-share-0.1.0+mc1.21.1-neoforge.jar
```

To get the SHA-256 of your file, run the command for your system in the folder that holds the file.

macOS:

```sh
shasum -a 256 pbmap-share-0.1.0+mc1.21.1-neoforge.jar
```

Linux:

```sh
sha256sum pbmap-share-0.1.0+mc1.21.1-neoforge.jar
```

Windows PowerShell:

```powershell
Get-FileHash pbmap-share-0.1.0+mc1.21.1-neoforge.jar -Algorithm SHA256
```

## Help

For more help, read [the PBMap page](https://porterbayou.com/pbmap#more).

## Porter Bayou

On a [Porter Bayou ATM10 server](https://porterbayou.com/benchmarks/atm10#choose-plan), the map is in your dashboard and updates as you explore.

## Licence

PBMap is licensed under the GNU Lesser General Public License, version 3 only. The full terms are in [`COPYING.LESSER`](COPYING.LESSER) and [`COPYING`](COPYING).

Copyright © 2026 Porter Bayou.
