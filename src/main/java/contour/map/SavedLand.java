package contour.map;

import java.io.IOException;
import java.util.BitSet;
import java.util.List;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;

/** Saved land of one region, including decided chunks without starts and fully generated topography. */
@FunctionalInterface
interface SavedLand {
    /** Waits for queued writes to reach their region files before a stamp is used. */
    default void beforeStamp() throws IOException {}

    /** Reads an existing region through the game's chunk storage, never its live chunks. */
    TileLand scan(TilePos tile) throws IOException;

    record Region(TileLand land, SurfaceFile.Tile surface, BitSet full) {}

    /** A saved chunk is damaged or could not be fetched. The game has logged why. */
    final class Unreadable extends IOException {
        private static final long serialVersionUID = 1L;
    }

    /** The game's entity storage, which it keeps and writes apart from its chunks. */
    interface Entities {
        /** Stands in for storage that cannot be read safely. */
        Entities NONE = new Entities() {
            @Override public void synchronize() {}

            @Override public List<CompoundTag> read(List<ChunkPos> chunks) { return List.of(); }
        };

        /** Waits for queued writes to reach their region files before a stamp is used. */
        void synchronize() throws IOException;

        /** The chunks among these that hold entities, all or none. Their regions must exist. */
        List<CompoundTag> read(List<ChunkPos> chunks) throws IOException;
    }

    default Entities entities() { return Entities.NONE; }

    /** Shares one chunk scan for starts and colours when the source has both. */
    default Region scanRegion(TilePos tile) throws IOException {
        return new Region(scan(tile), null, new BitSet());
    }
}
