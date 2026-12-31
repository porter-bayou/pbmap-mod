package contour.structure;

import static contour.Witnesses.check;
import static contour.Witnesses.rejectsIO;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.function.UnaryOperator;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/** Saved geometry is measured from the serialized pieces, not the template boxes the loaders may substitute. */
public final class LayoutWitness {
    private LayoutWitness() {}

    public static void run() {
        try {
            focalPoint();
            obliteration();
        } catch (IOException malformed) {
            throw new UncheckedIOException(malformed);
        }
        for (CompoundTag bad : List.of(new CompoundTag(), start(child(null, 0, 0, 0, 1, 1, 1)),
                start(child("Not An Id", 0, 0, 0, 1, 1, 1)), start(child("minecraft:jigsaw")),
                start(child("minecraft:jigsaw", 0, 0, 0, 1, 1)), start(child("minecraft:jigsaw", 2, 0, 0, 1, 1, 1)))) {
            rejectsIO(() -> Layout.saved(bad, UnaryOperator.identity()), "saved layout refuses incomplete piece data: " + bad);
        }
    }

    private static void focalPoint() throws IOException {
        Layout saved = Layout.saved(start(child("minecraft:jigsaw", 12710, 62, 8494, 12722, 320, 8506)),
                UnaryOperator.identity());
        BoundingBox box = new BoundingBox(12710, 62, 8494, 12722, 320, 8506);
        check(saved.pieceBox().equals(box) && saved.box().equals(box) && saved.checksum() == 531891844L,
                "the focal point keeps its tall saved box and original checksum");
        Layout.Pieces predicted = new Layout.Pieces(1);
        predicted.add("minecraft:jigsaw", 12710, 62, 8494, 12722, 320, 8506);
        check(saved.equals(predicted.layout(box)), "the same saved and laid-out piece give the same layout");
    }

    private static void obliteration() throws IOException {
        CompoundTag first = child("minecraft:jigsaw", 13017, 38, 8723, 13025, 48, 8732);
        CompoundTag second = child("minecraft:jigsaw", 13018, 38, 8724, 13027, 47, 8731);
        Layout saved = Layout.saved(start(second, first), box -> box.inflatedBy(12));
        BoundingBox pieceBox = new BoundingBox(13017, 38, 8723, 13027, 48, 8732);
        BoundingBox startBox = new BoundingBox(13005, 26, 8711, 13039, 60, 8744);
        check(saved.pieceBox().equals(pieceBox) && saved.box().equals(startBox),
                "the start box adjusts the union of the saved pieces, not the reloaded template box");
        Layout.Pieces predicted = new Layout.Pieces(2);
        predicted.add("minecraft:jigsaw", 13017, 38, 8723, 13025, 48, 8732);
        predicted.add("minecraft:jigsaw", 13018, 38, 8724, 13027, 47, 8731);
        check(saved.equals(predicted.layout(startBox)), "the layout is the same even when the saved children come in reverse order");
    }

    private static CompoundTag child(String name, int... box) {
        CompoundTag tag = new CompoundTag();
        if (name != null) tag.putString("id", name);
        if (box.length != 0) tag.putIntArray("BB", box);
        return tag;
    }

    private static CompoundTag start(CompoundTag... children) {
        ListTag pieces = new ListTag();
        for (CompoundTag child : children) pieces.add(child);
        CompoundTag tag = new CompoundTag();
        tag.put("Children", pieces);
        return tag;
    }
}
