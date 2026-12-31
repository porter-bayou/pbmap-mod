package contour.map;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.DataFormatException;

/** PBSF v1: a map colour palette and one zlib stream of row-major pixels. */
public final class SurfaceFile {
    public record Colour(int kind, int rgb) {}
    public record Tile(List<Colour> colours, byte[] pixels) {}

    static final int SIDE = 256, PIXELS = SIDE * SIDE, MAX_COLOURS = 63;
    private static final int MAGIC = 0x50425346; // PBSF
    private static final int VERSION = 1, BLOCKS_PER_PIXEL = 2, HEADER_BYTES = 10;

    private SurfaceFile() {}

    public static byte[] bytes(Tile tile) throws IOException {
        int count = tile.colours().size();
        if (count == 0 || count > MAX_COLOURS || tile.pixels().length != PIXELS) {
            throw new IOException("invalid surface tile dimensions");
        }
        if (!validPixels(tile.pixels(), count)) throw new IOException("invalid surface palette indices");
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(16 << 10);
        DataOutputStream out = new DataOutputStream(buffer);
        out.writeInt(MAGIC);
        out.writeByte(VERSION);
        out.writeByte(0);
        out.writeShort(SIDE);
        out.writeByte(BLOCKS_PER_PIXEL);
        out.writeByte(count);
        for (Colour colour : tile.colours()) {
            if (colour.kind() < 0 || colour.kind() > 3 || (colour.rgb() & ~0xFFFFFF) != 0) {
                throw new IOException("invalid surface palette colour");
            }
            out.writeInt(colour.kind() << 24 | colour.rgb());
        }
        return TerrainFile.finishZlib(buffer, tile.pixels(), "surface tile is too large to keep");
    }

    /** Returns null unless the complete file is a valid surface tile. */
    public static Tile read(byte[] bytes) {
        if (bytes.length < HEADER_BYTES || bytes.length > MapStore.MOST_TILE_BYTES) return null;
        ByteBuffer in = ByteBuffer.wrap(bytes);
        if (in.getInt() != MAGIC || in.get() != VERSION || in.get() != 0
                || in.getShort() != SIDE || in.get() != BLOCKS_PER_PIXEL) return null;
        int count = Byte.toUnsignedInt(in.get());
        if (count == 0 || count > MAX_COLOURS || in.remaining() <= (count + 1) * Integer.BYTES) return null;
        List<Colour> colours = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int entry = in.getInt(), kind = entry >>> 24;
            if (kind > 3) return null;
            colours.add(new Colour(kind, entry & 0xFFFFFF));
        }
        int length = in.getInt();
        if (length != in.remaining()) return null;
        try {
            byte[] pixels = TerrainFile.inflateExact(bytes, in.position(), length, PIXELS);
            return pixels != null && validPixels(pixels, count) ? new Tile(List.copyOf(colours), pixels) : null;
        } catch (DataFormatException malformed) {
            return null;
        }
    }

    private static boolean validPixels(byte[] pixels, int count) {
        long used = 0;
        for (byte pixel : pixels) {
            if (pixel == 0) continue;
            int index = Byte.toUnsignedInt(pixel) >>> 2;
            if (index == 0 || index > count) return false;
            used |= 1L << index;
        }
        return Long.bitCount(used) == count;
    }
}
