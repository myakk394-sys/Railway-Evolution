package com.fizzylovely.railwayevolution.ai.core;

import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;

// ITrainGraph - абстракция графа путей для BFS в PerceptionEngine.
public interface ITrainGraph {

    // Все рёбра, выходящие из узла {@code fromNode} в направлении,
    List<IGraphEdgeEntry> getEdgesFrom(Object fromNodeRef, @Nullable Object exceptNodeRef);

    // Получить ребро между двумя узлами (directed: n1->n2).
    @Nullable
    ITrackEdge getEdge(Object node1Ref, Object node2Ref);

    // Ребро в обратном направлении (n2->n1).
    @Nullable
    ITrackEdge getReverseEdge(Object node1Ref, Object node2Ref);

    // Количество рёбер, выходящих из узла (degree).
    int getNodeDegree(Object nodeRef);

    // Мировая позиция узла.
    Vec3 getNodePosition(Object nodeRef);

    // Является ли граф тем же объектом что {@code otherGraphRef}.
    boolean isSameGraph(Object otherGraphRef);

    // Нативная ссылка на объект TrackGraph.
    Object getNativeRef();
}
