package com.fizzylovely.railwayevolution.rnsa.roe;

import com.fizzylovely.railwayevolution.rnsa.racs.RailOccupancy;
import com.fizzylovely.railwayevolution.rnsa.racs.TrainFootprint;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Rail Occupancy Engine (ROE) — подсистема учета физической занятости путей.
 * Реализует:
 *   Layer 1 — Physical Occupancy: точное местоположение всех вагонов прямо сейчас.
 *   Layer 3 — Safety Validation: блокировка освобождения стрелок и перегонов,
 *             если хвост состава физически ещё не покинул ресурс.
 */
public class RailOccupancyEngine {

    private static final RailOccupancyEngine INSTANCE = new RailOccupancyEngine();

    // trainId -> Текущий физический след состава (все занятые рёбра)
    private final ConcurrentHashMap<UUID, TrainFootprint> physicalOccupancy = new ConcurrentHashMap<>();
    // edgeId -> множество trainId, физически находящихся на данном ребре (индекс для O(1) поиска)
    private final ConcurrentHashMap<Long, Set<UUID>> edgeIndex = new ConcurrentHashMap<>();

    public static RailOccupancyEngine getInstance() {
        return INSTANCE;
    }

    /**
     * Layer 1: Обновляет физический след поезда на текущий тик.
     * Вызывается из контроллера на основе реальных TravellingPoint тележек Create.
     */
    public void updatePhysicalFootprint(UUID trainId, List<RailOccupancy> currentSpans) {
        TrainFootprint prev = physicalOccupancy.get(trainId);
        if (prev != null && prev.spans() != null) {
            for (RailOccupancy span : prev.spans()) {
                Set<UUID> trains = edgeIndex.get(span.edgeId());
                if (trains != null) {
                    trains.remove(trainId);
                    if (trains.isEmpty()) {
                        edgeIndex.remove(span.edgeId(), trains);
                    }
                }
            }
        }

        if (currentSpans == null || currentSpans.isEmpty()) {
            physicalOccupancy.remove(trainId);
        } else {
            TrainFootprint fp = new TrainFootprint(trainId, currentSpans);
            physicalOccupancy.put(trainId, fp);
            for (RailOccupancy span : currentSpans) {
                edgeIndex.computeIfAbsent(span.edgeId(), k -> ConcurrentHashMap.newKeySet()).add(trainId);
            }
        }
    }

    /**
     * Получить фактический след поезда.
     */
    public TrainFootprint getFootprint(UUID trainId) {
        return physicalOccupancy.get(trainId);
    }

    /**
     * Layer 3 (Safety Validation):
     * Проверяет, физически ли свободен ресурс (стрелка или ребро).
     * Даже если по 4D-прогнозу поезд должен был уехать, но его последний вагон ещё
     * находится на ребре edgeId, ресурс считается занятым!
     */
    public boolean isPhysicallyClear(long edgeId, UUID excludingTrainId) {
        Set<UUID> trains = edgeIndex.get(edgeId);
        if (trains == null || trains.isEmpty()) return true;
        for (UUID trainId : trains) {
            if (trainId.equals(excludingTrainId)) continue;
            return false; // Хвост чужого поезда ещё здесь!
        }
        return true;
    }

    /**
     * Проверяет физическое пересечение с любым другим составом на указанном участке.
     */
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

    /**
     * Очистка данных поезда при его удалении.
     */
    public void remove(UUID trainId) {
        TrainFootprint prev = physicalOccupancy.remove(trainId);
        if (prev != null && prev.spans() != null) {
            for (RailOccupancy span : prev.spans()) {
                Set<UUID> trains = edgeIndex.get(span.edgeId());
                if (trains != null) {
                    trains.remove(trainId);
                    if (trains.isEmpty()) {
                        edgeIndex.remove(span.edgeId(), trains);
                    }
                }
            }
        }
    }

    /**
     * Полная очистка при рестарте мира.
     */
    public void clear() {
        physicalOccupancy.clear();
        edgeIndex.clear();
    }
}
