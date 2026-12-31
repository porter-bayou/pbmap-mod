package contour.map;

import com.mojang.logging.LogUtils;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.util.Mth;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;
import org.slf4j.Logger;

/** Decodes only saved surface columns. Malformed map data never changes the chunk's full status. */
final class SavedSurface {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int SECTION_SIDE = 16;
    private static final int COLUMNS = SECTION_SIDE * SECTION_SIDE;
    private static final int BLOCKS = COLUMNS * SECTION_SIDE;
    private static final int PIXELS_PER_CHUNK = SECTION_SIDE / 2;
    private static final int COLOUR_CACHE_SIZE = 4096;

    private final int minY;
    private final int height;
    private final int heightBits;
    private final int firstSection;
    private final int sectionCount;
    private final Function<CompoundTag, MapColor> mapColour;
    private final BiConsumer<String, Throwable> reportColourFailure;
    private final ColourCache<String> namedColours = new ColourCache<>();
    private final ColourCache<CompoundTag> stateColours = new ColourCache<>();
    private Set<String> warnedBlocks;

    SavedSurface(int minY, int maxY, Function<CompoundTag, MapColor> mapColour) {
        this(minY, maxY, mapColour, (name, failure) ->
                LOGGER.warn("Could not read map colour for {} ({}); skipping the palette entry",
                        name, failure.getClass().getSimpleName()));
    }

    SavedSurface(int minY, int maxY, Function<CompoundTag, MapColor> mapColour,
                 BiConsumer<String, Throwable> reportColourFailure) {
        this.minY = minY;
        height = maxY - minY;
        heightBits = Mth.ceillog2(height + 1);
        firstSection = minY >> 4;
        sectionCount = ((maxY - 1) >> 4) - firstSection + 1;
        this.mapColour = mapColour;
        this.reportColourFailure = reportColourFailure;
    }

    static boolean counts(CompoundTag tag, int currentVersion) {
        return tag.get("DataVersion") instanceof IntTag version && version.getAsInt() == currentVersion
                && tag.get("Status") instanceof StringTag status && status.getAsString().equals("minecraft:full");
    }

    static MapColor mapColour(CompoundTag tag) {
        BlockState state = BlockState.CODEC.parse(NbtOps.INSTANCE, tag).result().orElse(null);
        return state == null ? null : state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
    }

    void put(CompoundTag chunk, int slot, SurfacePixels pixels) {
        if (!(chunk.get("Heightmaps") instanceof CompoundTag heights)
                || !(chunk.get("sections") instanceof ListTag sections)) return;
        Packed top = Packed.read(heights.get("WORLD_SURFACE"), COLUMNS, heightBits);
        if (top == null) return;
        Packed floor = Packed.read(heights.get("OCEAN_FLOOR"), COLUMNS, heightBits);
        CompoundTag[] saved = new CompoundTag[sectionCount];
        for (Tag entry : sections) {
            // Without a unique section Y there is no reliable way to locate the saved states.
            if (!(entry instanceof CompoundTag section) || !(section.get("Y") instanceof ByteTag sectionY)) return;
            int index = sectionY.getAsByte() - firstSection;
            if (index < 0 || index >= sectionCount) continue; // The game's outer light-only sections.
            if (saved[index] != null) return;
            saved[index] = section;
        }
        Section[] decoded = new Section[sectionCount];
        int px = (slot % TilePos.CHUNKS) * PIXELS_PER_CHUNK;
        int pz = (slot / TilePos.CHUNKS) * PIXELS_PER_CHUNK;
        for (int z = 0; z < SECTION_SIDE; z += 2) {
            for (int x = 0; x < SECTION_SIDE; x += 2) {
                int column = z * SECTION_SIDE + x;
                int topOffset = top.get(column);
                if (topOffset == 0 || topOffset > height) continue;
                putColumn(saved, decoded, floor, column, minY + topOffset - 1, px + x / 2, pz + z / 2, pixels);
            }
        }
    }

