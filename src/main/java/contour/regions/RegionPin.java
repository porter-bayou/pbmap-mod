package contour.regions;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import org.slf4j.Logger;

/** Holds the biome region order from the world's first start, before TerraBlender builds its layout. */
public final class RegionPin {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String UNHELD = "unheld " + UUID.randomUUID() + "\n";
    private static boolean unheld;

    private RegionPin() {}

    public static synchronized void start(ServerAboutToStartEvent event) {
        if (!TerraBlenderBridge.loaded()) return;
        try {
            TerraBlenderBridge bridge = new TerraBlenderBridge();
            Path file = event.getServer().getWorldPath(LevelResource.ROOT).resolve("contour-regions.txt");
            start(file, bridge::order, bridge::apply);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            unheld = false;
            notHeld(failure);
        }
    }

    @FunctionalInterface
    interface ReadOrder {
        Map<String, List<String>> read() throws ReflectiveOperationException;
    }

    @FunctionalInterface
    interface ApplyOrder {
        void apply(Map<String, List<String>> order) throws ReflectiveOperationException;
    }

    static synchronized void start(Path file, ReadOrder read, ApplyOrder apply) {
        unheld = false;
        try {
            Map<String, List<String>> live = read.read();
            Map<String, List<String>> saved;
            try {
                saved = RegionOrderFile.read(file, live.keySet());
            } catch (IOException | SecurityException failure) {
                LOGGER.error("CONTOUR TerraBlender region order is not being held until {} is fixed or removed", file, failure);
                unheld = true;
                return;
            }
            Map<String, RegionOrder> plans = new LinkedHashMap<>();
            Map<String, List<String>> chosen = new LinkedHashMap<>();
            boolean reorder = false, write = false;
            for (var type : live.entrySet()) {
                RegionOrder plan = RegionOrder.plan(type.getValue(), saved.get(type.getKey()));
                plans.put(type.getKey(), plan);
                chosen.put(type.getKey(), plan.names());
                reorder |= plan.reorder();
                write |= plan.write();
            }
            if (reorder) apply.apply(chosen);
            if (write) RegionOrderFile.write(file, chosen);
            plans.forEach((type, plan) -> LOGGER.info("CONTOUR regions {} {} {}", plan.action(), type, plan.names()));
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError failure) {
            notHeld(failure);
        }
    }

    /** The current order, unless it cannot be trusted between starts. */
    public static synchronized String stampInput() {
        return TerraBlenderBridge.loaded() ? stampInput(() -> new TerraBlenderBridge().order()) : "none\n";
    }

    static synchronized String stampInput(ReadOrder read) {
        if (!unheld) {
            try {
                return RegionOrderFile.text(read.read());
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                notHeld(failure);
            }
        }
        return UNHELD;
    }

    private static void notHeld(Throwable failure) {
        if (!unheld) LOGGER.error("CONTOUR TerraBlender region order is not being held", failure);
        unheld = true;
    }
}
