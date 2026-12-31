package contour.map;

import static contour.Witnesses.check;
import static contour.Witnesses.rejectsIO;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;
import net.minecraft.world.level.material.MapColor;
import contour.map.SurfaceFile.Colour;
import contour.map.SurfaceFile.Tile;

/** PBSF wire format and the strict shade thresholds on both pixel parities. */
public final class SurfaceFileWitness {
    private static final int SIDE = 256;

    private SurfaceFileWitness() {}

    public static void run() throws IOException {
        paletteKinds();
        codec(shades());
        largestPalette();
    }

    private static void paletteKinds() {
        int recoloured = 0x123456;
        check(SurfacePixels.paletteEntry(MapColor.GRASS.id, recoloured).equals(new Colour(1, recoloured)),
                "a replacement grass table entry keeps the grass kind and its own RGB");
        check(SurfacePixels.paletteEntry(MapColor.PLANT.id, recoloured).equals(new Colour(2, recoloured)),
                "a replacement plant table entry keeps the plant kind and its own RGB");
        check(SurfacePixels.paletteEntry(MapColor.WATER.id, recoloured).equals(new Colour(3, recoloured)),
                "a replacement water table entry keeps the water kind and its own RGB");
        check(SurfacePixels.paletteEntry(MapColor.STONE.id, MapColor.GRASS.col).equals(new Colour(0, MapColor.GRASS.col)),
                "an unrelated colour with grass's RGB is not tinted as grass");
    }

    private static Tile shades() {
        SurfacePixels empty = new SurfacePixels();
        check(empty.finish() == null, "an empty surface has no tile");
        empty.put(14, 7, 100, MapColor.NONE, 0);
        check(empty.finish() == null, "a transparent column does not create a surface palette");

        SurfacePixels surface = new SurfacePixels();
        int[] depths = {4, 2, 5, 3, 9, 7, 10, 8, -3};
        for (int x = 0; x < depths.length; x++) surface.put(x, 2, 100, MapColor.WATER, 101 - depths[x]);
        surface.put(0, 3, 101, MapColor.STONE, 0);
        surface.put(5, 1, -19, MapColor.STONE, 0);
        surface.put(4, 1, -19, MapColor.PLANT, 0);
        surface.put(4, 0, 100, MapColor.NONE, 0);
        for (int x = 0; x < 4; x++) surface.put(x, 1, x < 2 ? -19 : -21, MapColor.GRASS, 0);
        for (int x = 0; x < 4; x++) surface.put(x, 0, -20, MapColor.GRASS, 0);

        List<Colour> colours = List.of(new Colour(1, MapColor.GRASS.col), new Colour(2, MapColor.PLANT.col),
                new Colour(0, MapColor.STONE.col), new Colour(3, MapColor.WATER.col));
        Tile tile = surface.finish();
        check(tile != null && tile.colours().equals(colours), "surface palette is in MapColor ID order with biome kinds");
        byte[] expected = new byte[SIDE * SIDE];
        Arrays.fill(expected, 0, 4, (byte)5);
        // Land at +1 and -1 from north, with exact +0.6 and -0.6 on opposite parities.
        System.arraycopy(new byte[] {6, 5, 5, 4, 9, 13}, 0, expected, SIDE, 6);
        // Water at, above and below both thresholds, with a clamped minimum depth at the last pixel.
        System.arraycopy(new byte[] {18, 18, 17, 17, 17, 17, 16, 16, 18}, 0, expected, 2 * SIDE, 9);
        expected[3 * SIDE] = 14; // The water column is also a north height for land.
        check(Arrays.equals(expected, tile.pixels()), "surface shades use row-major north heights, transparency and parity");
        return tile;
    }

