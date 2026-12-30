package com.fizzylovely.railwayevolution.mixin;

import com.fizzylovely.railwayevolution.tracklayer.TrackLayerMixinHelper;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.track.TrackBlock;
import com.simibubi.create.content.trains.track.TrackPropagator;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

// Skip duplicate onRailAdded if already added by Deployer.
@Mixin(value = TrackBlock.class, remap = false)
public abstract class TrackBlockMixin {

    @Redirect(
            method = "tick",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/simibubi/create/content/trains/track/TrackPropagator;onRailAdded(Lnet/minecraft/world/level/LevelAccessor;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Lcom/simibubi/create/content/trains/graph/TrackGraph;"
            )
    )
    private TrackGraph railway$skipDuplicateRailAdded(LevelAccessor level, BlockPos pos, BlockState state) {
        if (level instanceof ServerLevel serverLevel) {
            if (TrackLayerMixinHelper.consumeImmediateRail(serverLevel, pos)) {
                return null;
            }
            return TrackLayerMixinHelper.onRailAddedAndReattach(serverLevel, pos, state);
        }
        return TrackPropagator.onRailAdded(level, pos, state);
    }
}
