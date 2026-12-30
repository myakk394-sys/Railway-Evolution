package com.fizzylovely.railwayevolution.ai.core;

import net.minecraft.world.phys.Vec3;

import java.util.List;

// ITrackEdge - абстракция ребра путевого графа.
public interface ITrackEdge {

    // Длина ребра (блоки).
    double getLength();

    // Является ли ребро кривым (BezierConnection с ненулевым поворотом).
    boolean isCurve();

    // Точки Bezier-кривой для swept-сканирования.
    List<Vec3> sampleCurve(int numSamples);

    // Identity-ref на нативный объект TrackEdge.
    Object getNativeRef();
}
