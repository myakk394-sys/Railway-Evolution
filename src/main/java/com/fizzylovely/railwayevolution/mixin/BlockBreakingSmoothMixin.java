package com.fizzylovely.railwayevolution.mixin;

import com.fizzylovely.railwayevolution.tracklayer.TrackLayerMixinHelper;
import com.simibubi.create.api.behaviour.movement.MovementBehaviour;
import com.simibubi.create.content.contraptions.actors.roller.RollerMovementBehaviour;
import com.simibubi.create.content.contraptions.behaviour.MovementContext;
import com.simibubi.create.content.kinetics.base.BlockBreakingMovementBehaviour;
import com.simibubi.create.foundation.utility.BlockHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

// Instant drill/saw breaking on trains without stalling.
@Mixin(value = BlockBreakingMovementBehaviour.class, remap = false)
public abstract class BlockBreakingSmoothMixin {

    @Shadow
    public abstract boolean canBreak(Level world, BlockPos breakingPos, BlockState state);

    @Shadow
    protected abstract void destroyBlock(MovementContext context, BlockPos breakingPos);

    @Shadow
    protected abstract void onBlockBroken(MovementContext context, BlockPos pos, BlockState brokenState);

    @Inject(
            method = "visitNewPosition",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/simibubi/create/content/contraptions/behaviour/MovementContext;data:Lnet/minecraft/nbt/CompoundTag;",
                    opcode = Opcodes.GETFIELD
            ),
            cancellable = true
    )
    private void railway$breakWithoutStall(MovementContext context, BlockPos pos, CallbackInfo ci) {
        if ((Object) this instanceof RollerMovementBehaviour) return;
        if (!TrackLayerMixinHelper.shouldSmoothBreak(context)) return;

        Level world = context.world;
        BlockState state = world.getBlockState(pos);
        float hardness = state.getDestroySpeed(world, pos);
        if (hardness < 0.0f || hardness > TrackLayerMixinHelper.INSTANT_BREAK_MAX_HARDNESS) return;

        MovementBehaviour self = (MovementBehaviour) (Object) this;
        if (state.getBlock() instanceof FallingBlock) {
            List<BlockPos> column = new ArrayList<>();
            column.add(pos);
            BlockPos cursor = pos.above();
            while (column.size() < TrackLayerMixinHelper.MAX_FALLING_COLUMN
                    && cursor.getY() < world.getMaxBuildHeight()) {
                BlockState above = world.getBlockState(cursor);
                if (!(above.getBlock() instanceof FallingBlock)) break;
                float aboveHardness = above.getDestroySpeed(world, cursor);
                if (aboveHardness < 0.0f || aboveHardness > TrackLayerMixinHelper.INSTANT_BREAK_MAX_HARDNESS) break;
                if (!canBreak(world, cursor, above)) break;
                column.add(cursor);
                cursor = cursor.above();
            }
            for (int i = column.size() - 1; i >= 0; i--) {
                BlockHelper.destroyBlock(
                        world,
                        column.get(i),
                        TrackLayerMixinHelper.BREAK_PARTICLE_CHANCE,
                        stack -> self.collectOrDropItem(context, stack)
                );
            }
            context.stall = false;
            ci.cancel();
            return;
        }

        BlockHelper.destroyBlock(
                world,
                pos,
                TrackLayerMixinHelper.BREAK_PARTICLE_CHANCE,
                stack -> self.collectOrDropItem(context, stack)
        );
        onBlockBroken(context, pos, state);
        context.stall = false;
        ci.cancel();
    }
}
