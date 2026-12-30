package com.fizzylovely.railwayevolution.tracklayer;

import com.fizzylovely.railwayevolution.config.RailwayConfig;
import com.simibubi.create.Create;
import com.simibubi.create.api.behaviour.movement.MovementBehaviour;
import com.simibubi.create.content.contraptions.Contraption;
import com.simibubi.create.content.contraptions.actors.roller.RollerMovementBehaviour;
import com.simibubi.create.content.contraptions.behaviour.MovementContext;
import com.simibubi.create.content.kinetics.base.BlockBreakingMovementBehaviour;
import com.simibubi.create.content.kinetics.deployer.DeployerMovementBehaviour;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageContraption;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import com.simibubi.create.content.trains.entity.Train;
import com.simibubi.create.content.trains.entity.TravellingPoint;
import com.simibubi.create.content.trains.graph.TrackEdge;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackNode;
import com.simibubi.create.content.trains.track.ITrackBlock;
import com.simibubi.create.content.trains.track.TrackPropagator;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.apache.commons.lang3.tuple.MutablePair;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

// Helpers for track-layer Mixins and server-side collisions.
public final class TrackLayerMixinHelper {

    // Max hardness for instant break (obsidian stays stalled).
    public static final float INSTANT_BREAK_MAX_HARDNESS = 10.0f;

    // Max height for falling block columns.
    public static final int MAX_FALLING_COLUMN = 16;

    // Grace ticks before reporting end_of_track (1s).
    public static final int END_OF_TRACK_GRACE_TICKS = 20;

    // Top speed cap while laying rails or near an open end.
    public static final double TRACK_LAYER_MAX_SPEED = 0.48;

    // Slowdown range from an open rail end.
    private static final double OPEN_END_SLOWDOWN_RANGE = 8.0;

    // Keep speed cap active for 3s after placing a rail.
    private static final long ACTIVE_LAYING_MEMORY_TICKS = 60L;

    // Particle chance on instant break (saves FPS).
    public static final float BREAK_PARTICLE_CHANCE = 0.05f;

    private static final int ROLE_DEPLOYER = 1;
    private static final int ROLE_BREAKER = 2;
    private static final int ROLE_ROLLER = 4;

    private static final Map<Contraption, Integer> CONTRAPTION_ROLES =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Map<Contraption, List<BlockPos>> CONTRAPTION_LOCAL_BLOCKS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Map<Train, Long> LAST_RAIL_PLACE_TICK =
            Collections.synchronizedMap(new WeakHashMap<>());

    // Rails already added synchronously by a Deployer.
    private static final Map<ResourceKey<Level>, Set<BlockPos>> IMMEDIATE_RAILS = new ConcurrentHashMap<>();

    private TrackLayerMixinHelper() {}

    private static int getRoles(Contraption contraption) {
        if (contraption == null) return 0;
        Integer cached = CONTRAPTION_ROLES.get(contraption);
        if (cached != null) return cached;

        int mask = 0;
        for (MutablePair<StructureBlockInfo, MovementContext> pair : contraption.getActors()) {
            if (pair == null || pair.left == null) continue;
            MovementBehaviour behaviour = MovementBehaviour.REGISTRY.get(pair.left.state());
            if (behaviour instanceof DeployerMovementBehaviour) {
                mask |= ROLE_DEPLOYER;
            } else if (behaviour instanceof RollerMovementBehaviour) {
                mask |= ROLE_ROLLER;
            } else if (behaviour instanceof BlockBreakingMovementBehaviour) {
                mask |= ROLE_BREAKER;
            }
        }
        CONTRAPTION_ROLES.put(contraption, mask);
        return mask;
    }

    public static int getTrainRoles(Train train) {
        if (train == null || train.carriages == null) return 0;
        int mask = 0;
        for (Carriage carriage : train.carriages) {
            if (carriage == null) continue;
            CarriageContraptionEntity cce = carriage.anyAvailableEntity();
            if (cce == null) continue;
            mask |= getRoles(cce.getContraption());
        }
        return mask;
    }

    public static boolean hasDeployer(Train train) {
        return (getTrainRoles(train) & ROLE_DEPLOYER) != 0;
    }

    public static boolean isTrackLayerOrBorer(Train train) {
        return getTrainRoles(train) != 0;
    }

    public static boolean shouldSmoothBreak(MovementContext context) {
        if (!RailwayConfig.smoothTrackLayerEnabled) return false;
        if (context == null || context.world == null || context.world.isClientSide) return false;
        if (!(context.contraption instanceof CarriageContraption)) return false;
        if (!(context.contraption.entity instanceof CarriageContraptionEntity cce)) return false;
        Carriage carriage = cce.getCarriage();
        if (carriage == null || carriage.train == null) return false;
        return hasDeployer(carriage.train) || isPlayerActiveOnTrain(carriage.train);
    }

