package contour;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Which terrain answers a prediction reuses between the chunks one thread predicts. Each mode is described at
 * {@link contour.terrain.HeightShare}. {@code lazy} is the staging margin in blocks, or -1 for none. {@code audit}
 * also computes everything the game's way and counts the differences.
 */
public record PredictionOptions(boolean exact, boolean columns, boolean corners, int lazy, boolean surface, boolean cells,
                                boolean reuse, boolean climate, boolean audit) {
    public static final PredictionOptions NONE = new PredictionOptions(false, false, false, -1, false, false, false, false, false);
    private static final int LAZY_MARGIN = 24;
    private static final Pattern LAZY_MODE = Pattern.compile("lazy[0-9]*");
    /**
     * Every kind of reuse, as the map runs it. On All the Mods 10 the audit found no answer that differed from
     * the game's own; {@code climate} in particular rests on that pack.
     */
    public static final PredictionOptions FULL = parse("exact+corners+surface+cells+columns+lazy8+climate+reuse");

    public PredictionOptions {
        if (lazy >= 0 && !corners) throw new IllegalArgumentException("lazy stages the corner columns, so it needs corners");
        if (audit && !(exact || columns || corners || surface || cells || reuse || climate)) {
            throw new IllegalArgumentException("audit checks what is reused, so it needs a mode that reuses");
        }
    }

    /** From {@code none}, or modes joined by {@code +}: exact, columns, corners, lazy or lazyN, surface, cells, reuse, climate, audit. */
    public static PredictionOptions parse(String text) {
        if (text.trim().equals("none")) return NONE;
        boolean exact = false, columns = false, corners = false, surface = false, cells = false, reuse = false;
        boolean climate = false, audit = false;
        int lazy = -1;
        for (String mode : text.trim().split("\\+")) {
            switch (mode) {
                case "exact" -> exact = true;
                case "columns" -> columns = true;
                case "corners" -> corners = true;
                case "surface" -> surface = true;
                case "cells" -> cells = true;
                case "reuse" -> reuse = true;
                case "climate" -> climate = true;
                case "audit" -> audit = true;
                default -> {
                    if (!LAZY_MODE.matcher(mode).matches()) throw new IllegalArgumentException("unknown prediction mode: " + mode);
                    lazy = mode.length() == 4 ? LAZY_MARGIN : Integer.parseInt(mode.substring(4));
                }
            }
        }
        return new PredictionOptions(exact, columns, corners, lazy, surface, cells, reuse, climate, audit);
    }

    /** Whether anything is reused at all. */
    public boolean sharing() { return exact || columns || corners || surface || cells || reuse || climate; }

    /** The form {@link #parse} reads. */
    @Override
    public String toString() {
        List<String> modes = new ArrayList<>();
        if (exact) modes.add("exact");
        if (corners) modes.add("corners");
        if (surface) modes.add("surface");
        if (cells) modes.add("cells");
        if (columns) modes.add("columns");
        if (lazy >= 0) modes.add("lazy" + lazy);
        if (climate) modes.add("climate");
        if (reuse) modes.add("reuse");
        if (audit) modes.add("audit");
        return modes.isEmpty() ? "none" : String.join("+", modes);
    }
}
