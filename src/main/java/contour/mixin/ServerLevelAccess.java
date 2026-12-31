package contour.mixin;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The first of three steps to the queue the game saves entities through. Opening its region files beside it is unsafe. */
@Mixin(ServerLevel.class)
public interface ServerLevelAccess {
    @Accessor("entityManager")
    PersistentEntitySectionManager<Entity> contour$entities();
}
