package pbmap.map;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

final class Chat {
    private Chat() {}

    static MutableComponent line(String text) { return Component.literal("[PBMap] " + text); }
}
