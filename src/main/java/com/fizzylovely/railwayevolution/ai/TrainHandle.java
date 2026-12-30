package com.fizzylovely.railwayevolution.ai;

// Lightweight marker for a train stored in per-edge occupancy data.
public interface TrainHandle {

    // Owning controller used by edge-occupancy diagnostics and indexing.
    TrainAIController controller();
}
