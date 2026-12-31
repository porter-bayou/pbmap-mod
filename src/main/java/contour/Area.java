package contour;

import java.util.ArrayList;
import java.util.List;

/** An inclusive rectangle of chunks. Uses nothing of the game, so the lab's agent compiles it too. */
public record Area(int x1, int z1, int x2, int z2) {
    /** Side, in chunks, of the tiles an area is worked through in. */
    public static final int TILE = 16;

    public Area {
        if (x1 > x2 || z1 > z2) throw new IllegalArgumentException("empty area " + x1 + "," + z1 + "," + x2 + "," + z2);
    }

    /** From {@code x1,z1,x2,z2}. */
    public static Area parse(String text) {
        String[] parts = text.trim().split(",");
        if (parts.length != 4) throw new IllegalArgumentException("an area is x1,z1,x2,z2: " + text);
        return new Area(Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim()),
                Integer.parseInt(parts[2].trim()), Integer.parseInt(parts[3].trim()));
    }

    public long chunks() { return (long)(x2 - x1 + 1) * (z2 - z1 + 1); }

    /** Whether the rectangle, inclusive, lies inside the area. */
    public boolean covers(int chunkX1, int chunkZ1, int chunkX2, int chunkZ2) {
        return chunkX1 >= x1 && chunkZ1 >= z1 && chunkX2 <= x2 && chunkZ2 <= z2;
    }

    /** The area cut into tiles of at most {@link #TILE} chunks a side, row by row from its low corner. */
    public List<Area> tiles() {
        List<Area> tiles = new ArrayList<>();
        for (int z = z1; z <= z2; z += TILE) {
            for (int x = x1; x <= x2; x += TILE) {
                tiles.add(new Area(x, z, Math.min(x2, x + TILE - 1), Math.min(z2, z + TILE - 1)));
            }
        }
        return tiles;
    }

    @Override
    public String toString() { return x1 + "," + z1 + "," + x2 + "," + z2; }
}
