package com.fizzylovely.railwayevolution.mixin;

import com.fizzylovely.railwayevolution.tracklayer.TrackLayerMixinHelper;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collection;

// Cap targetSpeed while laying rails or near an open end.
@Mixin(value = CarriageContraptionEntity.class, remap = false)
public abstract class CarriageSmoothSyncMixin {

    @Inject(
            method = "control",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/simibubi/create/content/trains/entity/Train;approachTargetSpeed(F)V"
            )
    )
    private void railway$capTrackLayerTargetSpeed(
            BlockPos controlsLocalPos,
            Collection<Integer> heldControls,
            Player player,
            CallbackInfoReturnable<Boolean> cir
    ) {
        CarriageContraptionEntity self = (CarriageContraptionEntity) (Object) this;
        Carriage carriage = self.getCarriage();
        if (carriage == null || carriage.train == null) return;

        double cap = TrackLayerMixinHelper.getActiveTrackLayerSpeedCap(carriage.train, self.level());
        if (cap > 0.0) {
            double ts = carriage.train.targetSpeed;
            if (Math.abs(ts) > cap) {
                carriage.train.targetSpeed = Math.copySign(cap, ts);
            }
        }
    }
}
