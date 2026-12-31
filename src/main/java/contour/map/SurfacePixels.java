package contour.map;

import static contour.map.SurfaceFile.MAX_COLOURS;
import static contour.map.SurfaceFile.PIXELS;
import static contour.map.SurfaceFile.SIDE;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.level.material.MapColor;

/** First coloured blocks, buffered because chunks need not arrive in pixel row order. */
public final class SurfacePixels {
    private byte[] ids;
    private int[] heights;
    private byte[] waterDepths;

    public void put(int px, int pz, int y, MapColor colour, int oceanFloor) {
        int i = pz * SIDE + px, id = colour.id;
        if (ids == null) {
            if (id == MapColor.NONE.id) return;
            ids = new byte[PIXELS];
            heights = new int[PIXELS];
        }
        ids[i] = (byte)id;
        heights[i] = y;
        if (id == MapColor.WATER.id) {
            if (waterDepths == null) waterDepths = new byte[PIXELS];
            long depth = (long)y - oceanFloor + 1;
            // Depths of 10 or more always get water shade 0.
            waterDepths[i] = (byte)Math.clamp(depth, 1, 10);
        }
    }

    /** The shaded tile, or null when every pixel is transparent. */
    public SurfaceFile.Tile finish() {
        if (ids == null) return null;
        long used = 0;
        for (byte id : ids) used |= 1L << id;
        used &= ~1L; // NONE is transparent, not a palette entry.
        if (used == 0) return null;

        List<SurfaceFile.Colour> colours = new ArrayList<>(Long.bitCount(used));
        byte[] indices = new byte[MAX_COLOURS + 1];
        while (used != 0) {
            int id = Long.numberOfTrailingZeros(used);
            colours.add(paletteEntry(id, MapColor.byId(id).col));
            indices[id] = (byte)colours.size();
            used &= used - 1;
        }

        byte[] pixels = new byte[PIXELS];
        for (int z = 0, i = 0; z < SIDE; z++) {
            for (int x = 0; x < SIDE; x++, i++) {
                int id = ids[i];
                if (id == 0) continue;
                int parity = (x + z) & 1; // A tile origin is an even number of pixels on each axis.
                int shade;
                // Work in tenths so exact thresholds stay in the middle band.
                if (id == MapColor.WATER.id) {
                    int d = waterDepths[i] + parity * 2;
                    shade = d < 5 ? 2 : d > 9 ? 0 : 1;
                } else {
                    int y = heights[i];
                    int north = z > 0 && ids[i - SIDE] != 0 ? heights[i - SIDE] : y;
                    long d = ((long)y - north) * 8 + parity * 4 - 2;
                    shade = d > 6 ? 2 : d < -6 ? 0 : 1;
                }
                pixels[i] = (byte)(indices[id] * 4 + shade);
            }
        }
        return new SurfaceFile.Tile(List.copyOf(colours), pixels);
    }

    /** The game's map protocol identifies colours by ID, even if a mod replaces the table entry. */
    static SurfaceFile.Colour paletteEntry(int id, int rgb) {
        int kind = id == MapColor.GRASS.id ? 1 : id == MapColor.PLANT.id ? 2 : id == MapColor.WATER.id ? 3 : 0;
        return new SurfaceFile.Colour(kind, rgb);
    }
}
