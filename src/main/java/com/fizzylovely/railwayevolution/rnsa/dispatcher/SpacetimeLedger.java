package com.fizzylovely.railwayevolution.rnsa.dispatcher;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * SpacetimeLedger — центральный 4D-журнал пространственно-временных бронирований.
 * Гарантирует отсутствие дедлоков и взаимных блокировок на стрелках и перегонах.
 */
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

    /**
     * Запрос бронирования временного интервала на ресурсе (стрелка или ребро).
     */
    public ReservationResult requestSlot(long resourceId, UUID trainId, byte priority,
                                         long startTick, long endTick,
                                         double fromArc, double toArc) {
        List<SpacetimeSlot> slots = reservations.computeIfAbsent(resourceId, k -> new CopyOnWriteArrayList<>());

        // Очистка устаревших слотов ресурса (старше 40 тиков назад)
        slots.removeIf(slot -> slot.endTick() < startTick - 40);

        for (SpacetimeSlot existing : slots) {
            if (existing.trainId().equals(trainId)) continue;

            if (existing.overlaps(startTick, endTick, fromArc, toArc)) {
                // Если у другого состава приоритет выше
                if (existing.priority() > priority) {
                    return ReservationResult.WAIT_BEFORE_RESOURCE;
                }
                // Если равны, но другой поезд забронировал окно раньше
                if (existing.priority() == priority && existing.startTick() < startTick) {
                    return ReservationResult.ADAPT_SPEED;
                }
            }
        }

        // Конфликтов нет (или они уступают нам по приоритету) — бронируем временное окно
        // 1. Очищаем старую бронь этого же поезда на этом ресурсе
        slots.removeIf(slot -> slot.trainId().equals(trainId));
        // 2. Вытесняем составы с меньшим приоритетом, если их интервал перекрывается с нашим
        slots.removeIf(slot -> !slot.trainId().equals(trainId) && slot.priority() < priority && slot.overlaps(startTick, endTick, fromArc, toArc));

        slots.add(new SpacetimeSlot(resourceId, trainId, priority, startTick, endTick, fromArc, toArc));
        return ReservationResult.GRANTED;
    }

    /**
     * Снять все бронирования поезда (например, при завершении маршрута или удалении).
     */
    public void releaseAll(UUID trainId) {
        for (List<SpacetimeSlot> list : reservations.values()) {
            list.removeIf(slot -> slot.trainId().equals(trainId));
        }
    }

    /**
     * Сброс всех броней (перезапуск сервера).
     */
    public void clear() {
        reservations.clear();
    }
}
