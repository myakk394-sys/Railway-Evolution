package com.fizzylovely.railwayevolution.rnsa.racs;

import java.util.List;
import java.util.UUID;

/**
 * TrainFootprint — представляет полный многозвенный физический след состава на рельсах.
 * Если состав пересекает стрелку или лежит на нескольких рёбрах графа,
 * все покрываемые им отрезки хранятся в spans.
 */
public record TrainFootprint(
    UUID trainId,
    List<RailOccupancy> spans
) {
    /**
     * Проверяет, перекрывает ли тело поезда данный участок рельса.
     */
    public boolean overlaps(long edgeId, double from, double to) {
        if (spans == null || spans.isEmpty()) return false;
        for (RailOccupancy span : spans) {
            if (span.overlaps(edgeId, from, to)) return true;
        }
        return false;
    }

    /**
     * Физически ли поезд находится хотя бы частью вагонов на указанном ребре.
     */
    public boolean occupiesEdge(long edgeId) {
        if (spans == null || spans.isEmpty()) return false;
        for (RailOccupancy span : spans) {
            if (span.edgeId() == edgeId) return true;
        }
        return false;
    }

    /**
     * Суммарная длина состава по всем занятым участкам ребер.
     */
    public double totalLength() {
        if (spans == null || spans.isEmpty()) return 0.0;
        double sum = 0.0;
        for (RailOccupancy span : spans) {
            sum += span.length();
        }
        return sum;
    }
}
