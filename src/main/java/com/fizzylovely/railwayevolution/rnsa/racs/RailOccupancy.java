package com.fizzylovely.railwayevolution.rnsa.racs;

/**
 * RailOccupancy — представляет непрерывный отрезок рельса, занятый поездом.
 * Координаты выражены в истинной длине дуги (RACS — в метрах от начала ребра):
 * [from, to], где 0.0 <= from <= to <= edge.getLength().
 */
public record RailOccupancy(
    long edgeId,
    double from,
    double to
) {
    public RailOccupancy {
        if (from > to) {
            double temp = from;
            from = to;
            to = temp;
        }
    }

    /**
     * Проверяет пересечение двух отрезков на одном и том же ребре.
     */
    public boolean overlaps(long otherEdgeId, double otherFrom, double otherTo) {
        if (this.edgeId != otherEdgeId) return false;
        return Math.max(this.from, Math.min(otherFrom, otherTo)) < Math.min(this.to, Math.max(otherFrom, otherTo));
    }

    /**
     * Длина занятого участка на данном ребре.
     */
    public double length() {
        return Math.max(0.0, to - from);
    }
}
