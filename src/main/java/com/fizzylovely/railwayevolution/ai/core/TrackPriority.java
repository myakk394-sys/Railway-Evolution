package com.fizzylovely.railwayevolution.ai.core;

// Conservative priority classification for an approach to a
public enum TrackPriority {
    UNKNOWN,
    MAINLINE,
    SECONDARY;

    public boolean isMainline() {
        return this == MAINLINE;
    }

    public boolean isSecondaryBranch() {
        return this == SECONDARY;
    }
}
