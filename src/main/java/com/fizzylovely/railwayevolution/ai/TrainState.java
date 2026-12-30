package com.fizzylovely.railwayevolution.ai;

// Finite State Machine states for a train's AI controller.
public enum TrainState {

    // Normal operation. Train follows its scheduled route on the correct
    CRUISING,

    // An obstacle has been detected. The train decelerates and evaluates
    ANALYZING_OBSTACLE,

    // The train has switched to the oncoming (opposite) track to bypass
    BYPASSING,

    // The train has stopped and is yielding right-of-way.
    YIELDING,

    // The obstacle has been passed. The train is actively searching for
    RETURNING,

    // The train has been stuck yielding for too long with no bypass
    REVERSING,

    // Traffic jam - the train is sandwiched between other trains (obstacle
    TRAFFIC_JAM,

    // Buffer-hold - the train has stopped because a forward obstacle is
    WAIT_FOR_CLEARANCE;

    // Whether this state means the train is on the wrong (oncoming) track.
    public boolean isOnOppositeTrack() {
        return this == BYPASSING || this == RETURNING;
    }

    // Whether the train should be decelerating in this state.
    public boolean shouldDecelerate() {
        return this == ANALYZING_OBSTACLE || this == YIELDING || this == TRAFFIC_JAM
                || this == WAIT_FOR_CLEARANCE;
    }

    // Whether the train is in an active maneuvering state (not just
    public boolean isManeuvering() {
        return this != CRUISING;
    }
}