    public static boolean shouldSmoothRoller(MovementContext context) {
        if (!RailwayConfig.smoothTrackLayerEnabled) return false;
        if (context == null || context.world == null || context.world.isClientSide) return false;
        if (!(context.contraption instanceof CarriageContraption)) return false;
        if (!(context.contraption.entity instanceof CarriageContraptionEntity cce)) return false;
        Carriage carriage = cce.getCarriage();
        if (carriage == null || carriage.train == null) return false;
        return hasDeployer(carriage.train) || isPlayerActiveOnTrain(carriage.train);
    }

    public static boolean needsFrequentSync(Train train) {
        if (train == null || (train.speed == 0 && train.speedBeforeStall == null)) return false;
        return isTrackLayerOrBorer(train) && isPlayerActiveOnTrain(train);
    }

    private static boolean isPlayerActiveOnTrain(Train train) {
        if (train == null || train.carriages == null) return false;
        for (Carriage carriage : train.carriages) {
            if (carriage == null) continue;
            CarriageContraptionEntity cce = carriage.anyAvailableEntity();
            if (cce == null) continue;
            if (cce.getControllingPlayer().isPresent()) return true;
            for (var passenger : cce.getPassengers()) {
                if (passenger instanceof Player) return true;
            }
        }
        return false;
    }

    public static void clear() {
        IMMEDIATE_RAILS.clear();
        CONTRAPTION_ROLES.clear();
        CONTRAPTION_LOCAL_BLOCKS.clear();
        LAST_RAIL_PLACE_TICK.clear();
    }

    // Cache outer-surface non-empty blocks of a contraption for fast clearance checks.
    private static List<BlockPos> getShellBlocks(Contraption contraption) {
        List<BlockPos> cached = CONTRAPTION_LOCAL_BLOCKS.get(contraption);
        if (cached != null) return cached;

        var blocks = contraption.getBlocks();
        if (blocks == null || blocks.isEmpty()) {
            CONTRAPTION_LOCAL_BLOCKS.put(contraption, List.of());
            return List.of();
        }

        List<BlockPos> shell = new ArrayList<>();
        for (var entry : blocks.entrySet()) {
            BlockPos p = entry.getKey();
            var info = entry.getValue();
            if (info == null || info.state().isAir()) continue;
            // Only keep blocks exposed on at least one horizontal face (skip solid interior)
            boolean exposed = !blocks.containsKey(p.north())
                    || !blocks.containsKey(p.south())
                    || !blocks.containsKey(p.east())
                    || !blocks.containsKey(p.west());
            if (exposed) {
                shell.add(p.immutable());
            }
        }
        CONTRAPTION_LOCAL_BLOCKS.put(contraption, shell);
        return shell;
    }

    // Check actual contraption blocks stepped forward against solid world blocks.
    public static BlockPos checkBlockCollisionAhead(Train train, Level level) {
        if (!RailwayConfig.blockCollisionEnabled || level == null || level.isClientSide) return null;
        if (train == null || train.graph == null || train.derailed) return null;
        if (train.speed == 0.0 || train.speedBeforeStall != null) return null;
        if (train.carriages == null || train.carriages.isEmpty()) return null;

        // Skip drilling/rolling trains.
        if ((getTrainRoles(train) & (ROLE_BREAKER | ROLE_ROLLER)) != 0) return null;

        boolean forward = train.speed > 0.0;
        Carriage endpoint = forward
                ? train.carriages.get(0)
                : train.carriages.get(train.carriages.size() - 1);
        if (endpoint == null) return null;

        CarriageContraptionEntity cce = endpoint.anyAvailableEntity();
        if (cce == null || cce.getContraption() == null) return null;

        TravellingPoint tp = forward ? endpoint.getLeadingPoint() : endpoint.getTrailingPoint();
        if (tp == null || tp.edge == null || tp.node1 == null || tp.node2 == null) return null;

        Vec3 rawDir = tp.edge.getDirection(forward);
        double hLen = Math.sqrt(rawDir.x * rawDir.x + rawDir.z * rawDir.z);
        if (hLen < 0.001) return null;
        double dirX = rawDir.x / hLen;
        double dirZ = rawDir.z / hLen;

        List<BlockPos> shell = getShellBlocks(cce.getContraption());
        if (shell.isEmpty()) return null;

        double step = Math.abs(train.speed) + 0.15;
        double railMinY = tp.getPosition(train.graph).y + 0.25;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        for (int i = 0, n = shell.size(); i < n; i++) {
            BlockPos local = shell.get(i);
            Vec3 worldCenter = cce.toGlobalVector(Vec3.atCenterOf(local), 1.0f);
            double nextX = worldCenter.x + dirX * step;
            double nextY = worldCenter.y;
            double nextZ = worldCenter.z + dirZ * step;
            if (nextY < railMinY) continue;

            cursor.set(nextX, nextY, nextZ);
            if (!level.isLoaded(cursor)) continue;
            BlockState state = level.getBlockState(cursor);
            if (state.isAir()) continue;
            if (state.getBlock() instanceof ITrackBlock) continue;
            if (!state.getCollisionShape(level, cursor).isEmpty()) {
                return cursor.immutable();
            }
        }
        return null;
    }

