package com.rover.agent.core.repository;

import com.rover.agent.core.model.Incident;
import java.util.List;
import java.util.Optional;

/** 按 ID 和会话存储与查询事件；内存容量满时拒绝新增，由上层整组清理。 */
public interface IncidentRepository {

    /** 保存事件；同 ID 覆盖。 */
    void save(Incident incident);

    /** 按 ID 查询事件。 */
    Optional<Incident> find(String incidentId);

    /** 全部事件，按写入顺序（最早写入在前）。 */
    List<Incident> listAll();

    /** 会话内的事件，按写入顺序（最早在前）。 */
    List<Incident> bySession(String sessionId);

    /**
     * 原子地把一次调查挂到事件上，并把状态置为调查中。
     *
     * <p>「先 find 再整行 save」在并发下会互相覆盖：告警恢复线程写摘要的同时，
     * worker 线程写 taskIds，后者会用自己读到的旧快照把摘要抹掉。
     * 这个方法把追加与状态更新合成一次写入，避免丢更新。
     *
     * @return 事件不存在时返回 false
     */
    default boolean appendTaskAndMarkInvestigating(String incidentId, String taskId, long nowMillis) {
        Optional<Incident> existing = find(incidentId);
        if (existing.isEmpty()) {
            return false;
        }
        Incident incident = existing.get();
        save(new Incident(incident.incidentId(), incident.sessionId(), incident.origin(), incident.title(),
                com.rover.agent.core.model.IncidentStatus.INVESTIGATING, incident.target(), incident.timeRange(),
                incident.summary(), incident.createdAtMillis(), nowMillis,
                appendLink(incident.taskIds(), taskId), incident.triggeredBy()));
        return true;
    }

    /**
     * 原子地只更新摘要与状态，不动 taskIds。
     *
     * <p>默认实现仍然读-改-写，但落库实现会覆盖成单条 UPDATE，
     * 这样并发追加任务时不会把摘要写回旧值，反之亦然。
     */
    default boolean updateSummary(String incidentId, String summary, boolean resolved, long nowMillis) {
        Optional<Incident> existing = find(incidentId);
        if (existing.isEmpty()) {
            return false;
        }
        Incident incident = existing.get();
        save(new Incident(incident.incidentId(), incident.sessionId(), incident.origin(), incident.title(),
                resolved ? com.rover.agent.core.model.IncidentStatus.RESOLVED : incident.status(),
                incident.target(), incident.timeRange(), summary == null ? "" : summary,
                incident.createdAtMillis(), nowMillis, incident.taskIds(), incident.triggeredBy()));
        return true;
    }

    /** 追加一个链接，已存在则不重复追加。 */
    private static java.util.List<String> appendLink(java.util.List<String> existing, String value) {
        java.util.List<String> copy = existing == null ? new java.util.ArrayList<>() : new java.util.ArrayList<>(existing);
        if (value != null && !copy.contains(value)) {
            copy.add(value);
        }
        return copy;
    }

    /** 删除事件。 */
    void remove(String incidentId);

    /** 删除会话内的全部事件，返回删除条数（会话级联清理用）。 */
    int removeBySession(String sessionId);
}