package contour.structure;

/**
 * One saved start, or one the game could lay out in a chunk.
 *
 * @param structure the structure's registry name
 * @param tied      a biome lookup on the way had more than one answer, and not every answer lays this start out
 * @param saved     the start is in the game's chunk storage, not laid out by the predictor
 * @param blocks    what {@link Contents} counts, or -1
 * @param gatekeeper which built-in Gatekeeper the save has for this portal, or 0
 */
public record Candidate(int chunkX, int chunkZ, String structure, Layout layout, boolean tied, boolean saved, int blocks,
                        int gatekeeper) {
    public Candidate(int chunkX, int chunkZ, String structure, Layout layout, boolean tied, boolean saved, int blocks) {
        this(chunkX, chunkZ, structure, layout, tied, saved, blocks, 0);
    }

    public Candidate withGatekeeper(int id) {
        return new Candidate(chunkX, chunkZ, structure, layout, tied, saved, blocks, id);
    }
}
