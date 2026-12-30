package com.fizzylovely.railwayevolution.ai.core;

import com.fizzylovely.railwayevolution.ai.priority.TrainPriorityLevel;
import com.fizzylovely.railwayevolution.ai.priority.TrainPriorityRegistry;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;

// ITrainHandle - единственная абстракция поезда для AI-ядра.
public interface ITrainHandle {


    // Идентификация

    // UUID поезда (совпадает с Create's Train.id).
    UUID getId();

    // Отображаемое имя поезда (для отладки/UI).
    String getDisplayName();


    // Кинематика

    // Текущая скорость в блоках/тик. Знак: + = вперёд по оси навигации.
    double getSpeed();

    // Установить скорость. Только для AI-контролируемых поездов.
    void setSpeed(double speed);

    // Максимальная скорость (блоков/тик) при текущем конфиге.
    double getMaxSpeed();

    // Ускорение/замедление (блоков/тик²) из конфига Create.
    double getAcceleration();

    // Текущий дроссель (0.0 - 1.0).
    double getThrottle();

    // Установить дроссель. No-op для PlayerTrainHandle.
    void setThrottle(double throttle);


    // Статус

    // Поезд сошёл с рельс (derailed).
    boolean isDerailed();

    // Поезд заблокирован (конец пути, тупик).
    boolean isBlocked();

    // Поезд управляется игроком прямо сейчас.
    boolean isPlayerControlled();

    // UUID игрока, управляющего поездом. {@code null} если никто не
    @Nullable
    UUID getControllingPlayerUUID();


    // Навигация

    // Расстояние до конечной точки маршрута (блоки). 0 если нет маршрута.
    double getDistanceToDestination();

    // Поезд имеет активный маршрут к станции.
    boolean hasDestination();

    // Create ожидает зелёного сигнала.
    boolean isWaitingForSignal();

    // Расстояние до блокирующего сигнала (блоки). Double.MAX_VALUE если нет.
    double getDistanceToSignal();


    // Граф и позиция

    // Поезд находится на TrackGraph (не в процессе миграции).
    boolean isOnGraph();

    // Позиция ведущей тележки в мировых координатах.
    @Nullable
    Vec3 getLeadingPosition();

    // Позиция хвостовой тележки в мировых координатах.
    @Nullable
    Vec3 getTrailingPosition();

    // Все якорные точки тележек (для подсчёта длины состава).
    List<Vec3> getAllBogeyPositions();

    // Суммарная длина состава в блоках (от головы до хвоста).
    double getTotalLength();

    // Граф путей, к которому привязан поезд.
    @Nullable
    ITrainGraph getGraph();

    // Идентификатор ведущего ребра (object identity из TrackGraph).
    @Nullable
    Object getLeadingEdgeRef();

    // Узел node1 ведущей TravellingPoint.
    @Nullable
    Object getLeadingNode1Ref();

    // Узел node2 ведущей TravellingPoint (направление движения).
    @Nullable
    Object getLeadingNode2Ref();

    // Позиция на ведущем ребре (0..edgeLength).
    double getLeadingEdgePosition();

    // Trailing carriage graph data for PerceptionEngine

    // Идентификатор хвостового ребра (object identity).
    @Nullable
    Object getTrailingEdgeRef();

    // Узел node1 хвостовой TravellingPoint.
    @Nullable
    Object getTrailingNode1Ref();

    // Узел node2 хвостовой TravellingPoint.
    @Nullable
    Object getTrailingNode2Ref();

    // Позиция на хвостовом ребре (0..edgeLength).
    double getTrailingEdgePosition();

    // UUID занятых signal groups (для isOnSameTrack проверки).
    List<UUID> getOccupiedSignalGroups();


    // Управляющие команды (только для AI-поездов)

    // Пробудить навигацию Create (снять паузу ScheduleRuntime).
    void resumeNavigation();

    // Отменить активный маршрут (cancelNavigation).
    void cancelNavigation();

    // Полная аварийная остановка
    void forceStop();

    // Восстановить полный дроссель (1.0).
    void restoreFullThrottle();


    // Приоритет

    // Эффективный уровень приоритета поезда.
    default TrainPriorityLevel getPriority() {
        return TrainPriorityRegistry.getInstance().getEffectivePriority(getId());
    }

    // Возвращает true, если поезд должен полностью игнорировать другое
    default boolean shouldIgnoreObstacle(java.util.UUID otherTrainId) {
        com.fizzylovely.railwayevolution.ai.TrainAIManager mgr =
                com.fizzylovely.railwayevolution.ai.TrainAIManager.getInstance();
        if (mgr != null) {
            com.fizzylovely.railwayevolution.ai.TrainAIController ctrl = mgr.getController(getId());
            return ctrl != null && ctrl.isIgnoringDisputedTrain(otherTrainId);
        }
        return false;
    }
}
