package contour.map;

import static contour.Witnesses.check;

import java.io.IOError;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.material.MapColor;

/** Saved heightmaps and state palettes without a world, chunk, or registry bootstrap. */
public final class SavedSurfaceWitness {
    private static final int VERSION = 42;
    private static final int SLOT = TilePos.slot(11, 3);
    private static final SavedSurface DECODER = new SavedSurface(-64, 320,
            tag -> MapColor.byId(tag.getInt("colour")));

    private SavedSurfaceWitness() {}

    public static void run() {
        fullStatus();
        heightmaps();
        sections();
        invalidSections();
        paletteCaching();
        lazyPalette();
        colourHookFailure();
    }

    private static void fullStatus() {
        CompoundTag tag = new CompoundTag();
        tag.putString("Status", "minecraft:full");
        check(!SavedSurface.counts(tag, VERSION), "missing version does not count as full");
        tag.putLong("DataVersion", VERSION);
        check(!SavedSurface.counts(tag, VERSION), "wrong version tag type does not count as full");
        tag.putInt("DataVersion", VERSION - 1);
        check(!SavedSurface.counts(tag, VERSION), "old full record is not counted");
        tag.putInt("DataVersion", VERSION);
        tag.putString("Status", "full");
        check(!SavedSurface.counts(tag, VERSION), "bare full status is not counted");
        tag.putString("Status", "minecraft:full");
        check(SavedSurface.counts(tag, VERSION), "current full counts even without map data");
    }

    private static void heightmaps() {
        // 9-bit entries, seven per long. Offsets 1, 65 and 384 land at -64, 0 and 319.
        long[] top = new long[37];
        top[0] = 1 | 65L << 36 | 65L << 54;
        top[1] = 384L << 9 | 385L << 27;
        long[] floor = new long[37];
        floor[0] = 62L << 36;
        CompoundTag tag = chunk(top, floor, section(-4, palette(MapColor.DIRT), null),
                section(0, palette(MapColor.WATER), null), section(19, palette(MapColor.GRASS), null));
        SurfaceFile.Tile tile = render(tag);
        check(colour(tile, 0, 0, MapColor.DIRT), "bottom world block is sampled");
        check(pixel(tile, 2, 0) == 0, "zero heightmap offset means empty, not the bottom block");
        check(colour(tile, 4, 0, MapColor.WATER) && (pixel(tile, 4, 0) & 3) == 2,
                "water depth uses the saved floor height relative to the world minimum");
        check(colour(tile, 6, 0, MapColor.WATER), "last entry in a heightmap word keeps its value");
        check(colour(tile, 8, 0, MapColor.GRASS), "entry in the next word reaches the highest buildable Y");
        check(pixel(tile, 10, 0) == 0, "height above the world does not render");

        tag.getCompound("Heightmaps").putLongArray("OCEAN_FLOOR", new long[36]);
        tile = render(tag);
        check(pixel(tile, 4, 0) == 0 && colour(tile, 8, 0, MapColor.GRASS),
                "malformed floor storage only drops water pixels");
        tag.getCompound("Heightmaps").putLongArray("WORLD_SURFACE", new long[38]);
        check(render(tag) == null, "a malformed world surface array contributes no pixels");
    }

    private static void sections() {
        long[] top = new long[37];
        top[1] = 65L << 45;
        top[2] = 65;
        top[4] = 65L << 36;
        ListTag states = palette(MapColor.NONE, MapColor.GRASS);
        while (states.size() < 16) states.add(state(MapColor.byId(16 + states.size())));
        states.add(state(MapColor.WOOL));
        // 17 palette entries means 5 bits and just twelve entries per long, even in the disk palette.
        long[] blocks = new long[342];
        blocks[1] = 16 | 31L << 10;
        CompoundTag tag = chunk(top, new long[37], section(0, states, blocks),
                section(-1, palette(MapColor.STONE), null));
        SurfaceFile.Tile tile = render(tag);
        check(colour(tile, 12, 0, MapColor.WOOL), "first block state in the second packed word is sampled");
        check(pixel(tile, 14, 0) == 0, "out-of-palette index does not expose a deeper block");
        check(colour(tile, 0, 2, MapColor.STONE), "transparent state descends across a section boundary at negative Y");

        long[] twoStates = new long[256];
        twoStates[0] = 1L << 48;
        CompoundTag section = section(0, palette(MapColor.WATER, MapColor.DIRT), twoStates);
        tag = chunk(top, new long[37], section);
        check(colour(render(tag), 12, 0, MapColor.DIRT), "two-state palette uses the four-bit section minimum");
        section.getCompound("block_states").putLongArray("data", new long[255]);
        check(render(tag) == null, "truncated section storage contributes no pixels");
    }

