package com.fizzylovely.railwayevolution.rnsa.roe;

import com.fizzylovely.railwayevolution.rnsa.racs.RailOccupancy;
import com.fizzylovely.railwayevolution.rnsa.racs.TrainFootprint;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

// Rail Occupancy Engine (ROE) - подсистема учета физической занятости
public class RailOccupancyEngine {

    private static final RailOccupancyEngine INSTANCE = new RailOccupancyEngine();

    // trainId -> Текущий физический след состава (все занятые рёбра)
    private final ConcurrentHashMap<UUID, TrainFootprint> physicalOccupancy = new ConcurrentHashMap<>();
    // edgeId -> множество trainId, физически находящихся на данном ребре
    private final ConcurrentHashMap<Long, Set<UUID>> edgeIndex = new ConcurrentHashMap<>();

    public static RailOccupancyEngine getInstance() {
        return INSTANCE;
    }

    // Обновляет физический след поезда на текущий тик.
    public void updatePhysicalFootprint(UUID trainId, List<RailOccupancy> currentSpans) {
        TrainFootprint prev = physicalOccupancy.get(trainId);

        if (currentSpans == null || currentSpans.isEmpty()) {
            if (prev != null && prev.spans() != null) {
                for (RailOccupancy span : prev.spans()) {
                    removeFromEdgeIndex(span.edgeId(), trainId);
                }
            }
            physicalOccupancy.remove(trainId);
            return;
        }

        TrainFootprint fp = new TrainFootprint(trainId, currentSpans);
        physicalOccupancy.put(trainId, fp);

        // Fast path: if the exact same edge IDs are occupied, skip edgeIndex
        if (prev != null && prev.spans() != null && sameEdgeIds(prev.spans(), currentSpans)) {
            return;
        }

        if (prev != null && prev.spans() != null) {
            for (RailOccupancy span : prev.spans()) {
                removeFromEdgeIndex(span.edgeId(), trainId);
            }
        }
        for (RailOccupancy span : currentSpans) {
            edgeIndex.computeIfAbsent(span.edgeId(), k -> ConcurrentHashMap.newKeySet()).add(trainId);
        }
    }

    private void removeFromEdgeIndex(long edgeId, UUID trainId) {
        Set<UUID> trains = edgeIndex.get(edgeId);
        if (trains != null) {
            trains.remove(trainId);
            if (trains.isEmpty()) {
                edgeIndex.remove(edgeId, trains);
            }
        }
    }

    private static boolean sameEdgeIds(List<RailOccupancy> a, List<RailOccupancy> b) {
        int size = a.size();
        if (size != b.size()) return false;
        for (int i = 0; i < size; i++) {
            if (a.get(i).edgeId() != b.get(i).edgeId()) return false;
        }
        return true;
    }

    // Получить фактический след поезда.
    public TrainFootprint getFootprint(UUID trainId) {
        return physicalOccupancy.get(trainId);
    }

    public boolean isPhysicallyClear(long edgeId, UUID excludingTrainId) {
        Set<UUID> trains = edgeIndex.get(edgeId);
        if (trains == null || trains.isEmpty()) return true;
        for (UUID trainId : trains) {
            if (trainId.equals(excludingTrainId)) continue;
            return false; // Хвост чужого поезда ещё здесь!
        }
        return true;
    }

    // Проверяет физическое пересечение с любым другим составом на указанном
    public boolean checkPhysicalOverlap(long edgeId, double from, double to, UUID excludingTrainId) {
        Set<UUID> trains = edgeIndex.get(edgeId);
        if (trains == null || trains.isEmpty()) return false;
        for (UUID trainId : trains) {
            if (trainId.equals(excludingTrainId)) continue;
            TrainFootprint fp = physicalOccupancy.get(trainId);
            if (fp != null && fp.overlaps(edgeId, from, to)) {
                return true;
            }
        }
        return false;
    }

    // Очистка данных поезда при его удалении.
    public void remove(UUID trainId) {
        TrainFootprint prev = physicalOccupancy.remove(trainId);
        if (prev != null && prev.spans() != null) {
            for (RailOccupancy span : prev.spans()) {
                removeFromEdgeIndex(span.edgeId(), trainId);
            }
        }
    }

    // Полная очистка при рестарте мира.
    public void clear() {
        physicalOccupancy.clear();
        edgeIndex.clear();
    }
}
