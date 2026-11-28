package com.fizzylovely.railwayevolution.rnsa.dispatcher;

import java.util.UUID;

/**
 * SpacetimeSlot — временной слот бронирования рельсового ресурса (стрелки или ребра).
 * Представляет отрезок времени [startTick, endTick] на ресурсе resourceId.
 */
public record SpacetimeSlot(
    long resourceId,
    UUID trainId,
    byte priority,
    long startTick,
    long endTick,
    double fromArc,
    double toArc
) {
    /**
     * Проверяет пересечение во времени с другим интервалом.
     */
    public boolean overlapsTime(long reqStart, long reqEnd) {
        return Math.max(this.startTick, reqStart) < Math.min(this.endTick, reqEnd);
    }

    /**
     * Проверяет пересечение и во времени, и по метрам дуги рельса.
     */
    public boolean overlaps(long reqStart, long reqEnd, double reqFrom, double reqTo) {
        if (!overlapsTime(reqStart, reqEnd)) return false;
        // Для точечных ресурсов (узлы стрелок) метры дуги равны -1, достаточно пересечения во времени
        if (fromArc < 0 || reqFrom < 0) return true;
        return Math.max(this.fromArc, reqFrom) < Math.min(this.toArc, reqTo);
    }
}
