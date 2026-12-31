package contour.structure;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.zip.CRC32;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/**
 * What tells one laid-out start from another, and from the start a saved chunk holds.
 *
 * @param box      the start's box, which a structure may widen beyond its pieces for terrain adaptation
 * @param pieceBox the box around the pieces alone, which is all a saved chunk keeps
 * @param checksum CRC-32 of every piece's type and box as {@code TYPE:x1,y1,z1,x2,y2,z2}, sorted and joined by
 *                 {@code ;}: computable from a saved chunk as well
 */
public record Layout(BoundingBox box, BoundingBox pieceBox, int pieces, long checksum) {
    public static Layout of(StructureStart start) {
        List<StructurePiece> pieces = start.getPieces();
        Pieces measured = new Pieces(pieces.size());
        for (StructurePiece piece : pieces) {
            BoundingBox box = piece.getBoundingBox();
            measured.add(String.valueOf(BuiltInRegistries.STRUCTURE_PIECE.getKey(piece.getType())),
                    box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ());
        }
        return measured.layout(start.getBoundingBox());
    }

    /** Some piece loaders replace the saved box with one derived from the template. Use the saved boxes instead. */
    static Layout saved(CompoundTag start, UnaryOperator<BoundingBox> adjust) throws IOException {
        ListTag children = start.getList("Children", Tag.TAG_COMPOUND);
        if (children.isEmpty()) throw new IOException("no saved children");
        Pieces measured = new Pieces(children.size());
        for (int i = 0; i < children.size(); i++) {
            CompoundTag child = children.getCompound(i);
            String name = child.getString("id");
            ResourceLocation id = ResourceLocation.tryParse(name);
            if (id == null || id.getPath().isEmpty()) throw new IOException("invalid id for saved child " + i);
            int[] box = child.getIntArray("BB");
            if (box.length != 6 || box[0] > box[3] || box[1] > box[4] || box[2] > box[5]) {
                throw new IOException("invalid BB for saved child " + i);
            }
            measured.add(name, box[0], box[1], box[2], box[3], box[4], box[5]);
        }
        // Like StructureStart, ask the structure to adjust an enclosing box of its own.
        return measured.layout(adjust.apply(measured.pieceBox()));
    }

    /** The common measurement of (type, box) pairs; only the source of the pairs differs. */
    static final class Pieces {
        private final String[] listed;
        private int next;
        private int x1 = Integer.MAX_VALUE, y1 = x1, z1 = x1, x2 = Integer.MIN_VALUE, y2 = x2, z2 = x2;

        Pieces(int count) { listed = new String[count]; }

        void add(String name, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            listed[next++] = name + ":" + minX + "," + minY + "," + minZ + "," + maxX + "," + maxY + "," + maxZ;
            x1 = Math.min(x1, minX);
            y1 = Math.min(y1, minY);
            z1 = Math.min(z1, minZ);
            x2 = Math.max(x2, maxX);
            y2 = Math.max(y2, maxY);
            z2 = Math.max(z2, maxZ);
        }

        BoundingBox pieceBox() { return new BoundingBox(x1, y1, z1, x2, y2, z2); }

        Layout layout(BoundingBox box) {
            Arrays.sort(listed);
            CRC32 sum = new CRC32();
            sum.update(String.join(";", listed).getBytes(StandardCharsets.UTF_8));
            return new Layout(box, pieceBox(), listed.length, sum.getValue());
        }
    }
}
