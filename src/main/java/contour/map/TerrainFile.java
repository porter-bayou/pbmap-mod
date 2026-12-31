package contour.map;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import net.minecraft.resources.ResourceLocation;
import contour.terrain.BiomeColours;
import contour.terrain.TerrainSampler;
import contour.terrain.TerrainTile;

/** PBTR v1: a first-seen biome palette, then one zlib stream with height deltas and biome indices. */
final class TerrainFile {
    private static final int MAGIC = 0x50425452; // PBTR
    private static final int VERSION = 1;
    private static final int HEIGHT_SIZE = TerrainSampler.HEIGHT_SIZE, BIOME_SIZE = TerrainSampler.SIZE;
    private static final int HEIGHTS = HEIGHT_SIZE * HEIGHT_SIZE, BIOMES = BIOME_SIZE * BIOME_SIZE;

    private TerrainFile() {}

    static byte[] bytes(TerrainTile tile) throws IOException {
        int count = tile.biomes().size();
        if (count == 0 || count > 65535 || tile.floor().length != HEIGHTS || tile.biome().length != BIOMES
                || !fitsShort(tile.sea()) || !fitsShort(tile.minY())) throw new IOException("invalid terrain tile dimensions");
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(8 << 10);
        DataOutputStream out = new DataOutputStream(buffer);
        out.writeInt(MAGIC);
        out.writeByte(VERSION);
        out.writeByte(0);
        out.writeShort(tile.sea());
        out.writeShort(tile.minY());
        out.writeShort(HEIGHT_SIZE);
        out.writeShort(BIOME_SIZE);
        out.writeShort(count);
        for (var entry : tile.biomes()) {
            byte[] name = entry.name().getBytes(StandardCharsets.UTF_8);
            if (name.length > 255 || !biomeName(entry.name())) throw new IOException("invalid terrain biome name");
            out.writeByte(name.length);
            out.write(name);
            writeColour(out, entry.land());
            writeColour(out, entry.water());
        }
        boolean wide = count > 256;
        ByteBuffer body = ByteBuffer.allocate(bodySize(wide));
        short[] floor = tile.floor();
        for (int i = 0; i < HEIGHTS; i++) {
            int delta = floor[i] - before(floor, i, tile.sea());
            if (!fitsShort(delta) || floor[i] < tile.minY()) throw new IOException("invalid terrain height");
            body.putShort((short)delta);
        }
        for (short index : tile.biome()) {
            if (Short.toUnsignedInt(index) >= count) throw new IOException("invalid terrain biome index");
            if (wide) body.putShort(index);
            else body.put((byte)index);
        }
        return finishZlib(buffer, body.array(), "terrain tile is too large to keep");
    }

    /** Streams a length-prefixed level-6 zlib body straight into {@code buffer} without an intermediate copy. */
    static byte[] finishZlib(ByteArrayOutputStream buffer, byte[] raw, String tooLarge) throws IOException {
        int lengthAt = buffer.size();
        for (int i = 0; i < Integer.BYTES; i++) buffer.write(0);
        Deflater deflater = new Deflater(6);
        try (var stream = new DeflaterOutputStream(buffer, deflater, 8 << 10)) {
            stream.write(raw);
        } finally {
            deflater.end();
        }
        if (buffer.size() > MapStore.MOST_TILE_BYTES) throw new IOException(tooLarge);
        byte[] encoded = buffer.toByteArray();
        ByteBuffer.wrap(encoded).putInt(lengthAt, encoded.length - lengthAt - Integer.BYTES);
        return encoded;
    }