    // Stop before overlapping another train ahead (allow backing away freely).
    public static Train checkTrainHitboxCollisionAhead(Train train, Level level) {
        if (!RailwayConfig.blockCollisionEnabled || level == null || level.isClientSide) return null;
        if (train == null || train.graph == null || train.derailed) return null;
        if (train.speed == 0.0 || train.speedBeforeStall != null) return null;
        if (train.carriages == null || train.carriages.isEmpty()) return null;

        boolean forward = train.speed > 0.0;
        Carriage endpoint = forward
                ? train.carriages.get(0)
                : train.carriages.get(train.carriages.size() - 1);
        if (endpoint == null) return null;

        CarriageContraptionEntity cce = endpoint.anyAvailableEntity();
        if (cce == null || cce.getContraption() == null) return null;

        TravellingPoint tp = forward ? endpoint.getLeadingPoint() : endpoint.getTrailingPoint();
        if (tp == null || tp.edge == null || tp.node1 == null || tp.node2 == null) return null;

        Vec3 rawDir = tp.edge.getDirection(forward);
        double hLen = Math.sqrt(rawDir.x * rawDir.x + rawDir.z * rawDir.z);
        if (hLen < 0.001) return null;
        double dirX = rawDir.x / hLen;
        double dirZ = rawDir.z / hLen;

        List<BlockPos> myShell = getShellBlocks(cce.getContraption());
        if (myShell.isEmpty()) return null;

        double step = Math.abs(train.speed) + 0.05;
        Vec3 myPos = cce.position();

        for (Train other : Create.RAILWAYS.trains.values()) {
            if (other == null || other == train || other.carriages == null) continue;
            for (Carriage otherCar : other.carriages) {
                if (otherCar == null) continue;
                CarriageContraptionEntity otherCce = otherCar.anyAvailableEntity();
                if (otherCce == null || otherCce.level() != level || otherCce.getContraption() == null) continue;
                Vec3 otherPos = otherCce.position();
                double dx = otherPos.x - myPos.x;
                double dz = otherPos.z - myPos.z;
                if (dx * dx + dz * dz > 40.0 * 40.0) continue;

                // Only block if moving toward the other carriage (allows reversing out freely).
                if (dx * dirX + dz * dirZ <= 0.0) continue;

                var otherBlocks = otherCce.getContraption().getBlocks();
                if (otherBlocks == null || otherBlocks.isEmpty()) continue;

                // Check real block-to-block contact in the other carriage's local space.
                for (int i = 0, n = myShell.size(); i < n; i++) {
                    Vec3 p = cce.toGlobalVector(Vec3.atCenterOf(myShell.get(i)), 1.0f);
                    Vec3 nextWorld = new Vec3(p.x + dirX * step, p.y, p.z + dirZ * step);
                    Vec3 localInOther = otherCce.toLocalVector(nextWorld, 1.0f);
                    var info = otherBlocks.get(BlockPos.containing(localInOther));
                    if (info != null && !info.state().isAir()) {
                        return other;
                    }
                }
            }
        }
        return null;
    }

    public static void markDeployerPlacedRail(Train train, Level level) {
        if (train == null || level == null) return;
        LAST_RAIL_PLACE_TICK.put(train, level.getGameTime());
    }

    // Speed cap while laying rails or near an open end (-1 = no cap).
    public static double getActiveTrackLayerSpeedCap(Train train, Level level) {
        if (!RailwayConfig.smoothTrackLayerEnabled) return -1.0;
        if (train == null || level == null || !hasDeployer(train)) return -1.0;

        Long lastPlaced = LAST_RAIL_PLACE_TICK.get(train);
        if (lastPlaced != null) {
            long elapsed = level.getGameTime() - lastPlaced;
            if (elapsed >= 0 && elapsed <= ACTIVE_LAYING_MEMORY_TICKS) {
                return TRACK_LAYER_MAX_SPEED;
            }
        }

        if (isNearOpenTrackEnd(train)) {
            return TRACK_LAYER_MAX_SPEED;
        }
        return -1.0;
    }

