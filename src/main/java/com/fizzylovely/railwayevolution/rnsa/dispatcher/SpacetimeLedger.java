package com.fizzylovely.railwayevolution.rnsa.dispatcher;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

// SpacetimeLedger - центральный 4D-журнал пространственно-временных
public class SpacetimeLedger {

    private static final SpacetimeLedger INSTANCE = new SpacetimeLedger();

    // ID ресурса (стрелка / ребро) -> Список активных временных окон
    private final ConcurrentHashMap<Long, List<SpacetimeSlot>> reservations = new ConcurrentHashMap<>();

    public static SpacetimeLedger getInstance() {
        return INSTANCE;
    }

    public enum ReservationResult {
        GRANTED,              // Слот успешно выдан, путь свободен
        WAIT_BEFORE_RESOURCE, // Слот занят старшим составом, нужно остановиться перед ресурсом
        ADAPT_SPEED           // Слот занят, но адаптация скорости позволит проехать без остановки
    }

    // Запрос бронирования временного интервала на ресурсе (стрелка или
    public ReservationResult requestSlot(long resourceId, UUID trainId, byte priority,
                                         long startTick, long endTick,
                                         double fromArc, double toArc) {
        List<SpacetimeSlot> slots = reservations.computeIfAbsent(resourceId, k -> new ArrayList<>(4));
        long expireBefore = startTick - 40;

        synchronized (slots) {
            // Single pass: remove expired slots and check conflicts before mutating
            for (int i = slots.size() - 1; i >= 0; i--) {
                SpacetimeSlot existing = slots.get(i);
                if (existing.endTick() < expireBefore) {
                    slots.remove(i);
                    continue;
                }
                if (existing.trainId().equals(trainId)) continue;

                if (existing.overlaps(startTick, endTick, fromArc, toArc)) {
                    if (existing.priority() > priority) {
                        return ReservationResult.WAIT_BEFORE_RESOURCE;
                    }
                    if (existing.priority() == priority && existing.startTick() < startTick) {
                        return ReservationResult.ADAPT_SPEED;
                    }
                }
            }

            // Single pass: remove previous slot of this train and evict
            for (int i = slots.size() - 1; i >= 0; i--) {
                SpacetimeSlot slot = slots.get(i);
                if (slot.trainId().equals(trainId)
                        || (slot.priority() < priority && slot.overlaps(startTick, endTick, fromArc, toArc))) {
                    slots.remove(i);
                }
            }

            slots.add(new SpacetimeSlot(resourceId, trainId, priority, startTick, endTick, fromArc, toArc));
        }
        return ReservationResult.GRANTED;
    }

    // Снять все бронирования поезда (например, при завершении маршрута или
    public void releaseAll(UUID trainId) {
        Iterator<Map.Entry<Long, List<SpacetimeSlot>>> it = reservations.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, List<SpacetimeSlot>> entry = it.next();
            List<SpacetimeSlot> list = entry.getValue();
            synchronized (list) {
                for (int i = list.size() - 1; i >= 0; i--) {
                    if (list.get(i).trainId().equals(trainId)) {
                        list.remove(i);
                    }
                }
                if (list.isEmpty()) {
                    it.remove();
                }
            }
        }
    }

    // Сброс всех броней (перезапуск сервера).
    public void clear() {
        reservations.clear();
    }
}