    /** Inflates one complete zlib stream to exactly {@code size} bytes, rejecting trailers or extra frames. */
    static byte[] inflateExact(byte[] bytes, int start, int length, int size) throws DataFormatException {
        byte[] out = new byte[size];
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(bytes, start, length);
            int written = 0;
            while (!inflater.finished() && written < size) {
                int n = inflater.inflate(out, written, size - written);
                if (n == 0) break;
                written += n;
            }
            if (written != size) return null;
            if (!inflater.finished() && inflater.inflate(new byte[1]) != 0) return null;
            return inflater.finished() && inflater.getRemaining() == 0 ? out : null;
        } finally {
            inflater.end();
        }
    }

    /** The terrain at the filename's coordinates, or null if any header, palette or body field is invalid. */
    static TerrainTile read(byte[] bytes, TilePos tile) {
        return read(bytes, tile, null);
    }

    /** A palette miss cannot yield a hit; a match still requires a valid height and biome body. */
    static TerrainTile read(byte[] bytes, TilePos tile, String biomeName) {
        if (bytes.length > MapStore.MOST_TILE_BYTES) return null;
        ByteBuffer in = ByteBuffer.wrap(bytes);
        try {
            if (in.getInt() != MAGIC || in.get() != VERSION || in.get() != 0) return null;
            int sea = in.getShort(), minY = in.getShort();
            if (in.getShort() != HEIGHT_SIZE || in.getShort() != BIOME_SIZE) return null;
            int count = Short.toUnsignedInt(in.getShort());
            // The entries each need a length, name and two colours, then the body length follows.
            if (count == 0 || count * 8L + Integer.BYTES >= in.remaining()) return null;
            List<BiomeColours.Entry> entries = new ArrayList<>(count);
            boolean wanted = biomeName == null;
            for (int i = 0; i < count; i++) {
                int length = Byte.toUnsignedInt(in.get());
                if (length == 0 || length > in.remaining() - 6) return null;
                String name = new String(bytes, in.position(), length, StandardCharsets.UTF_8);
                if (!biomeName(name)) return null;
                if (name.equals(biomeName)) wanted = true;
                in.position(in.position() + length);
                entries.add(new BiomeColours.Entry(name, readColour(in), readColour(in)));
            }
            int length = in.getInt();
            if (!wanted || length <= 0 || length != in.remaining()) return null;
            boolean wide = count > 256;
            byte[] raw = inflateExact(bytes, in.position(), length, bodySize(wide));
            if (raw == null) return null;
            ByteBuffer body = ByteBuffer.wrap(raw);
            short[] floor = new short[HEIGHTS];
            for (int i = 0; i < HEIGHTS; i++) {
                int y = before(floor, i, sea) + body.getShort();
                if (y < minY || !fitsShort(y)) return null;
                floor[i] = (short)y;
            }
            short[] biome = new short[BIOMES];
            for (int i = 0; i < BIOMES; i++) {
                int index = wide ? Short.toUnsignedInt(body.getShort()) : Byte.toUnsignedInt(body.get());
                if (index >= count) return null;
                biome[i] = (short)index;
            }
            return new TerrainTile(tile.x(), tile.z(), sea, minY, floor, biome, List.copyOf(entries));
        } catch (BufferUnderflowException | DataFormatException malformed) {
            return null;
        }
    }

    private static int before(short[] floor, int i, int sea) {
        if (i == 0) return sea;
        return floor[i % HEIGHT_SIZE == 0 ? i - HEIGHT_SIZE : i - 1];
    }

    private static int bodySize(boolean wide) { return HEIGHTS * Short.BYTES + BIOMES * (wide ? Short.BYTES : 1); }

    private static boolean fitsShort(int value) { return value == (short)value; }

    private static boolean biomeName(String name) {
        int colon = name.indexOf(':');
        return colon > 0 && colon < name.length() - 1 && ResourceLocation.tryParse(name) != null;
    }

    private static void writeColour(DataOutputStream out, int rgb) throws IOException {
        if (rgb >>> 24 != 0) throw new IOException("invalid terrain biome colour");
        out.writeByte(rgb >> 16);
        out.writeShort(rgb);
    }

    private static int readColour(ByteBuffer in) { return Byte.toUnsignedInt(in.get()) << 16 | Short.toUnsignedInt(in.getShort()); }
}
