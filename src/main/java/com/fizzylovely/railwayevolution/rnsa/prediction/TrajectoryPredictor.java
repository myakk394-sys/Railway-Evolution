package com.fizzylovely.railwayevolution.rnsa.prediction;

import com.fizzylovely.railwayevolution.rnsa.dispatcher.SpacetimeSlot;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * TrajectoryPredictor — прогнозирует траекторию поезда в пространстве и времени.
 * Использует кусочно-гладкую кинематику:
 *   - CRUISE: v = const
 *   - ACCELERATION: разгон до targetSpeed с ограничением maxSpeed
 *   - BRAKING: замедление до targetSpeed / 0
 *   - STOPPED: неподвижный поезд (резервирует текущую стоянку)
 *   - UNKNOWN: ручное управление игроком (динамический защитный пузырь)
 */
public class TrajectoryPredictor {

    /**
     * Построить прогноз временных слотов для приближающейся стрелки или перегона.
     *
     * @param trainId       UUID состава
     * @param priority      Уровень приоритета состава (0..6)
     * @param currentSpeed  Текущая скорость (блоков/тик)
     * @param targetSpeed   Желаемая скорость (блоков/тик)
     * @param maxSpeed      Максимальная скорость (блоков/тик)
     * @param accel         Ускорение (блоков/тик^2)
     * @param decel         Замедление (блоков/тик^2)
     * @param distToTarget  Расстояние по дуге рельса до точки входа на стрелку (блоков)
     * @param resourceLength Длина самого ресурса / зоны стрелки (блоков)
     * @param trainLength   Длина состава (блоков)
     * @param currentTick   Текущий игровой тик
     * @param resourceId    ID узла стрелки или ребра
     * @param isPlayer      Управляет ли поездом игрок
     */
    public static SpacetimeSlot predictJunctionSlot(
            UUID trainId,
            byte priority,
            double currentSpeed,
            double targetSpeed,
            double maxSpeed,
            double accel,
            double decel,
            double distToTarget,
            double resourceLength,
            double trainLength,
            long currentTick,
            long resourceId,
            boolean isPlayer
    ) {
        PredictionMode mode = determineMode(currentSpeed, targetSpeed, isPlayer);

        long arrivalTicks;
        long clearTicks;

        double vEff = Math.max(0.1, currentSpeed);

        switch (mode) {
            case UNKNOWN -> {
                // Игрок за рулём: динамический защитный пузырь
                // Бронируем немедленно от текущего тика до момента проезда тормозного пути + длины поезда
                double brakeDist = (currentSpeed * currentSpeed) / (2.0 * Math.max(0.01, decel));
                long totalTicksNeeded = (long) Math.ceil((distToTarget + resourceLength + trainLength + brakeDist) / vEff);
                arrivalTicks = 0;
                clearTicks = Math.max(30, totalTicksNeeded);
            }
            case STOPPED -> {
                // Поезд стоит: если он уже на стрелке (distToTarget <= 0), держим слот занятым
                if (distToTarget <= 0.5) {
                    arrivalTicks = 0;
                    clearTicks = 60; // Продлеваем бронь вперед на 3 секунды
                } else {
                    // Стоит перед стрелкой — на стрелку не въезжает
                    arrivalTicks = Long.MAX_VALUE / 2;
                    clearTicks = arrivalTicks + 10;
                }
            }
            case ACCELERATION -> {
                // Рассчитываем время с учётом разгона
                double a = Math.max(0.005, accel);
                double tToMax = (maxSpeed - currentSpeed) / a;
                double dAccel = currentSpeed * tToMax + 0.5 * a * tToMax * tToMax;

                if (distToTarget <= dAccel) {
                    // Достигнет стрелки ещё на этапе разгона: d = v0*t + 0.5*a*t^2 -> решаем квадратное уравнение
                    double disc = currentSpeed * currentSpeed + 2.0 * a * distToTarget;
                    arrivalTicks = (long) Math.ceil((-currentSpeed + Math.sqrt(Math.max(0, disc))) / a);
                } else {
                    // Разгонится до максимума, остаток пути пролетит на maxSpeed
                    double remDist = distToTarget - dAccel;
                    arrivalTicks = (long) Math.ceil(tToMax + (remDist / Math.max(0.1, maxSpeed)));
                }

                // Время полного освобождения стрелки хвостом
                double totalSpan = resourceLength + trainLength;
                clearTicks = arrivalTicks + (long) Math.ceil(totalSpan / Math.max(0.2, maxSpeed)) + 5; // +5 запас
            }
            case BRAKING -> {
                // Поезд тормозит: используем среднюю скорость
                double avgSpeed = Math.max(0.1, (currentSpeed + targetSpeed) * 0.5);
                arrivalTicks = (long) Math.ceil(distToTarget / avgSpeed);
                double totalSpan = resourceLength + trainLength;
                clearTicks = arrivalTicks + (long) Math.ceil(totalSpan / Math.max(0.1, targetSpeed)) + 10;
            }
            case CRUISE -> {
                // Крейсерская скорость: чистая равномерная физика t = S / v
                arrivalTicks = (long) Math.ceil(distToTarget / vEff);
                double totalSpan = resourceLength + trainLength;
                clearTicks = arrivalTicks + (long) Math.ceil(totalSpan / vEff) + 4; // +4 тика запас безопасности
            }
            default -> {
                arrivalTicks = (long) Math.ceil(distToTarget / vEff);
                double totalSpan = resourceLength + trainLength;
                clearTicks = arrivalTicks + (long) Math.ceil(totalSpan / vEff) + 4;
            }
        }

        long startTick = currentTick + arrivalTicks;
        long endTick = currentTick + clearTicks;

        return new SpacetimeSlot(resourceId, trainId, priority, startTick, endTick, -1.0, -1.0);
    }

    private static PredictionMode determineMode(double currentSpeed, double targetSpeed, boolean isPlayer) {
        if (isPlayer) return PredictionMode.UNKNOWN;
        if (currentSpeed < 0.02 && Math.abs(targetSpeed) < 0.02) return PredictionMode.STOPPED;
        if (targetSpeed > currentSpeed + 0.05) return PredictionMode.ACCELERATION;
        if (targetSpeed < currentSpeed - 0.05) return PredictionMode.BRAKING;
        return PredictionMode.CRUISE;
    }
}
