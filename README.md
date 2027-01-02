<img src="docs/contour-icon.png" width="64" height="64" alt="">

# Porter Bayou Contour

Porter Bayou Contour is a free server mod for All the Mods 10.
Install it and run one command to get a link to a map of your world's biomes and structures.

**[Download Contour 0.1.1](https://porterbayou.com/contour)** or [see an example map](https://porterbayou.com/atm-map).

![How Contour works. 1: Put the JAR in your server's mods folder. 2: Run /contour share, then open the link in the reply. 3: Pass a check on that page. 4: Your map opens on the same page.](docs/how-contour-works.png)

| | |
|---|---|
| Modpack | All the Mods 10, versions 8.7 and 8.8 |
| Minecraft | 1.21.1 |
| Loader | NeoForge 21.1.268 |
| Install on | The server only |

## Quick start

1. Back up your world and stop the server.
2. Put the JAR in the server's `mods` folder, delete any older Contour JAR there and start the server. Don't install Contour on players' computers.
3. As a level 4 operator, run `/contour share` in chat. You can also run it in the server console or over RCON. The reply has the link to your map.
4. Open the link and keep that page open while your server draws the map. The first time you share a map, the page checks that you're a person. If nobody passes the check within 30 minutes of the upload, run `/contour share` again.
5. After the check, your map opens on the same page.

The first map covers 4,096 by 4,096 blocks around spawn. To see its progress, click **Check progress** in chat or run `/contour progress`.

Anyone with the link can see above-ground builds in the shared area. Before you send the link to players, read [What the link shows](#what-the-link-shows).

## Commands

Run these commands in the server console, over RCON or in chat. To use them in chat, you must be a level 4 operator.

| Command | What it does | Limit |
|---|---|---|
| `/contour share` | Creates your map and replies with the link. The first map covers 8 by 8 tiles around spawn. If you run the command again, it refreshes the whole shared area, including the land that you added. | Once an hour |
| `/contour share 4` | Resets your map to 4 by 4 tiles around spawn and removes all the land that you added. You can choose any width from 1 to 16 tiles. | Counts as the hourly update |
| `/contour progress` | Briefly shows the progress of your request above the hotbar. If you made the request in the server console, the console prints its progress. | Only the operator who made the request sees it |
| `/contour generate x1 z1 x2 z2` | Adds the tiles that you selected on your map. Copy this command from the map. | 256 tiles per command, 512 per map |
| `/contour stop` | Cancels a request if its upload hasn't started. It doesn't delete a shared map. | |
| `/contour revoke` | Deletes the shared map immediately. | |

Each tile is 512 blocks per side.

### Update your map

Your shared map is a snapshot and never refreshes automatically. Run `/contour share` again to refresh it. After an update, reload the page to see the new map. Contour accepts one upload an hour for each map. The first share counts, so you can update your map or add land an hour after you share it. If you run the command too soon, the reply tells you how long to wait.

The link stays the same when you update your map. It expires 30 days after your last successful upload. If you share the same world after that, your map appears at the same link again.

The link belongs to the world, so it doesn't change when you restore, move or rename your server. A new world gets a new link.

`contour-share` in the world folder holds the key that manages your shared map. If you restore a backup that you made before the first share, the key is missing and your next share gets a new link. The old map stays online until it expires.

### If your map does not appear

Over RCON, you get only the first reply. Keep the map page open, because it shows your first map when the map is ready.

In chat and in the server console, Contour also tells you when your map is ready. If an upload ends there without that message, run the same command again. If you choose a different area instead, Contour first waits 150 seconds for the earlier upload. If Contour then says that the shared map changed, run the same command again.

## Add land to your map

1. Open your map link.
2. Select a blank tile, then drag its corners to draw a rectangle over the tiles that you want. You can add up to 256 tiles at a time.
3. Click **Copy command**.
4. Run the command on your server to start the upload.

The new land appears at the same link. Contour also refreshes the area that you already share. This counts as your hourly update.

To remove the land that you added, run `/contour share 8`. Your map goes back to 8 by 8 tiles around spawn.

## Delete your map

Run `/contour revoke`. Contour deletes the shared map immediately, and the old link stops working. If you share the same world again later, you get a new link. However, if you restore a backup that you made before you deleted the map, the old key comes back and your next share uses the old link again.

Before you delete or reset a world, run `/contour revoke`. The key is in the world folder, so you can't delete the map after that folder is gone. The map then stays public for up to 30 days.

### Remove Contour from your server

1. Run `/contour revoke` first, because you can't run it after you remove Contour.
2. Stop the server.
3. Delete the Contour JAR from the `mods` folder.
4. Start the server.

If you remove the JAR, the chunks that your world already generated don't change, and `contour-regions.txt` in the world folder is no longer used.

## What the link shows

Anyone with the link can see:

- above-ground builds in the shared area
- the saved surface in explored areas and predicted terrain everywhere else
- biomes
- approximate structure pins
- world spawn coordinates

The map does not include:

- your seed
- your world save
- player positions

**Sure** pins are solid. Minecraft has recorded a structure at that spot, or Contour predicts one there. **Possible** pins are dashed rings. There may be a structure nearby or none at all.

Anyone who has a copy of the `contour-share` folder from your world folder can replace or delete your map. Before you publish a world download, delete that folder from the download.

## Why Contour needs your server

Two All the Mods 10 worlds with the same seed can have biomes and structures in different places, because TerraBlender can arrange them differently in each world. A map that uses only the seed can therefore show places that don't exist in your world. Contour reads your server's world generation settings to map your specific world.

`contour-regions.txt` in the world folder records the TerraBlender region order so that Contour can keep the same order when the server starts again. Contour can't reconstruct the order that earlier starts used.

## Check the downloaded file

Compare the SHA-256 of your file with this value, which is also in the release's `SHA256SUMS`.

```text
2a86207d5c1fc209e8094fca4b362688204b91ae058e8020b668fb75f1016ca2  contour-0.1.1+mc1.21.1-neoforge.jar
```

To get the SHA-256 of your file, run the command for your system in the folder that holds the file.

macOS:

```sh
shasum -a 256 contour-0.1.1+mc1.21.1-neoforge.jar
```

Linux:

```sh
sha256sum contour-0.1.1+mc1.21.1-neoforge.jar
```

Windows PowerShell:

```powershell
Get-FileHash contour-0.1.1+mc1.21.1-neoforge.jar -Algorithm SHA256
```

## Help

For more help, read [the Contour page](https://porterbayou.com/contour#more).

## Porter Bayou

On a [Porter Bayou ATM10 server](https://porterbayou.com/benchmarks/atm10#choose-plan), the map is in your dashboard and updates as you explore.

## Licence

Porter Bayou Contour is licensed under the GNU Lesser General Public License, version 3 only. The full terms are in [`COPYING.LESSER`](COPYING.LESSER) and [`COPYING`](COPYING).

Copyright © 2026 Porter Bayou.