    private static boolean isNearOpenTrackEnd(Train train) {
        if (train.graph == null || train.carriages == null || train.carriages.isEmpty()) return false;
        TrackGraph graph = train.graph;
        boolean forward = train.targetSpeed >= 0;
        Carriage endpointCarriage = forward
                ? train.carriages.get(0)
                : train.carriages.get(train.carriages.size() - 1);
        if (endpointCarriage == null) return false;
        TravellingPoint tp = forward ? endpointCarriage.getLeadingPoint() : endpointCarriage.getTrailingPoint();
        if (tp == null || tp.edge == null || tp.node1 == null || tp.node2 == null) return false;
        double remaining = forward ? tp.edge.getLength() - tp.position : tp.position;
        if (remaining > OPEN_END_SLOWDOWN_RANGE) return false;
        return !hasOutgoingEdge(graph, tp.node1, tp.node2, tp.edge, forward);
    }

    // Add rail and immediately reattach detached trains.
    public static TrackGraph onRailAddedAndReattach(ServerLevel level, BlockPos pos, BlockState state) {
        if (!RailwayConfig.smoothTrackLayerEnabled || Create.RAILWAYS.trains.isEmpty()) {
            return TrackPropagator.onRailAdded(level, pos, state);
        }
        List<Train> previouslyAttached = new ArrayList<>(Create.RAILWAYS.trains.size());
        for (Train train : Create.RAILWAYS.trains.values()) {
            if (train != null && train.graph != null) {
                previouslyAttached.add(train);
            }
        }

        TrackGraph result = TrackPropagator.onRailAdded(level, pos, state);

        for (int i = 0, n = previouslyAttached.size(); i < n; i++) {
            Train train = previouslyAttached.get(i);
            if (train.graph == null && train.migrationCooldown == 0) {
                train.reattachToTracks(level);
            }
        }
        return result;
    }

    // Force-clear blocked flags on all bogeys.
    public static void forceClearBlocked(Object trainObj) {
        if (!(trainObj instanceof Train train)) return;
        if (train.carriages != null) {
            for (Carriage carriage : train.carriages) {
                if (carriage == null) continue;
                carriage.blocked = false;
                TravellingPoint lp = carriage.getLeadingPoint();
                if (lp != null) lp.blocked = false;
                TravellingPoint tp = carriage.getTrailingPoint();
                if (tp != null) tp.blocked = false;
            }
        }
        train.status.trackOK();
    }

    public static void markImmediateRail(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null) return;
        IMMEDIATE_RAILS
                .computeIfAbsent(level.dimension(), k -> ConcurrentHashMap.newKeySet())
                .add(pos.immutable());
    }

    public static boolean consumeImmediateRail(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null) return false;
        Set<BlockPos> set = IMMEDIATE_RAILS.get(level.dimension());
        return set != null && set.remove(pos);
    }

    // Clear stale blocked flags if a new edge now exists.
    public static void clearBlockedIfRailConnected(Train train) {
        if (train == null || train.graph == null || train.carriages == null || train.carriages.isEmpty()) return;
        TrackGraph graph = train.graph;
        Carriage first = train.carriages.get(0);
        Carriage last = train.carriages.get(train.carriages.size() - 1);

        boolean cleared = false;
        if (first != null) {
            TravellingPoint lp = first.getLeadingPoint();
            if (lp != null && lp.blocked && hasOutgoingEdge(graph, lp.node1, lp.node2, lp.edge, true)) {
                lp.blocked = false;
                first.blocked = false;
                cleared = true;
            }
        }
        if (last != null) {
            TravellingPoint tp = last.getTrailingPoint();
            if (tp != null && tp.blocked && hasOutgoingEdge(graph, tp.node1, tp.node2, tp.edge, false)) {
                tp.blocked = false;
                last.blocked = false;
                cleared = true;
            }
        }
        if (cleared) {
            train.status.trackOK();
        }
    }

    private static boolean hasOutgoingEdge(TrackGraph graph, TrackNode node1, TrackNode node2, TrackEdge edge, boolean forward) {
        if (node1 == null || node2 == null || edge == null) return false;
        TrackNode tip = forward ? node2 : node1;
        TrackNode back = forward ? node1 : node2;
        Map<TrackNode, TrackEdge> conns = graph.getConnectionsFrom(tip);
        if (conns == null || conns.isEmpty()) return false;
        for (Map.Entry<TrackNode, TrackEdge> entry : conns.entrySet()) {
            TrackNode candidate = entry.getKey();
            if (candidate == back) continue;
            TrackEdge nextEdge = entry.getValue();
            if (nextEdge == null) continue;
            if (forward) {
                if (edge.canTravelTo(nextEdge)) return true;
            } else {
                Map<TrackNode, TrackEdge> reverseConns = graph.getConnectionsFrom(candidate);
                TrackEdge reverseEdge = reverseConns == null ? null : reverseConns.get(tip);
                if (reverseEdge != null && reverseEdge.canTravelTo(edge)) return true;
            }
        }
        return false;
    }
}
