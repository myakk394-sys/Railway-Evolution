package com.fizzylovely.railwayevolution.ai;

// Multi-occupancy container for a single TrackEdge.
public final class EdgeOccupancy {

    // First controller registered on this edge.
    public TrainAIController first;

    // Second controller (if any). Null when count < 2.
    public TrainAIController second;

    // Number of controllers on this edge.
    public int count;

    // Reset for reuse from pool.
    public void clear() {
        first = null;
        second = null;
        count = 0;
    }

    // Register a controller on this edge.
    public void add(TrainAIController ctrl) {
        if (count == 0) {
            first = ctrl;
        } else if (count == 1) {
            second = ctrl;
        }
        count++;
    }
}