    private static void codec(Tile tile) throws IOException {
        byte[] payload = SurfaceFile.bytes(tile);
        ByteBuffer in = ByteBuffer.wrap(payload);
        check(in.getInt() == 0x50425346 && in.get() == 1 && in.get() == 0 && in.getShort() == SIDE
                && in.get() == 2 && in.get() == tile.colours().size(), "PBSF fixed wire header");
        for (Colour colour : tile.colours()) {
            check(in.getInt() == (colour.kind() << 24 | colour.rgb()), "PBSF palette uses kind and big-endian RGB");
        }
        int lengthAt = in.position();
        int length = in.getInt();
        check(length > 0 && length == in.remaining(), "PBSF packed length reaches the end of the file");
        try (var stream = new InflaterInputStream(new ByteArrayInputStream(payload, in.position(), length))) {
            check(Arrays.equals(tile.pixels(), stream.readAllBytes()), "PBSF has raw pixels in its zlib body");
        }
        Tile decoded = SurfaceFile.read(payload);
        check(decoded != null && decoded.colours().equals(tile.colours()) && Arrays.equals(decoded.pixels(), tile.pixels()),
                "PBSF palette and pixels round trip");
        check(Arrays.equals(payload, SurfaceFile.bytes(decoded)), "PBSF re-encoding is byte deterministic");

        for (int offset : new int[] {0, 4, 5, 6, 7, 8, 9, 10}) {
            byte[] bad = payload.clone();
            bad[offset] = (byte)0xFF;
            check(SurfaceFile.read(bad) == null, "refuses invalid PBSF header or palette at " + offset);
        }
        byte[] noColours = payload.clone();
        noColours[9] = 0;
        check(SurfaceFile.read(noColours) == null, "refuses an empty palette");
        check(SurfaceFile.read(Arrays.copyOf(payload, 9)) == null, "refuses a truncated header");

        int frameAt = in.position();
        byte[] packed = Arrays.copyOfRange(payload, frameAt, payload.length);
        int fitting = ((256 << 10) - payload.length) / 5;
        check(SurfaceFile.read(withFrame(payload, lengthAt, padFrame(packed, fitting))) != null,
                "accepts a valid frame just within the tile byte cap");
        check(SurfaceFile.read(withFrame(payload, lengthAt, padFrame(packed, fitting + 1))) == null,
                "refuses an otherwise valid frame above the tile byte cap");
        byte[] truncated = Arrays.copyOf(packed, packed.length - 1);
        check(SurfaceFile.read(withFrame(payload, lengthAt, truncated)) == null, "refuses a truncated zlib trailer");
        byte[] corrupt = packed.clone();
        corrupt[corrupt.length - 1] ^= 1;
        check(SurfaceFile.read(withFrame(payload, lengthAt, corrupt)) == null, "refuses an invalid zlib checksum");
        check(SurfaceFile.read(Arrays.copyOf(payload, payload.length + 1)) == null, "refuses data after the packed length");
        check(SurfaceFile.read(withFrame(payload, lengthAt, Arrays.copyOf(packed, packed.length + 1))) == null,
                "refuses data after the zlib frame inside the packed length");
        byte[] second = pack(new byte[0]);
        byte[] joined = Arrays.copyOf(packed, packed.length + second.length);
        System.arraycopy(second, 0, joined, packed.length, second.length);
        check(SurfaceFile.read(withFrame(payload, lengthAt, joined)) == null, "refuses a second zlib frame");

        for (int wrongSize : new int[] {tile.pixels().length - 1, tile.pixels().length + 1}) {
            byte[] bad = Arrays.copyOf(tile.pixels(), wrongSize);
            check(SurfaceFile.read(withFrame(payload, lengthAt, pack(bad))) == null, "refuses a wrong-sized pixel body");
        }
        for (int wrongPixel : new int[] {1, 2, 3, 4 * (tile.colours().size() + 1)}) {
            byte[] bad = tile.pixels().clone();
            bad[0] = (byte)wrongPixel;
            check(SurfaceFile.read(withFrame(payload, lengthAt, pack(bad))) == null, "refuses pixel value " + wrongPixel);
        }
        byte[] unused = tile.pixels().clone();
        unused[SIDE + 4] = 0; // The only plant entry no longer occurs.
        check(SurfaceFile.read(withFrame(payload, lengthAt, pack(unused))) == null, "refuses an unused palette entry");
        check(SurfaceFile.read(withFrame(payload, lengthAt, pack(new byte[SIDE * SIDE]))) == null,
                "refuses an all-transparent tile");
        rejectsIO(() -> SurfaceFile.bytes(new Tile(tile.colours(), unused)), "PBSF writer accepted unused palette");
        rejectsIO(() -> SurfaceFile.bytes(new Tile(tile.colours(), new byte[1])), "PBSF writer accepted short pixels");
        List<Colour> badColours = new ArrayList<>(tile.colours());
        badColours.set(0, new Colour(4, 0));
        rejectsIO(() -> SurfaceFile.bytes(new Tile(badColours, tile.pixels())), "PBSF writer accepted invalid kind");
    }

    private static void largestPalette() throws IOException {
        List<Colour> colours = new ArrayList<>();
        byte[] pixels = new byte[SIDE * SIDE];
        for (int i = 1; i <= 63; i++) {
            colours.add(new Colour(0, i));
            pixels[i] = (byte)(4 * i + 3);
        }
        Tile decoded = SurfaceFile.read(SurfaceFile.bytes(new Tile(colours, pixels)));
        check(decoded != null && decoded.colours().equals(colours) && Arrays.equals(decoded.pixels(), pixels),
                "PBSF accepts 63 colours and treats pixel 255 as unsigned");
    }

    private static byte[] pack(byte[] pixels) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (var stream = new DeflaterOutputStream(buffer)) { stream.write(pixels); }
        return buffer.toByteArray();
    }

    private static byte[] padFrame(byte[] packed, int blocks) {
        // Insert empty non-final stored DEFLATE blocks after the two-byte zlib header.
        byte[] padded = new byte[packed.length + blocks * 5];
        padded[0] = packed[0];
        padded[1] = packed[1];
        int end = 2 + blocks * 5;
        for (int i = 2; i < end; i += 5) {
            padded[i + 3] = (byte)0xFF;
            padded[i + 4] = (byte)0xFF;
        }
        System.arraycopy(packed, 2, padded, end, packed.length - 2);
        return padded;
    }

    private static byte[] withFrame(byte[] payload, int lengthAt, byte[] packed) {
        byte[] result = Arrays.copyOf(payload, lengthAt + Integer.BYTES + packed.length);
        ByteBuffer.wrap(result).position(lengthAt).putInt(packed.length).put(packed);
        return result;
    }
}
