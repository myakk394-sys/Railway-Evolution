package com.fizzylovely.railwayevolution.ai.state;

import com.fizzylovely.railwayevolution.ai.core.TrainControlContext;
import org.jetbrains.annotations.Nullable;

// TrainControlState - интерфейс одного состояния конечного автомата.
public interface TrainControlState {

    TrainStateId getId();

    // Вход в состояние. Инициализируй таймеры, логируй переход.
    void onEnter(TrainControlContext ctx);

    // Выход из состояния. Освобождай ресурсы, сбрасывай таймеры.
    void onExit(TrainControlContext ctx);

    // Основной тик состояния.
    @Nullable
    TrainStateId tick(TrainControlContext ctx);

    // Допускает ли это состояние мгновенный перехват Player Override?
    default boolean allowsPlayerOverride(TrainControlContext ctx) {
        return true;
    }
}