    private static void invalidSections() {
        long[] top = new long[37], floor = new long[37];
        top[0] = 65; // The top block in the north-west column is at Y = 0.
        var grass = section(0, palette(MapColor.GRASS), null);
        var stone = section(-1, palette(MapColor.STONE), null);
        var duplicate = section(0, palette(MapColor.PLANT), null);
        check(render(chunk(top, floor, grass, duplicate, stone)) == null,
                "duplicate section Y invalidates the chunk instead of picking either section");

        var wrongYType = grass.copy();
        wrongYType.putInt("Y", 0);
        check(render(chunk(top, floor, wrongYType, stone)) == null,
                "a section Y with the right numeric value but the wrong tag type invalidates the chunk");

        var singletonWithData = section(0, palette(MapColor.GRASS), new long[256]);
        check(render(chunk(top, floor, singletonWithData, stone)) == null,
                "a one-entry palette with data is malformed, not transparent");

        check(colour(render(chunk(top, floor, stone)), 0, 0, MapColor.STONE),
                "an absent section is air and doesn't hide the first coloured block underneath");
    }

    private static void paletteCaching() {
        long[] top = new long[37], blocks = new long[256];
        top[0] = 65 | 65L << 18 | 65L << 36 | 65L << 54;
        top[1] = 65L << 9 | 65L << 27;
        blocks[0] = 1L << 8 | 2L << 16 | 3L << 24 | 4L << 32 | 5L << 40;

        CompoundTag bare = new CompoundTag();
        bare.putString("Name", "test:block");
        CompoundTag variant = bare.copy();
        CompoundTag properties = new CompoundTag();
        properties.putInt("colour", MapColor.DIRT.id);
        variant.put("Properties", properties);
        ListTag states = new ListTag();
        states.add(bare);
        states.add(bare.copy());
        states.add(variant);
        states.add(variant.copy());
        CompoundTag numericName = new CompoundTag();
        numericName.putInt("Name", MapColor.PLANT.id);
        states.add(numericName);
        CompoundTag otherNumericName = new CompoundTag();
        otherNumericName.putInt("Name", MapColor.WOOL.id);
        states.add(otherNumericName);

        List<CompoundTag> calls = new ArrayList<>();
        SavedSurface reader = new SavedSurface(-64, 320, entry -> {
            calls.add(entry);
            if (entry.contains("Properties")) return MapColor.byId(entry.getCompound("Properties").getInt("colour"));
            int numericColour = entry.getInt("Name");
            return numericColour == 0 ? MapColor.GRASS : MapColor.byId(numericColour);
        });
        CompoundTag chunk = chunk(top, null, section(0, states, blocks));
        SurfaceFile.Tile tile = render(reader, chunk);
        check(colour(tile, 0, 0, MapColor.GRASS) && colour(tile, 2, 0, MapColor.GRASS)
                        && colour(tile, 4, 0, MapColor.DIRT) && colour(tile, 6, 0, MapColor.DIRT),
                "equal bare names and equal full tags share colours without conflating variants");
        check(colour(tile, 8, 0, MapColor.PLANT) && colour(tile, 10, 0, MapColor.WOOL),
                "non-string name tags remain distinct full tags");
        check(calls.size() == 4, "equal entries in different palette slots decode once");

        properties.putInt("colour", MapColor.STONE.id);
        tile = render(reader, chunk);
        check(colour(tile, 4, 0, MapColor.STONE) && colour(tile, 6, 0, MapColor.DIRT) && calls.size() == 5,
                "the full-tag cache owns its keys, including nested properties");
        check(colour(render(new SavedSurface(-64, 320, entry -> MapColor.PLANT), chunk), 0, 0, MapColor.PLANT),
                "decoders do not share cached colours");
    }

    private static void lazyPalette() {
        long[] top = new long[37], blocks = new long[256];
        top[0] = 65 | 65L << 18 | 65L << 36 | 65L << 54;
        blocks[0] = 1L << 16 | 1L << 24;
        ListTag states = palette(MapColor.PLANT, MapColor.NONE, MapColor.WATER);
        CompoundTag chunk = chunk(top, null, section(0, states, blocks),
                section(-1, palette(MapColor.STONE), null));
        List<Integer> calls = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        SavedSurface reader = new SavedSurface(-64, 320, entry -> {
            int id = entry.getInt("colour");
            calls.add(id);
            if (id == MapColor.WATER.id) throw new IllegalStateException("unused entry");
            return id == MapColor.PLANT.id ? null : MapColor.byId(id);
        }, (name, failure) -> warnings.add(name));

        SurfaceFile.Tile tile = render(reader, chunk);
        check(pixel(tile, 0, 0) == 0 && pixel(tile, 2, 0) == 0
                        && colour(tile, 4, 0, MapColor.STONE) && colour(tile, 6, 0, MapColor.STONE),
                "unknown colours stop repeated columns while NONE lets them descend");
        check(calls.equals(List.of(MapColor.PLANT.id, MapColor.NONE.id, MapColor.STONE.id)) && warnings.isEmpty(),
                "each sampled palette index decodes once and the unused entry is never invoked");
        calls.clear();
        render(reader, chunk);
        check(calls.equals(List.of(MapColor.PLANT.id)), "a null colour is retried in another chunk but NONE is cached");
    }