    private void putColumn(CompoundTag[] saved, Section[] decoded, Packed floor, int column, int y,
                           int px, int pz, SurfacePixels pixels) {
        while (y >= minY) {
            int index = (y >> 4) - firstSection;
            int bottom = y & ~(SECTION_SIDE - 1);
            if (saved[index] != null) {
                Section section = decoded[index];
                if (section == null) decoded[index] = section = readSection(saved[index].get("block_states"));
                if (section != Section.AIR) {
                    int lower = Math.max(bottom, minY);
                    for (; y >= lower; y--) {
                        MapColor colour = section.colour((y - bottom) * COLUMNS + column, this);
                        // Do not look through unknown states for a deeper colour. Only this column is lost.
                        if (colour == null) return;
                        if (colour.id == MapColor.NONE.id) continue;
                        int oceanFloor = minY;
                        if (colour.id == MapColor.WATER.id) {
                            // Missing or invalid ocean-floor data only makes water columns transparent.
                            if (floor == null) return;
                            int offset = floor.get(column);
                            if (offset > height) return;
                            oceanFloor += offset;
                        }
                        pixels.put(px, pz, y, colour, oceanFloor);
                        return;
                    }
                }
            }
            y = bottom - 1;
        }
    }

    private Section readSection(Tag raw) {
        // Like the chunk reader, absent sections or absent block states are air; malformed data isn't air.
        if (raw == null) return Section.AIR;
        if (!(raw instanceof CompoundTag states) || !(states.get("palette") instanceof ListTag palette)
                || palette.getElementType() != Tag.TAG_COMPOUND || palette.isEmpty() || palette.size() > BLOCKS) {
            return Section.BROKEN;
        }
        int size = palette.size();
        Tag packed = states.get("data");
        if (size == 1) {
            if (packed != null) return Section.BROKEN;
            MapColor colour = paletteColour((CompoundTag) palette.get(0));
            return colour != null && colour.id == MapColor.NONE.id
                    ? Section.AIR : new Section(new Object[]{colour}, null, null);
        }
        Packed data = Packed.read(packed, BLOCKS, Math.max(4, Mth.ceillog2(size)));
        if (data == null) return Section.BROKEN;
        Object[] colours = new Object[size];
        Arrays.fill(colours, Section.UNRESOLVED);
        return new Section(colours, data, palette);
    }

    private MapColor paletteColour(CompoundTag entry) {
        String key = entry.size() == 1 && entry.get("Name") instanceof StringTag name ? name.getAsString() : null;
        MapColor colour = key == null ? stateColours.get(entry) : namedColours.get(key);
        if (colour != null) return colour;
        try {
            colour = mapColour.apply(entry);
        } catch (Throwable failure) {
            if (failure instanceof VirtualMachineError fatal && !(fatal instanceof StackOverflowError)) throw fatal;
            String name = entry.getString("Name");
            if (name.isEmpty()) name = "<unnamed block>";
            if (warnedBlocks == null) warnedBlocks = new HashSet<>();
            if (warnedBlocks.add(name)) reportColourFailure.accept(name, failure);
            return MapColor.NONE;
        }
        if (colour != null) {
            if (key == null) stateColours.put(entry.copy(), colour);
            else namedColours.put(key, colour);
        }
        return colour;
    }

    private static final class ColourCache<K> extends LinkedHashMap<K, MapColor> {
        private static final long serialVersionUID = 1L;

        private ColourCache() {
            super(16, 0.75f, true);
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<K, MapColor> eldest) {
            return size() > COLOUR_CACHE_SIZE;
        }
    }

    private record Section(Object[] colours, Packed data, ListTag palette) {
        private static final Object UNRESOLVED = new Object();
        private static final Section AIR = new Section(new Object[]{MapColor.NONE}, null, null);
        private static final Section BROKEN = new Section(new Object[0], null, null);

        MapColor colour(int at, SavedSurface surface) {
            int index = data == null ? 0 : data.get(at);
            if (index >= colours.length) return null;
            Object colour = colours[index];
            if (colour == UNRESOLVED) colours[index] = colour = surface.paletteColour((CompoundTag) palette.get(index));
            return (MapColor) colour;
        }
    }

    /** Both saved arrays start a new long rather than splitting an entry across words. */
    private record Packed(long[] words, int bits, int perWord, int mask) {
        static Packed read(Tag tag, int entries, int bits) {
            if (!(tag instanceof LongArrayTag array)) return null;
            int perWord = Long.SIZE / bits;
            long[] words = array.getAsLongArray();
            if (words.length != (entries + perWord - 1) / perWord) return null;
            return new Packed(words, bits, perWord, (1 << bits) - 1);
        }

        int get(int at) {
            return (int) (words[at / perWord] >>> ((at % perWord) * bits)) & mask;
        }
    }
}
