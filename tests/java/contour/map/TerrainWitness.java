package contour.map;

import static contour.Witnesses.check;
import static contour.map.MapLayer.STRUCTURES;
import static contour.map.MapLayer.TERRAIN;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.BitSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.zip.InflaterInputStream;
import contour.terrain.BiomeColours;
import contour.terrain.TerrainSampler;
import contour.terrain.TerrainTile;

/** Terrain v1 interoperability, the separate inventories, and recovery across a two-file write. */
final class TerrainWitness {
    private static final TilePos POS = new TilePos(3, -2);
    private static final int HEIGHT_SIZE = TerrainSampler.HEIGHT_SIZE, BIOME_SIZE = TerrainSampler.SIZE;

    private TerrainWitness() {}

    static void run(Path root) throws IOException {
        codec();
        layers(root.resolve("layers"));
        validation(root.resolve("validation"));
        stopped(root.resolve("stopped"));
    }

    static TerrainTile sample(TilePos tile) {
        short[] floor = new short[HEIGHT_SIZE * HEIGHT_SIZE], biome = new short[BIOME_SIZE * BIOME_SIZE];
        Arrays.fill(floor, (short)70);
        floor[1] = 62;
        floor[floor.length - 1] = 300;
        biome[BIOME_SIZE - 1] = 1;
        return new TerrainTile(tile.x(), tile.z(), 63, -64, floor, biome, List.of(
                new BiomeColours.Entry("minecraft:plains", 0x91BD59, 0x3F76E4),
                new BiomeColours.Entry("minecraft:river", 0x8EB971, 0x3F76E4)));
    }

    private static void codec() throws IOException {
        TerrainTile sample = sample(POS);
        byte[] payload = TerrainFile.bytes(sample);
        TerrainTile read = TerrainFile.read(payload, POS);
        check(read != null && read.x() == 3 && read.z() == -2 && read.sea() == 63 && read.minY() == -64
                && Arrays.equals(read.floor(), sample.floor()) && Arrays.equals(read.biome(), sample.biome())
                && read.biomes().equals(sample.biomes()), "terrain heights, biomes and colours round trip");
        check(Arrays.equals(payload, TerrainFile.bytes(read)), "terrain encoding is byte deterministic");
        check(TerrainFile.read(payload, POS, "minecraft:desert") == null
                        && TerrainFile.read(payload, POS, "minecraft:river").biome()[BIOME_SIZE - 1] == 1,
                "a biome filter rejects absent names and accepts later palette entries");

        for (int offset : new int[] {0, 4, 5, 10, 12, 14, 16, 17}) {
            byte[] malformed = payload.clone();
            malformed[offset] = (byte)0xFF;
            check(TerrainFile.read(malformed, POS) == null, "rejects invalid terrain header or palette at " + offset);
        }
        check(TerrainFile.read(Arrays.copyOf(payload, payload.length - 1), POS) == null, "rejects truncated deflate");
        check(TerrainFile.read(Arrays.copyOf(payload, payload.length + 1), POS) == null, "rejects trailing data");
        int lengthAt = 16 + sample.biomes().stream().mapToInt(entry -> entry.name().length() + 7).sum();
        byte[] trailing = Arrays.copyOf(payload, payload.length + 1);
        ByteBuffer.wrap(trailing).putInt(lengthAt, trailing.length - lengthAt - 4);
        check(TerrainFile.read(trailing, POS) == null, "rejects trailing data even within the declared length");
        byte[] body;
        try (var stream = new InflaterInputStream(new ByteArrayInputStream(payload, lengthAt + 4,
                payload.length - lengthAt - 4))) {
            body = stream.readAllBytes();
        }
        body[HEIGHT_SIZE * HEIGHT_SIZE * 2] = 2;
        ByteArrayOutputStream invalid = new ByteArrayOutputStream();
        invalid.write(payload, 0, lengthAt);
        byte[] invalidIndex = TerrainFile.finishZlib(invalid, body, "too large");
        check(TerrainFile.read(invalidIndex, POS) == null, "rejects a biome index beyond the declared palette");
        check(TerrainFile.read(invalidIndex, POS, "minecraft:plains") == null,
                "a palette match cannot certify malformed terrain");

        List<BiomeColours.Entry> wide = new ArrayList<>();
        for (int i = 0; i <= 256; i++) wide.add(new BiomeColours.Entry("test:b" + i, 0, 0));
        short[] biomes = sample.biome().clone();
        biomes[12] = 256;
        TerrainTile wideTile = new TerrainTile(3, -2, 63, -64, sample.floor(), biomes, wide);
        TerrainTile wideRead = TerrainFile.read(TerrainFile.bytes(wideTile), POS);
        check(wideRead != null && wideRead.biome()[12] == 256 && wideRead.biomes().equals(wide), "index 256 needs two bytes");
        var tooLong = new TerrainTile(3, -2, 63, -64, sample.floor(), sample.biome(), List.of(
                new BiomeColours.Entry("test:" + "a".repeat(251), 0, 0), sample.biomes().getLast()));
        try {
            TerrainFile.bytes(tooLong);
            throw new AssertionError("a biome name of 256 bytes cannot be stored");
        } catch (IOException expected) {
            check(expected.getMessage().contains("biome name"), "long name reports what could not be written");
        }
        System.out.println("PBTR_SAMPLE " + Base64.getEncoder().encodeToString(payload));
    }

