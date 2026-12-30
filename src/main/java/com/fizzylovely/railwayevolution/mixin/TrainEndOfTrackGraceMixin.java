package com.fizzylovely.railwayevolution.mixin;

import com.fizzylovely.railwayevolution.config.RailwayConfig;
import com.fizzylovely.railwayevolution.tracklayer.TrackLayerMixinHelper;
import com.simibubi.create.content.trains.entity.Train;
import com.simibubi.create.content.trains.entity.TrainStatus;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// End-of-track grace window + server-side hitbox collision.
@Mixin(value = Train.class, remap = false)
public abstract class TrainEndOfTrackGraceMixin {

    @Unique
    private int railway$blockedEndTicks = 0;

    @Unique
    private boolean railway$hitEndThisTick = false;

    @Unique
    private long railway$lastClearanceAlertTick = -200L;

    @Inject(method = "tick", at = @At("HEAD"))
    private void railway$resetHitFlag(Level level, CallbackInfo ci) {
        this.railway$hitEndThisTick = false;

        Train self = (Train) (Object) this;
        BlockPos blockingPos = TrackLayerMixinHelper.checkBlockCollisionAhead(self, level);
        if (blockingPos != null) {
            self.speed = 0.0;
            self.navigation.cancelNavigation();
            long now = level.getGameTime();
            if (now - this.railway$lastClearanceAlertTick >= 100L) {
                this.railway$lastClearanceAlertTick = now;
                String blockName = level.getBlockState(blockingPos).getBlock().getName().getString();
                Component msg = Component.literal(
                        " - Clearance blocked by " + blockName + " at " + blockingPos.toShortString()
                ).withStyle(st -> st.withColor(0xFFD3B4));
                self.status.addMessage(new TrainStatus.StatusMessage(msg));
            }
            return;
        }

        Train collidingTrain = TrackLayerMixinHelper.checkTrainHitboxCollisionAhead(self, level);
        if (collidingTrain != null) {
            double impactSpeed = Math.abs(self.speed);
            self.speed = 0.0;
            self.navigation.cancelNavigation();
            if (impactSpeed > 0.15) {
                // Trigger real Create crash right at hitbox contact instead of silently freezing.
                self.derailed = true;
                self.status.crash();
                if (!collidingTrain.derailed) {
                    collidingTrain.speed = 0.0;
                    collidingTrain.navigation.cancelNavigation();
                    collidingTrain.derailed = true;
                    collidingTrain.status.crash();
                }
            }
        }
    }

    @Redirect(
            method = "tick",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/simibubi/create/content/trains/entity/TrainStatus;endOfTrack()V"
            )
    )
    private void railway$deferEndOfTrack(TrainStatus status) {
        Train self = (Train) (Object) this;
        if (!RailwayConfig.smoothTrackLayerEnabled || !TrackLayerMixinHelper.hasDeployer(self)) {
            status.endOfTrack();
            return;
        }
        this.railway$hitEndThisTick = true;
        this.railway$blockedEndTicks++;
        if (this.railway$blockedEndTicks == TrackLayerMixinHelper.END_OF_TRACK_GRACE_TICKS) {
            status.endOfTrack();
        }
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void railway$clearGraceWhenMoving(Level level, CallbackInfo ci) {
        if (!this.railway$hitEndThisTick) {
            this.railway$blockedEndTicks = 0;
        }
    }
}
