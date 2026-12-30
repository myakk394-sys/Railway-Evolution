package com.fizzylovely.railwayevolution.ai;

import com.fizzylovely.railwayevolution.CreateRailwayMod;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

// Global registry of all stopped and crashed trains.
public class StoppedTrainRegistry {

    private static final StoppedTrainRegistry INSTANCE = new StoppedTrainRegistry();

    // Reused entry updated in place while a train remains stopped.
    public static class StoppedTrain {
        public final UUID trainId;
        public Vec3 precisePosition;   // sub-block accurate position
        public BlockPos blockPosition; // block-level position
        public int trainLength;        // total length in blocks
        public double headingX;        // normalized heading vector
        public double headingZ;
        public boolean derailed;       // true = crashed/derailed train
        public final long stoppedSinceTick;  // game tick when the train first stopped
        public Object graphRef;        // Train.graph reference for same-network filtering

        public StoppedTrain(UUID trainId, Vec3 precisePosition, BlockPos blockPosition,
                            int trainLength, double headingX, double headingZ,
                            boolean derailed, long stoppedSinceTick, Object graphRef) {
            this.trainId = trainId;
            this.precisePosition = precisePosition;
            this.blockPosition = blockPosition;
            this.trainLength = trainLength;
            this.headingX = headingX;
            this.headingZ = headingZ;
            this.derailed = derailed;
            this.stoppedSinceTick = stoppedSinceTick;
            this.graphRef = graphRef;
        }

        void update(Vec3 precisePosition, BlockPos blockPosition, int trainLength,
                    double headingX, double headingZ, boolean derailed, Object graphRef) {
            this.precisePosition = precisePosition;
            this.blockPosition = blockPosition;
            this.trainLength = trainLength;
            this.headingX = headingX;
            this.headingZ = headingZ;
            this.derailed = derailed;
            this.graphRef = graphRef;
        }
    }

    // distance comparator - reused across getNearby() calls.
    private static final class DistanceComparator implements java.util.Comparator<StoppedTrain> {
        Vec3 origin;
        @Override
        public int compare(StoppedTrain a, StoppedTrain b) {
            Vec3 pa = a.precisePosition != null ? a.precisePosition : Vec3.atCenterOf(a.blockPosition);
            Vec3 pb = b.precisePosition != null ? b.precisePosition : Vec3.atCenterOf(b.blockPosition);
            return Double.compare(origin.distanceToSqr(pa), origin.distanceToSqr(pb));
        }
    }
    private static final DistanceComparator DIST_CMP = new DistanceComparator();

    private final ConcurrentHashMap<UUID, StoppedTrain> registry = new ConcurrentHashMap<>();

    public static StoppedTrainRegistry getInstance() {
        return INSTANCE;
    }

    // Called every tick by each TrainAIController after updateTrainData().
    public void update(UUID trainId, double speed, Vec3 precisePosition,
                       BlockPos blockPosition, int trainLength,
                       double headingX, double headingZ,
                       boolean derailed, long currentTick, Object graphRef) {
        if (precisePosition == null && blockPosition == null) {
            // No position data yet - can't register
            return;
        }

        if (speed < 0.02 || derailed) {
            // Train is stopped or crashed -> register/update
            StoppedTrain existing = registry.get(trainId);
            long stoppedSince = (existing != null) ? existing.stoppedSinceTick : currentTick;
            if (existing == null) {
                registry.put(trainId, new StoppedTrain(
                        trainId, precisePosition, blockPosition,
                        trainLength, headingX, headingZ,
                        derailed, stoppedSince, graphRef));
            } else {
                existing.update(precisePosition, blockPosition, trainLength,
                        headingX, headingZ, derailed, graphRef);
            }
        } else {
            // Train is moving -> remove from registry
            if (registry.remove(trainId) != null && com.fizzylovely.railwayevolution.config.RailwayConfig.loggingEnabled) {
                CreateRailwayMod.aiDebug(
                        "[Registry] Train {} started moving — removed from stopped DB",
                        trainId.toString().substring(0, 8));
            }
        }
    }

    // Remove a train from the registry (called on train
    public void remove(UUID trainId) {
        registry.remove(trainId);
    }

    // Find all stopped/crashed trains within `range` blocks of `position`.
    public List<StoppedTrain> getNearby(Vec3 position, double range,
                                        UUID excludeId, Object graphRef) {
        if (position == null || registry.isEmpty()) return List.of();

        List<StoppedTrain> result = null;
        double rangeSq = range * range;

        for (StoppedTrain st : registry.values()) {
            if (st.trainId.equals(excludeId)) continue;

            // Same-graph filter: different railway networks can't block each other
            if (graphRef != null && st.graphRef != null && graphRef != st.graphRef) continue;

            Vec3 stPos = st.precisePosition;
            if (stPos == null && st.blockPosition != null) {
                stPos = Vec3.atCenterOf(st.blockPosition);
            }
            if (stPos == null) continue;

            double distSq = position.distanceToSqr(stPos);
            if (distSq <= rangeSq) {
                if (result == null) result = new ArrayList<>(4);
                result.add(st);
            }
        }

        if (result == null) return List.of();
        if (result.size() > 1) {
            DIST_CMP.origin = position;
            result.sort(DIST_CMP);
        }

        return result;
    }

    // Check if a specific train is registered as stopped/crashed.
    public boolean isStopped(UUID trainId) {
        return registry.containsKey(trainId);
    }

    // Get a specific stopped train entry (or null if not registered).
    public StoppedTrain get(UUID trainId) {
        return registry.get(trainId);
    }

    // Get all registered stopped/crashed trains.
    public Collection<StoppedTrain> getAll() {
        return registry.values();
    }

    // Get count of registered stopped trains.
    public int size() {
        return registry.size();
    }

    // Clear all entries (called on server stop / world unload).
    public void clear() {
        registry.clear();
    }
}
