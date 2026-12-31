package contour.mixin;

import net.minecraft.world.level.NoiseColumn;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import contour.terrain.HeightShare;

/** A caller may edit a returned column; it no longer answers a base-height query. */
@Mixin(NoiseColumn.class)
abstract class NoiseColumnMixin implements HeightShare.ColumnEdits {
    @Unique private boolean contour$edited;

    @Inject(method = "setBlock", at = @At("HEAD"))
    private void contour$markEdited(CallbackInfo info) { contour$edited = true; }

    @Override public boolean contour$edited() { return contour$edited; }
}