    private static void colourHookFailure() {
        long[] top = new long[37], blocks = new long[256];
        top[0] = 65 | 65L << 18 | 65L << 36 | 65L << 54;
        blocks[0] = 1L << 8 | 2L << 16 | 3L << 24;
        ListTag states = palette(MapColor.DIRT, MapColor.GRASS, MapColor.PLANT, MapColor.WATER);
        for (var state : states) ((CompoundTag)state).putString("Name", "test:block");
        CompoundTag chunk = chunk(top, new long[37], section(0, states, blocks),
                section(-1, palette(MapColor.STONE), null));
        List<String> warnings = new ArrayList<>();
        List<Integer> attempts = new ArrayList<>();
        SavedSurface reader = new SavedSurface(-64, 320, state -> {
            int id = state.getInt("colour");
            attempts.add(id);
            if (id == MapColor.DIRT.id) throw new IllegalStateException("mod colour hook");
            if (id == MapColor.PLANT.id) throw new LinkageError("mod colour dependency");
            if (id == MapColor.WATER.id) throw new IOError(new IOException("mod colour io error"));
            return MapColor.byId(id);
        }, (name, failure) -> warnings.add(name));

        SurfacePixels pixels = new SurfacePixels();
        reader.put(chunk, SLOT, pixels);
        reader.put(chunk, SLOT + 1, pixels);
        SurfaceFile.Tile tile = pixels.finish();
        check(colour(tile, 0, 0, MapColor.STONE) && colour(tile, 4, 0, MapColor.STONE)
                        && colour(tile, 6, 0, MapColor.STONE),
                "a throwing palette entry (including non-VM errors) is transparent and exposes the colour below it");
        check(colour(tile, 2, 0, MapColor.GRASS),
                "other states of the same block remain usable despite the failures");
        check(warnings.equals(List.of("test:block")), "one reader warns only once for a block across states and chunks");
        check(attempts.equals(List.of(MapColor.DIRT.id, MapColor.STONE.id, MapColor.GRASS.id,
                        MapColor.PLANT.id, MapColor.WATER.id, MapColor.DIRT.id, MapColor.PLANT.id, MapColor.WATER.id)),
                "throwing palette entries are retried in the next chunk while successful entries are cached");

        SavedSurface fatal = new SavedSurface(-64, 320, state -> { throw new OutOfMemoryError("fatal vm"); },
                (name, failure) -> {});
        try {
            fatal.put(chunk, SLOT, new SurfacePixels());
            check(false, "a VirtualMachineError other than StackOverflowError must still escape");
        } catch (OutOfMemoryError expected) {
            check("fatal vm".equals(expected.getMessage()), "fatal VirtualMachineError propagates unchanged");
        }
    }

    private static CompoundTag chunk(long[] top, long[] floor, CompoundTag... sections) {
        CompoundTag tag = new CompoundTag();
        CompoundTag heights = new CompoundTag();
        heights.putLongArray("WORLD_SURFACE", top);
        if (floor != null) heights.putLongArray("OCEAN_FLOOR", floor);
        tag.put("Heightmaps", heights);
        ListTag list = new ListTag();
        for (CompoundTag section : sections) list.add(section);
        tag.put("sections", list);
        return tag;
    }

    private static CompoundTag section(int sectionY, ListTag palette, long[] blocks) {
        CompoundTag section = new CompoundTag();
        section.putByte("Y", (byte) sectionY);
        CompoundTag states = new CompoundTag();
        states.put("palette", palette);
        if (blocks != null) states.putLongArray("data", blocks);
        section.put("block_states", states);
        return section;
    }

    private static CompoundTag state(MapColor colour) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("colour", colour.id);
        return tag;
    }

    private static ListTag palette(MapColor... colours) {
        ListTag entries = new ListTag();
        for (MapColor colour : colours) entries.add(state(colour));
        return entries;
    }

    private static SurfaceFile.Tile render(CompoundTag tag) {
        return render(DECODER, tag);
    }

    private static SurfaceFile.Tile render(SavedSurface reader, CompoundTag tag) {
        SurfacePixels pixels = new SurfacePixels();
        reader.put(tag, SLOT, pixels);
        return pixels.finish();
    }

    private static int pixel(SurfaceFile.Tile tile, int chunkX, int chunkZ) {
        if (tile == null) return 0;
        return tile.pixels()[(3 * 8 + chunkZ / 2) * 256 + 11 * 8 + chunkX / 2] & 255;
    }

    private static boolean colour(SurfaceFile.Tile tile, int x, int z, MapColor colour) {
        int slot = pixel(tile, x, z) >>> 2;
        return slot != 0 && tile.colours().get(slot - 1).rgb() == colour.col;
    }
}
