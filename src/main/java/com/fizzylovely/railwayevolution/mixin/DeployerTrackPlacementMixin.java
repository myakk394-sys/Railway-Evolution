package com.fizzylovely.railwayevolution.mixin;

import com.fizzylovely.railwayevolution.config.RailwayConfig;
import com.fizzylovely.railwayevolution.tracklayer.TrackLayerMixinHelper;
import com.simibubi.create.content.contraptions.behaviour.MovementContext;
import com.simibubi.create.content.kinetics.deployer.DeployerFakePlayer;
import com.simibubi.create.content.kinetics.deployer.DeployerMovementBehaviour;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageContraption;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import com.simibubi.create.content.trains.track.ITrackBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Register Deployer-placed rails immediately.
@Mixin(value = DeployerMovementBehaviour.class, remap = false)
public abstract class DeployerTrackPlacementMixin {

    private static final Direction[] RAIL_SEARCH_ORDER = {
            Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN
    };

    @Inject(
            method = "visitNewPosition",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/simibubi/create/content/kinetics/deployer/DeployerMovementBehaviour;checkForTrackPlacementAdvancement(Lcom/simibubi/create/content/contraptions/behaviour/MovementContext;Lcom/simibubi/create/content/kinetics/deployer/DeployerFakePlayer;)V"
            )
    )
    private void railway$registerPlacedTrackImmediately(MovementContext context, BlockPos pos, CallbackInfo ci) {
        if (!RailwayConfig.smoothTrackLayerEnabled) return;
        if (context == null || !(context.world instanceof ServerLevel serverLevel)) return;
        if (!(context.contraption instanceof CarriageContraption)) return;
        if (!(context.temporaryData instanceof DeployerFakePlayer player) || !player.placedTracks) return;

        BlockPos placedPos = findPlacedTrackPos(serverLevel, pos);
        if (placedPos == null) return;

        BlockState state = serverLevel.getBlockState(placedPos);
        TrackLayerMixinHelper.onRailAddedAndReattach(serverLevel, placedPos, state);
        TrackLayerMixinHelper.markImmediateRail(serverLevel, placedPos);

        if (context.contraption.entity instanceof CarriageContraptionEntity cce) {
            Carriage carriage = cce.getCarriage();
            if (carriage != null && carriage.train != null) {
                TrackLayerMixinHelper.markDeployerPlacedRail(carriage.train, serverLevel);
                TrackLayerMixinHelper.clearBlockedIfRailConnected(carriage.train);
            }
        }
    }

    private static BlockPos findPlacedTrackPos(ServerLevel level, BlockPos clickedPos) {
        if (level.getBlockState(clickedPos).getBlock() instanceof ITrackBlock) {
            return clickedPos;
        }
        for (Direction dir : RAIL_SEARCH_ORDER) {
            BlockPos neighbor = clickedPos.relative(dir);
            if (level.getBlockState(neighbor).getBlock() instanceof ITrackBlock) {
                return neighbor;
            }
        }
        return null;
    }
}
