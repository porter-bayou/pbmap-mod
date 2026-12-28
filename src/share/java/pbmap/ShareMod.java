package pbmap;

import net.neoforged.bus.api.EventPriority;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import pbmap.map.ShareCommands;
import pbmap.regions.RegionPin;

@Mod("pbmap")
public final class ShareMod {
    public ShareMod() {
        var sharing = new ShareCommands();
        NeoForge.EVENT_BUS.addListener(EventPriority.LOW, ServerAboutToStartEvent.class, RegionPin::start);
        NeoForge.EVENT_BUS.addListener((RegisterCommandsEvent event) -> sharing.register(event.getDispatcher()));
        NeoForge.EVENT_BUS.addListener((ServerStartedEvent event) -> sharing.ready(event.getServer()));
        NeoForge.EVENT_BUS.addListener((ServerStoppingEvent event) -> sharing.shutdown());
    }
}
