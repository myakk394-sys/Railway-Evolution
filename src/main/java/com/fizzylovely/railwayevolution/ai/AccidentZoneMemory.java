package com.fizzylovely.railwayevolution.ai;

import com.fizzylovely.railwayevolution.CreateRailwayMod;
import net.minecraft.core.BlockPos;

import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

// AccidentZoneMemory - remembers where near-collisions
public class AccidentZoneMemory {

    private static AccidentZoneMemory instance;

    // How many ticks an accident zone stays active (default 60 seconds =
    private static final long ZONE_TTL_TICKS = 1200L;

    // Radius (in blocks) within which a train position is considered "in
    public static final double ZONE_RADIUS = 20.0;

    // Minimum forced stop distance when approaching an accident zone
    public static final double ZONE_STOP_DISTANCE = 15.0;

    private static final class Zone {
        final BlockPos pos;
        final UUID registeredBy;
        long expiryTick;

        Zone(BlockPos pos, UUID registeredBy, long currentTick) {
            this.pos = pos;
            this.registeredBy = registeredBy;
            this.expiryTick = currentTick + ZONE_TTL_TICKS;
        }

        void refresh(long currentTick) {
            this.expiryTick = currentTick + ZONE_TTL_TICKS;
        }
    }

    // UUID -> Zone for currently active accident zones.
    private final Map<UUID, Zone> zones = new ConcurrentHashMap<>();

    private AccidentZoneMemory() {}

    public static AccidentZoneMemory getInstance() {
        if (instance == null) instance = new AccidentZoneMemory();
        return instance;
    }

    public static void reset() {
        instance = new AccidentZoneMemory();
    }

    // Register an accident zone at the given position.
    public void register(UUID trainId, BlockPos pos, long currentTick) {
        Zone existing = zones.get(trainId);
        if (existing != null) {
            existing.refresh(currentTick);
            return;
        }
        zones.put(trainId, new Zone(pos, trainId, currentTick));
        CreateRailwayMod.LOGGER.info("[AccidentZone] Zone registered by train {} at {} (active {}s)",
                trainId.toString().substring(0, 8),
                pos.toShortString(),
                ZONE_TTL_TICKS / 20);
    }

    // Clear the accident zone registered by this train (it has moved away /
    public void clear(UUID trainId) {
        if (zones.remove(trainId) != null) {
            CreateRailwayMod.LOGGER.debug("[AccidentZone] Zone cleared for train {}",
                    trainId.toString().substring(0, 8));
        }
    }

    // Check if the given position is near any active accident zone
    public double distanceToNearestZone(BlockPos pos, UUID ignoredTrainId, long currentTick) {
        double closestSq = -1;
        for (Zone zone : zones.values()) {
            if (zone.expiryTick < currentTick) continue;
            if (ignoredTrainId != null && ignoredTrainId.equals(zone.registeredBy)) continue;

            double dx = pos.getX() - zone.pos.getX();
            double dy = pos.getY() - zone.pos.getY();
            double dz = pos.getZ() - zone.pos.getZ();
            double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq <= ZONE_RADIUS * ZONE_RADIUS) {
                if (closestSq < 0 || distSq < closestSq) closestSq = distSq;
            }
        }
        return closestSq < 0 ? -1 : Math.sqrt(closestSq);
    }

    // Purge expired zones. Call periodically from server tick.
    public void cleanupExpired(long currentTick) {
        Iterator<Map.Entry<UUID, Zone>> it = zones.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Zone> entry = it.next();
            if (entry.getValue().expiryTick < currentTick) {
                CreateRailwayMod.LOGGER.debug("[AccidentZone] Zone expired for train {}",
                        entry.getKey().toString().substring(0, 8));
                it.remove();
            }
        }
    }

    public int getActiveZoneCount() {
        return zones.size();
    }
}
