package com.fizzylovely.railwayevolution.mixin;

import com.fizzylovely.railwayevolution.tracklayer.TrackLayerMixinHelper;
import com.simibubi.create.api.behaviour.movement.MovementBehaviour;
import com.simibubi.create.content.contraptions.actors.roller.RollerMovementBehaviour;
import com.simibubi.create.content.contraptions.behaviour.MovementContext;
import com.simibubi.create.foundation.utility.BlockHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

// Remove roller stall/wait pause on track-laying trains.
@Mixin(value = RollerMovementBehaviour.class, remap = false)
public abstract class RollerSmoothMixin {

    @Shadow
    protected abstract List<BlockPos> getPositionsToBreak(MovementContext context, BlockPos visitedPos);

    @Shadow
    protected abstract void triggerPaver(MovementContext context, BlockPos pos);

    @Inject(
            method = "visitNewPosition",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/nbt/NbtUtils;writeBlockPos(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/nbt/Tag;",
                    ordinal = 0
            ),
            cancellable = true
    )
    private void railway$clearTunnelWithoutStall(MovementContext context, BlockPos pos, CallbackInfo ci) {
        if (!TrackLayerMixinHelper.shouldSmoothRoller(context)) return;

        Level world = context.world;
        List<BlockPos> positions = getPositionsToBreak(context, pos);
        if (positions.isEmpty()) return;

        for (BlockPos target : positions) {
            BlockState state = world.getBlockState(target);
            float hardness = state.getDestroySpeed(world, target);
            if (hardness < 0.0f || hardness > TrackLayerMixinHelper.INSTANT_BREAK_MAX_HARDNESS) return;
            if (state.getBlock() instanceof FallingBlock) return;
        }

        MovementBehaviour self = (MovementBehaviour) (Object) this;
        for (BlockPos target : positions) {
            BlockState state = world.getBlockState(target);
            boolean noHarvest = state.is(BlockTags.NEEDS_IRON_TOOL)
                    || state.is(BlockTags.NEEDS_STONE_TOOL)
                    || state.is(BlockTags.NEEDS_DIAMOND_TOOL);
            BlockHelper.destroyBlock(
                    world,
                    target,
                    TrackLayerMixinHelper.BREAK_PARTICLE_CHANCE,
                    stack -> {
                        if (noHarvest || world.random.nextBoolean()) return;
                        self.collectOrDropItem(context, stack);
                    }
            );
        }
        triggerPaver(context, pos);
        context.stall = false;
        ci.cancel();
    }

    @Inject(method = "triggerPaver", at = @At("TAIL"))
    private void railway$skipPaverWaitStall(MovementContext context, BlockPos pos, CallbackInfo ci) {
        if (!TrackLayerMixinHelper.shouldSmoothRoller(context)) return;
        if (context.data.contains("BreakingPos")) return;
        context.data.remove("WaitingTicks");
        context.data.remove("LastPos");
        context.stall = false;
    }
}
