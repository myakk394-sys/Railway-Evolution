package com.fizzylovely.railwayevolution.ai;

import java.util.IdentityHashMap;

// Global per-tick scan maps (, updated ) - built once by
public final class TrainScanMaps {

// EdgeOccupancy pool (ation)
    private static final int POOL_SIZE = 128;
    private final EdgeOccupancy[] pool = new EdgeOccupancy[POOL_SIZE];
    private int poolPtr = 0;

    public TrainScanMaps() {
        for (int i = 0; i < POOL_SIZE; i++) {
            pool[i] = new EdgeOccupancy();
        }
    }

    // Acquire a cleared EdgeOccupancy from the pool.
    public EdgeOccupancy acquireOccupancy() {
        EdgeOccupancy occ = pool[poolPtr % POOL_SIZE];
        occ.clear();
        poolPtr++;
        return occ;
    }

// Maps

    // edge (identity) -> EdgeOccupancy with all controllers on this edge.
    public final IdentityHashMap<Object, EdgeOccupancy> edgeToTrain = new IdentityHashMap<>();

    // reverse edge (identity) -> controller traveling in the opposite
    public final IdentityHashMap<Object, TrainAIController> reverseEdgeMap = new IdentityHashMap<>();

    // junction node -> approaching controller from a side branch.
    public final IdentityHashMap<Object, TrainAIController> junctionApproachMap = new IdentityHashMap<>();

    // junction node -> physical distance from approaching controller to the
    public final IdentityHashMap<Object, Double> junctionApproachDist = new IdentityHashMap<>();

    // Wipe all maps and reset pool pointer for re-population on the next
    public void clear() {
        edgeToTrain.clear();
        reverseEdgeMap.clear();
        junctionApproachMap.clear();
        junctionApproachDist.clear();
        poolPtr = 0;
    }
}