    private static void layers(Path root) throws IOException {
        MapStore store = new MapStore(root);
        store.writeTerrain(sample(POS));
        check(store.tiles(TERRAIN).equals(Set.of(POS)) && store.tiles(STRUCTURES).isEmpty()
                && readTile(root, STRUCTURES, POS) == null, "terrain by itself never shows in the structure layer");
        store.write(POS, new BitSet(), List.of());
        byte[] structure = readTile(root, STRUCTURES, POS), terrain = readTile(root, TERRAIN, POS);
        check(new String(structure, StandardCharsets.UTF_8).equals(TileFile.HEADER + "\n")
                && Arrays.equals(terrain, TerrainFile.bytes(sample(POS))), "same filename resolves independently by layer");
        store.remove(TERRAIN, POS);
        check(store.tiles(TERRAIN).isEmpty() && Arrays.equals(structure, readTile(root, STRUCTURES, POS)),
                "removing a terrain tile never removes the structure bytes");
        store.writeTerrain(sample(POS));
        store.prepareTiles(false);
        check(store.tiles(TERRAIN).isEmpty() && store.tiles(STRUCTURES).isEmpty(), "discard clears both layers");
    }

    private static void validation(Path root) throws IOException {
        MapStore store = new MapStore(root);
        store.writeTerrain(sample(POS));
        Path file = root.resolve(TERRAIN.folder).resolve(POS.file());
        byte[] valid = Files.readAllBytes(file);
        byte[] broken = valid.clone();
        broken[broken.length - 1] ^= 1;
        check(store.hasTerrain(POS), "published terrain is usable");
        Files.write(file, broken);
        Files.setLastModifiedTime(file, FileTime.fromMillis(1_000_000));
        check(!store.hasTerrain(POS), "a same-size edit invalidates a verified tile");
        Files.write(file, valid);
        check(store.hasTerrain(POS), "repaired terrain is validated again");
        FileTime modified = Files.getLastModifiedTime(file);
        Path replacement = Files.write(root.resolve("replacement"), broken);
        Files.setLastModifiedTime(replacement, modified);
        Files.move(replacement, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        check(!store.hasTerrain(POS), "a replacement with the same length and timestamp is not trusted");
        store.writeTerrain(sample(POS));
        Files.delete(file);
        check(!store.hasTerrain(POS), "a deleted tile is not cached as present");
        Path target = Files.write(root.resolve("outside-layer"), valid);
        Files.createSymbolicLink(file, target.toAbsolutePath());
        check(!store.hasTerrain(POS) && store.terrain(POS) == null, "terrain reads reject a linked tile");
    }

    private static void stopped(Path root) throws IOException {
        MapStore store = new MapStore(root);
        RegionStamps regions = new RegionStamps();
        MapJob[] running = new MapJob[1];
        running[0] = generate(store, regions, tile -> {
            running[0].stop();
            return sample(tile);
        });
        running[0].run();
        Status.Job stopped = store.status().job();
        check(stopped.state().equals(Status.STOPPED) && stopped.done() == 0 && store.tiles(TERRAIN).equals(Set.of(POS))
                && store.tiles(STRUCTURES).isEmpty(), "stop between terrain and structures leaves an uncounted orphan");

        generate(store, regions, tile -> {
            check(!Files.exists(root.resolve("terrain").resolve(tile.file())),
                    "restart discards orphan terrain before rebuilding");
            return sample(tile);
        }).run();
        Status.Job done = store.status().job();
        check(done.state().equals(Status.DONE) && done.done() == 1 && store.tiles(STRUCTURES).equals(Set.of(POS))
                && store.tiles(TERRAIN).equals(Set.of(POS)), "retry completes both layers before counting the square");

        MapJob.settle(world(store, tile -> { throw new AssertionError("existing terrain must not be sampled again"); }),
                store, regions).run();
        check(store.status().job().equals(done), "settle leaves an already complete job alone");
        store.remove(TERRAIN, POS);
        MapJob.settle(world(store, TerrainWitness::sample), store, regions).run();
        check(Arrays.equals(readTile(root, TERRAIN, POS), TerrainFile.bytes(sample(POS)))
                && store.status().job().equals(done), "legacy terrain is backfilled even with unchanged structure data");
    }

    private static byte[] readTile(Path root, MapLayer layer, TilePos tile) throws IOException {
        Path file = root.resolve(layer.folder).resolve(tile.file());
        return Files.exists(file) ? Files.readAllBytes(file) : null;
    }

    private static MapJob generate(MapStore store, RegionStamps regions, MapJob.PredictTerrain terrain) {
        return MapJob.generate(world(store, terrain), store, regions, POS.x(), POS.z(), POS.x(), POS.z(), null);
    }

    private static Supplier<MapJob.World> world(MapStore store, MapJob.PredictTerrain terrain) {
        return () -> MapWitness.world(store.root(), (x, z) -> List.of(), terrain);
    }
}
