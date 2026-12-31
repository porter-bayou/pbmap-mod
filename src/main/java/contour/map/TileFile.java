package contour.map;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import contour.Prediction;
import contour.structure.Candidate;
import contour.structure.Layout;

/**
 * The text of a tile's file: a header, a {@code #saved} bitmap if any chunks came from chunk storage, then
 * one row per start. Each row has 20 tab-separated fields: chunk x and z, structure name, box (x1 y1 z1 x2 y2 z2),
 * piece count, box around the pieces alone, piece checksum, state, reasons and certain block count (-1 when
 * unknown). The bitmap distinguishes saved starts (including decided chunks with no starts) from predictions.
 * A saved portal with a known Gatekeeper has the reasons {@code saved,gatekeeper=N}.
 */
public final class TileFile {
    static final String HEADER = "#contour-tile 1";
    private static final int FIELDS = 20;
    private static final String SAVED = "#saved ";
    private static final int BITMAP_BYTES = TilePos.SLOTS / Byte.SIZE;
    private static final HexFormat HEX = HexFormat.of();
    private static final List<String> REASONS = List.of("empty", "saved", "tie", "exempt", "meets", "edge");
    private static final Pins IGNORE_PINS = (name, state, pieces) -> {};

    private TileFile() {}

    /** Appends a start's fields, with no line end. */
    public static StringBuilder row(StringBuilder out, Prediction prediction) {
        out.append(prediction.chunkX()).append('\t').append(prediction.chunkZ()).append('\t').append(prediction.structure());
        box(out, prediction.layout().box()).append('\t').append(prediction.layout().pieces());
        return box(out, prediction.layout().pieceBox()).append('\t').append(prediction.layout().checksum())
                .append('\t').append(prediction.state().name().toLowerCase(Locale.ROOT)).append('\t').append(prediction.reasons())
                .append('\t').append(prediction.blocks());
    }

    private static StringBuilder box(StringBuilder out, BoundingBox box) {
        return out.append('\t').append(box.minX()).append('\t').append(box.minY()).append('\t').append(box.minZ())
                .append('\t').append(box.maxX()).append('\t').append(box.maxY()).append('\t').append(box.maxZ());
    }

    static String text(BitSet decided, List<Prediction> predictions) {
        StringBuilder text = new StringBuilder(HEADER).append('\n');
        if (!decided.isEmpty()) {
            byte[] bytes = decided.toByteArray();
            text.append(SAVED);
            HEX.formatHex(text, bytes.length == BITMAP_BYTES ? bytes : Arrays.copyOf(bytes, BITMAP_BYTES));
            text.append('\n');
        }
        for (Prediction prediction : predictions) row(text, prediction).append('\n');
        return text.toString();
    }

    /**
     * The candidates and bitmap, or null when the text is not a file of this tile. Saved rows must agree with
     * the bitmap and their fixed verdict. Predicted verdicts are worked out again; only the tie is retained.
     */
    static TileLand read(String text, TilePos tile) { return parse(text, tile, null); }

    @FunctionalInterface
    interface Pins {
        void add(String name, Prediction.State state, BoundingBox pieces);
    }

    /** Delivers the verdict on disk, without rebuilding or rejudging its layouts. Discard the projection on failure. */
    static boolean pins(String text, TilePos tile, Pins pins) {
        return text != null && parse(text, tile, pins) != null;
    }

    static boolean valid(String text, TilePos tile) { return pins(text, tile, IGNORE_PINS); }

    private static TileLand parse(String text, TilePos tile, Pins pins) {
        if (!text.endsWith("\n")) return null;
        String[] lines = text.split("\n", -1);
        if (!lines[0].equals(HEADER)) return null;
        int first = 1;
        BitSet decided = new BitSet();
        if (lines[first].startsWith(SAVED)) {
            decided = bitmap(lines[first++]);
            if (decided == null) return null;
        }
        List<Candidate> candidates = pins == null ? new ArrayList<>(lines.length - first - 1) : null;
        try {
            for (int i = first; i < lines.length - 1; i++) {
                if (!row(lines[i], tile, decided, candidates, pins)) return null;
            }
        } catch (NumberFormatException malformed) {
            return null;
        }
        return pins == null ? new TileLand(decided, candidates) : TileLand.EMPTY;
    }

    private static BitSet bitmap(String line) {
        if (line.length() != SAVED.length() + BITMAP_BYTES * 2) return null;
        for (int i = SAVED.length(); i < line.length(); i++) {
            char digit = line.charAt(i);
            if (!(digit >= '0' && digit <= '9') && !(digit >= 'a' && digit <= 'f')) return null;
        }
        BitSet bits = BitSet.valueOf(HEX.parseHex(line, SAVED.length(), line.length()));
        return bits.isEmpty() ? null : bits;
    }

    private static boolean row(String line, TilePos tile, BitSet decided, List<Candidate> candidates, Pins pins) {
        String[] fields = line.split("\t", -1);
        if (fields.length != FIELDS || ResourceLocation.tryParse(fields[2]) == null) return false;
        int chunkX = Integer.parseInt(fields[0]), chunkZ = Integer.parseInt(fields[1]);
        if (!TilePos.ofChunk(chunkX, chunkZ).equals(tile)) return false;
        BoundingBox box = box(fields, 3), pieceBox = box(fields, 10);
        int pieces = Integer.parseInt(fields[9]), blocks = Integer.parseInt(fields[19]);
        long checksum = Long.parseLong(fields[16]);
        Prediction.State state = switch (fields[17]) {
            case "sure" -> Prediction.State.SURE;
            case "possible" -> Prediction.State.POSSIBLE;
            case "empty" -> Prediction.State.EMPTY;
            default -> null;
        };
        if (box == null || pieceBox == null || blocks < -1 || state == null) return false;
        boolean saved = decided.get(TilePos.slot(chunkX, chunkZ));
        String why = fields[18];
        int gatekeeper = 0;
        if (why.startsWith(Prediction.GATEKEEPER)) {
            gatekeeper = Integer.parseInt(why.substring(Prediction.GATEKEEPER.length()));
            if (!Gatekeepers.valid(fields[2], gatekeeper) || !why.equals(Prediction.GATEKEEPER + gatekeeper)) return false;
            why = "saved";
        }
        String[] reasons = why.equals("-") ? new String[0] : why.split(",", -1);
        int previous = -1;
        boolean tied = false;
        for (String reason : reasons) {
            int order = REASONS.indexOf(reason);
            if (order <= previous || !saved && reason.equals("saved")) return false;
            previous = order;
            tied |= reason.equals("tie");
        }
        if (saved && !(blocks == 0 ? state == Prediction.State.EMPTY && why.equals("empty,saved")
                : state == Prediction.State.SURE && why.equals("saved"))) return false;
        if (candidates != null) {
            candidates.add(new Candidate(chunkX, chunkZ, fields[2], new Layout(box, pieceBox, pieces, checksum),
                    tied, saved, blocks, gatekeeper));
        }
        if (pins != null) pins.add(fields[2], state, pieceBox);
        return true;
    }

    private static BoundingBox box(String[] fields, int from) {
        int x1 = Integer.parseInt(fields[from]), y1 = Integer.parseInt(fields[from + 1]), z1 = Integer.parseInt(fields[from + 2]);
        int x2 = Integer.parseInt(fields[from + 3]), y2 = Integer.parseInt(fields[from + 4]), z2 = Integer.parseInt(fields[from + 5]);
        return x1 <= x2 && y1 <= y2 && z1 <= z2 ? new BoundingBox(x1, y1, z1, x2, y2, z2) : null;
    }
}
