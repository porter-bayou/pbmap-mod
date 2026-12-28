package pbmap;

import net.neoforged.bus.api.EventPriority;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import pbmap.map.MapCommand;
import pbmap.map.MapJobs;
import pbmap.regions.RegionPin;

/**
 * Porter Bayou's structure map ({@link MapJobs}) and predictor ({@link AreaPredictor}). Its mixins act only on
 * a thread that is predicting. The only change to normal generation is holding the TerraBlender region order
 * a world started with.
 */
@Mod("pbmap")
public final class PbMap {
    public PbMap() {
        MapJobs jobs = new MapJobs();
        NeoForge.EVENT_BUS.addListener(EventPriority.LOW, ServerAboutToStartEvent.class, RegionPin::start);
        NeoForge.EVENT_BUS.addListener((RegisterCommandsEvent event) -> MapCommand.register(event.getDispatcher(), jobs));
        NeoForge.EVENT_BUS.addListener((ServerStartedEvent event) -> jobs.settle(event.getServer()));
        NeoForge.EVENT_BUS.addListener((ServerStoppingEvent event) -> jobs.shutdown());
    }
}
