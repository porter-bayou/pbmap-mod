package contour.placement;

/**
 * The space the first-come rule holds for a structure: the chunk columns its box crosses and its height range,
 * all inclusive (Overlapless's {@code StructureBounds}).
 */
public record Footprint(int chunkX1, int chunkZ1, int chunkX2, int chunkZ2, int y1, int y2) {
    /** Of a box in blocks. */
    public static Footprint of(int x1, int y1, int z1, int x2, int y2, int z2) {
        return new Footprint(x1 >> 4, z1 >> 4, x2 >> 4, z2 >> 4, y1, y2);
    }

    public boolean meets(Footprint other) {
        return chunkX1 <= other.chunkX2 && other.chunkX1 <= chunkX2 && chunkZ1 <= other.chunkZ2 && other.chunkZ1 <= chunkZ2
                && y1 <= other.y2 && other.y1 <= y2;
    }

    /** How far, in chunks, it reaches from a chunk: the most over the four sides. */
    public int reach(int chunkX, int chunkZ) {
        return Math.max(Math.max(chunkX - chunkX1, chunkX2 - chunkX), Math.max(chunkZ - chunkZ1, chunkZ2 - chunkZ));
    }
}
