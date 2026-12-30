package com.fizzylovely.railwayevolution.rnsa.prediction;

// PredictionMode - режим кинематического прогноза траектории поезда.
public enum PredictionMode {
    // Поезд следует на стабильной крейсерской скорости (v = const).
    CRUISE,

    // Поезд разгоняется до целевой скорости с учётом ускорения и потолка
    ACCELERATION,

    // Поезд плавно замедляется до остановки или целевой скорости (v(t) ->
    BRAKING,

    // Поезд полностью неподвижен (на станции, погрузке или у стоп-линии).
    STOPPED,

    // Непредсказуемый режим (ручное управление игроком, маневры, сход с
    UNKNOWN;

    public boolean isPredictable() {
        return this != UNKNOWN;
    }
}
