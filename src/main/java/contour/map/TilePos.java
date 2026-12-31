package contour.map;

import contour.Area;

/**
 * A map tile: 32 by 32 chunks on the overworld's region grid. A tile holds saved starts where chunk storage
 * has decided them and predictions elsewhere, regardless of what chunks are live in memory.
 */
public record TilePos(int x, int z) {
    private static final int SHIFT = 5;
    /** Side of a tile, in chunks. */
    public static final int CHUNKS = 1 << SHIFT;
    static final int BLOCKS = CHUNKS * 16, SLOTS = CHUNKS * CHUNKS;

    public static TilePos ofChunk(int chunkX, int chunkZ) { return new TilePos(chunkX >> SHIFT, chunkZ >> SHIFT); }

    /** The tile a file of the map is named for, or null when the name is not a tile's. */
    static TilePos ofFile(String name) {
        if (!name.endsWith(".tsv")) return null;
        int dot = name.indexOf('.');
        int x = coordinate(name, 0, dot);
        int z = coordinate(name, dot + 1, name.length() - 4);
        return x == Integer.MIN_VALUE || z == Integer.MIN_VALUE ? null : new TilePos(x, z);
    }

    private static int coordinate(String name, int start, int end) {
        if (start >= end) return Integer.MIN_VALUE;
        boolean negative = name.charAt(start) == '-';
        if (negative) start++;
        if (start == end || end - start > 6) return Integer.MIN_VALUE;
        if (name.charAt(start) == '0') return !negative && end == start + 1 ? 0 : Integer.MIN_VALUE;
        int value = 0;
        for (int i = start; i < end; i++) {
            int digit = name.charAt(i) - '0';
            if (digit < 0 || digit > 9) return Integer.MIN_VALUE;
            value = value * 10 + digit;
        }
        return negative ? -value : value;
    }

    String file() { return x + "." + z + ".tsv"; }

    String regionFile() { return "r." + x + "." + z + ".mca"; }

    /** The bit for a chunk, in the region file's order. */
    static int slot(int chunkX, int chunkZ) {
        return (chunkX & (CHUNKS - 1)) + CHUNKS * (chunkZ & (CHUNKS - 1));
    }

    public Area area() {
        return new Area(x << SHIFT, z << SHIFT, (x << SHIFT) + CHUNKS - 1, (z << SHIFT) + CHUNKS - 1);
    }
}
