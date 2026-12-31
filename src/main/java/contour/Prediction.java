package contour;

import java.util.StringJoiner;
import contour.structure.Candidate;
import contour.structure.Layout;

/**
 * A structure in the save (including a write queued by the game), or one predicted for undecided land.
 * A saved start is not a prediction about how the game will decide: only its block count can make it empty.
 *
 * @param structure the structure's registry name
 * @param blocks    blocks and entities its pieces are certain to put into the world, when that can be read off
 *                  without building it; -1 when it cannot
 * @param saved     read from chunk storage, never from the world's live chunks
 * @param tie       the biome at one of its tests has more than one answer, and not every answer lays it out
 * @param exempt    the first-come rule never drops this structure
 * @param meets     its footprint meets another candidate's, so the first-come rule may drop either
 * @param edge      it is so near the border of the predicted area that a candidate starting outside could meet it
 * @param gatekeeper which built-in Gatekeeper the save has for this portal, or 0
 */
public record Prediction(int chunkX, int chunkZ, String structure, Layout layout, int blocks, boolean saved,
                         boolean tie, boolean exempt, boolean meets, boolean edge, int gatekeeper) {
    /** What comes before the number in the reasons of a saved portal with a known Gatekeeper. */
    public static final String GATEKEEPER = "saved,gatekeeper=";
    public enum State {
        /** It will be there. */
        SURE,
        /** It may be there: generation order or a tied biome decides. */
        POSSIBLE,
        /** The game records it, and it builds nothing. */
        EMPTY;

        public static State of(int blocks, boolean saved, boolean tie, boolean exempt, boolean meets, boolean edge) {
            if (blocks == 0) return EMPTY;
            return !saved && (tie || !exempt && (meets || edge)) ? POSSIBLE : SURE;
        }
    }

    public static Prediction of(Candidate candidate, boolean exempt, boolean meets, boolean edge) {
        boolean saved = candidate.saved();
        return new Prediction(candidate.chunkX(), candidate.chunkZ(), candidate.structure(), candidate.layout(),
                candidate.blocks(), saved, !saved && candidate.tied(), !saved && exempt, !saved && meets, !saved && edge,
                candidate.gatekeeper());
    }

    public State state() { return State.of(blocks, saved, tie, exempt, meets, edge); }

    /** Why: a subset of empty, saved, tie, exempt, meets, edge, in that order; {@code -} for none. */
    public String reasons() {
        if (gatekeeper != 0) return GATEKEEPER + gatekeeper;
        if (saved) return blocks == 0 ? "empty,saved" : "saved";
        StringJoiner reasons = new StringJoiner(",");
        if (blocks == 0) reasons.add("empty");
        if (tie) reasons.add("tie");
        if (exempt) reasons.add("exempt");
        if (meets) reasons.add("meets");
        if (edge) reasons.add("edge");
        return reasons.length() == 0 ? "-" : reasons.toString();
    }
}
