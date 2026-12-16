package com.rover.agent.runtime.repository;

import com.rover.agent.core.journal.ResourceNote;
import com.rover.agent.core.model.IncidentRetrospective;
import com.rover.agent.core.model.KnowledgeDocumentVersion;
import com.rover.agent.core.model.ResourceScope;
import com.rover.agent.core.repository.KnowledgeDocumentRepository;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * 知识文档版本、案例复盘草稿与资源笔记的 JDBC 仓储实现。
 */
final class JdbcKnowledgeRepositories {

    private JdbcKnowledgeRepositories() { }

    static final class KnowledgeDocuments implements KnowledgeDocumentRepository {

        private final AgentJdbcTemplate jdbc;

        KnowledgeDocuments(AgentJdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public KnowledgeDocumentVersion createDraft(String id, ResourceScope scope, String title, String content,
                                                    List<String> keywords, String sourceVersion, String actor,
                                                    long expiresAtMillis) {
            return createDraft(id, scope, title, content, keywords, sourceVersion, null, actor, expiresAtMillis);
        }

        @Override
        public KnowledgeDocumentVersion createDraft(String id, ResourceScope scope, String title, String content,
                                                    List<String> keywords, String sourceVersion,
                                                    String sourceIncidentId, String actor, long expiresAtMillis) {
            return jdbc.inTransaction(() -> {
                KnowledgeDocumentVersion history = jdbc.queryOne(
                        "SELECT payload_json FROM agent_knowledge_document WHERE document_id = ? "
                                + "ORDER BY document_version DESC LIMIT 1",
                        row -> AgentJdbcTemplate.fromJson(row.getString(1), KnowledgeDocumentVersion.class),
                        id).orElse(null);
                if (history != null && !history.scope().equals(scope)) {
                    throw new IllegalStateException("知识文档标识不能跨资源范围复用");
                }
                long now = System.currentTimeMillis();
                if (expiresAtMillis <= now) {
                    throw new IllegalArgumentException("知识版本必须晚于当前时间过期");
                }
                if (history != null
                        && history.expiresAtMillis() > now
                        && history.status() == KnowledgeDocumentVersion.Status.DRAFT) {
                    throw new IllegalStateException("文档当前版本尚未撤销或过期");
                }
                int version = history == null ? 1 : history.version() + 1;
                KnowledgeDocumentVersion draft = new KnowledgeDocumentVersion(
                        id,
                        version,
                        scope,
                        title,
                        content,
                        keywords,
                        sourceVersion,
                        actor,
                        now,
                        expiresAtMillis,
                        KnowledgeDocumentVersion.Status.DRAFT,
                        sourceIncidentId,
                        null,
                        0,
                        null,
                        0);
                jdbc.run(
                        "INSERT INTO agent_knowledge_document(document_id, document_version, organization_id, "
                                + "team_id, environment_id, status, created_at, expires_at, payload_json) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        id,
                        version,
                        scope.organizationId(),
                        scope.teamId(),
                        scope.environmentId(),
                        draft.status().name(),
                        now,
                        expiresAtMillis,
                        AgentJdbcTemplate.toJson(draft));
                jdbc.appendAudit(
                        "KNOWLEDGE_DRAFT_CREATED",
                        id + ":" + version,
                        actor,
                        scope.environmentId(),
                        Map.of(
                                "title", title,
                                "sourceVersion", sourceVersion,
                                "status", draft.status().name(),
                                "expiresAtMillis", expiresAtMillis,
                                "sourceIncidentId", sourceIncidentId == null ? "" : sourceIncidentId));
                return draft;
            });
        }

        @Override
        public KnowledgeDocumentVersion createIncidentDraft(IncidentRetrospective retrospective) {
            return jdbc.inTransaction(() -> {
                boolean exists = jdbc.queryOne(
                        "SELECT document_id FROM agent_incident_retrospective WHERE document_id = ?",
                        row -> row.getString(1),
                        retrospective.documentId()).isPresent();
                if (exists) {
                    throw new IllegalStateException("案例复盘标识重复，请重新提交");
                }
                String content = retrospective.summary()
                        + "\n\n根因：" + retrospective.rootCause()
                        + "\n\n处置：" + retrospective.resolution()
                        + "\n\n效果：" + retrospective.outcome()
                        + "\n\n失败经验：" + String.join("；", retrospective.failureModes());
                KnowledgeDocumentVersion draft = new KnowledgeDocumentVersion(
                        retrospective.documentId(),
                        1,
                        retrospective.scope(),
                        retrospective.title(),
                        content,
                        retrospective.failureModes(),
                        "incident:" + retrospective.incidentId(),
                        retrospective.createdBy(),
                        retrospective.createdAtMillis(),
                        retrospective.expiresAtMillis(),
                        KnowledgeDocumentVersion.Status.DRAFT,
                        retrospective.incidentId(),
                        null,
                        0,
                        null,
                        0);
                jdbc.run(
                        "INSERT INTO agent_knowledge_document(document_id, document_version, organization_id, "
                                + "team_id, environment_id, status, created_at, expires_at, payload_json) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        draft.documentId(),
                        draft.version(),
                        draft.scope().organizationId(),
                        draft.scope().teamId(),
                        draft.scope().environmentId(),
                        draft.status().name(),
                        draft.createdAtMillis(),
                        draft.expiresAtMillis(),
                        AgentJdbcTemplate.toJson(draft));
                jdbc.run(
                        "INSERT INTO agent_incident_retrospective(document_id, incident_id, created_by, "
                                + "created_at, payload_json) VALUES (?, ?, ?, ?, ?)",
                        retrospective.documentId(),
                        retrospective.incidentId(),
                        retrospective.createdBy(),
                        retrospective.createdAtMillis(),
                        AgentJdbcTemplate.toJson(retrospective));
                jdbc.appendAudit(
                        "INCIDENT_RETROSPECTIVE_DRAFT_CREATED",
                        retrospective.incidentId(),
                        retrospective.createdBy(),
                        retrospective.scope().environmentId(),
                        retrospective);
                return draft;
            });
        }

        @Override
        public Optional<IncidentRetrospective> incidentDraft(String documentId) {
            return jdbc.withLock(() -> jdbc.queryOne(
                    "SELECT payload_json FROM agent_incident_retrospective WHERE document_id = ?",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), IncidentRetrospective.class),
                    documentId));
        }

        @Override
        public Optional<KnowledgeDocumentVersion> find(String id, int version) {
            return jdbc.withLock(() -> jdbc.queryOne(
                    "SELECT payload_json FROM agent_knowledge_document "
                            + "WHERE document_id = ? AND document_version = ?",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), KnowledgeDocumentVersion.class),
                    id,
                    version));
        }

        @Override
        public List<KnowledgeDocumentVersion> list(ResourceScope scope) {
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT payload_json FROM agent_knowledge_document "
                            + "WHERE organization_id = ? AND team_id = ? AND environment_id = ? "
                            + "ORDER BY document_id, document_version",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), KnowledgeDocumentVersion.class),
                    scope.organizationId(),
                    scope.teamId(),
                    scope.environmentId()));
        }

        @Override
        public List<KnowledgeDocumentVersion> approved(ResourceScope scope, long at, int limit) {
            if (limit < 1 || limit > 1000) {
                throw new IllegalArgumentException("limit must be 1..1000");
            }
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT d.payload_json FROM agent_knowledge_document d "
                            + "WHERE d.organization_id = ? AND d.team_id = ? AND d.environment_id = ? "
                            + "AND d.status = 'APPROVED' AND d.expires_at > ? "
                            + "AND NOT EXISTS (SELECT 1 FROM agent_knowledge_document newer "
                            + "WHERE newer.document_id = d.document_id "
                            + "AND newer.document_version > d.document_version "
                            + "AND newer.status IN ('APPROVED', 'REVOKED') "
                            + "AND newer.created_at <= ?) "
                            + "ORDER BY d.document_id, d.document_version DESC LIMIT ?",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), KnowledgeDocumentVersion.class),
                    scope.organizationId(),
                    scope.teamId(),
                    scope.environmentId(),
                    at,
                    at,
                    limit));
        }

        @Override
        public Optional<KnowledgeDocumentVersion> transition(String id, int version,
                                                             KnowledgeDocumentVersion.Status expected,
                                                             UnaryOperator<KnowledgeDocumentVersion> mutation) {
            return jdbc.inTransaction(() -> {
                KnowledgeDocumentVersion current = find(id, version)
                        .filter(candidate -> candidate.status() == expected)
                        .orElse(null);
                if (current == null) {
                    return Optional.empty();
                }
                if (expected == KnowledgeDocumentVersion.Status.DRAFT
                        && current.expiresAtMillis() <= System.currentTimeMillis()) {
                    return Optional.empty();
                }
                KnowledgeDocumentVersion updated = mutation.apply(current);
                if (hasImmutableFieldChanged(id, version, current, updated)) {
                    throw new IllegalArgumentException("knowledge version is immutable");
                }
                if (updated.status() == KnowledgeDocumentVersion.Status.APPROVED
                        && updated.sourceIncidentId() != null) {
                    boolean sourceMissing = jdbc.queryOne(
                            "SELECT document_id FROM agent_incident_retrospective "
                                    + "WHERE document_id = ? AND incident_id = ?",
                            row -> row.getString(1),
                            id,
                            updated.sourceIncidentId()).isEmpty();
                    if (sourceMissing) {
                        throw new IllegalStateException("案例复盘来源记录缺失，不能批准");
                    }
                }
                int changed = jdbc.run(
                        "UPDATE agent_knowledge_document SET status = ?, payload_json = ? "
                                + "WHERE document_id = ? AND document_version = ? AND status = ?",
                        updated.status().name(),
                        AgentJdbcTemplate.toJson(updated),
                        id,
                        version,
                        expected.name());
                if (changed != 1) {
                    return Optional.empty();
                }
                String actor = updated.status() == KnowledgeDocumentVersion.Status.APPROVED
                        || updated.status() == KnowledgeDocumentVersion.Status.REJECTED
                        ? updated.reviewedBy()
                        : updated.revokedBy();
                jdbc.appendAudit(
                        "KNOWLEDGE_" + updated.status().name(),
                        id + ":" + version,
                        actor,
                        updated.scope().environmentId(),
                        Map.of(
                                "title", updated.title(),
                                "sourceVersion", updated.sourceVersion(),
                                "status", updated.status().name()));
                return Optional.of(updated);
            });
        }

        private static boolean hasImmutableFieldChanged(String id, int version,
                                                        KnowledgeDocumentVersion current,
                                                        KnowledgeDocumentVersion updated) {
            return !updated.documentId().equals(id)
                    || updated.version() != version
                    || !updated.scope().equals(current.scope())
                    || !updated.title().equals(current.title())
                    || !updated.content().equals(current.content())
                    || !updated.keywords().equals(current.keywords())
                    || !updated.sourceVersion().equals(current.sourceVersion())
                    || !Objects.equals(updated.sourceIncidentId(), current.sourceIncidentId())
                    || !updated.createdBy().equals(current.createdBy())
                    || updated.createdAtMillis() != current.createdAtMillis()
                    || updated.expiresAtMillis() != current.expiresAtMillis();
        }
    }

    /** 资源笔记：有已确认根因的调查才会写，支持人工纠正与撤回。 */
    static final class ResourceNotes {

        private final AgentJdbcTemplate jdbc;

        ResourceNotes(AgentJdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        Optional<ResourceNote> findNote(String resourceKey) {
            return jdbc.withLock(() -> {
                if (resourceKey == null || resourceKey.isBlank()) {
                    return Optional.empty();
                }
                return jdbc.queryOne(
                        "SELECT * FROM resource_note WHERE resource_key = ?",
                        rows -> new ResourceNote(
                                rows.getString("resource_key"),
                                rows.getString("symptom"),
                                rows.getString("root_cause"),
                                rows.getString("useful_steps"),
                                rows.getString("pitfalls"),
                                rows.getString("source_session_id"),
                                rows.getString("source_task_id"),
                                rows.getLong("updated_at"),
                                ResourceNote.ReviewStatus.valueOf(rows.getString("review_status")),
                                rows.getString("correction"),
                                rows.getString("reviewed_by"),
                                rows.getLong("reviewed_at"),
                                rows.getLong("version")),
                        resourceKey);
            });
        }

        void saveNote(ResourceNote note) {
            jdbc.withLock(() -> {
                ResourceNote current = findNote(note.resourceKey()).orElse(null);
                if (current != null && current.reviewStatus() != ResourceNote.ReviewStatus.AUTOMATIC) {
                    // 人工纠正或撤回是明确的知识管理决定，后续自动调查不得静默覆盖。
                    return null;
                }
                long version = current == null ? 1L : current.version() + 1;
                Object[] values = {
                        note.symptom(),
                        note.rootCause(),
                        note.usefulSteps(),
                        note.pitfalls(),
                        note.sourceSessionId(),
                        note.sourceTaskId(),
                        note.updatedAtMillis(),
                        ResourceNote.ReviewStatus.AUTOMATIC.name(),
                        null,
                        null,
                        0L,
                        version,
                        note.resourceKey()
                };
                jdbc.upsert(
                        "UPDATE resource_note SET symptom = ?, root_cause = ?, useful_steps = ?, pitfalls = ?, "
                                + "source_session_id = ?, source_task_id = ?, updated_at = ?, review_status = ?, "
                                + "correction = ?, reviewed_by = ?, reviewed_at = ?, version = ? "
                                + "WHERE resource_key = ?",
                        "INSERT INTO resource_note (symptom, root_cause, useful_steps, pitfalls, source_session_id, "
                                + "source_task_id, updated_at, review_status, correction, reviewed_by, reviewed_at, "
                                + "version, resource_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        values,
                        values);
                return null;
            });
        }

        Optional<ResourceNote> reviewNote(String resourceKey, String namespace, long expectedVersion, String actor,
                                          ResourceNote.ReviewStatus status, String correction, long now) {
            if (resourceKey == null || resourceKey.isBlank()
                    || actor == null || actor.isBlank()
                    || status == null
                    || status == ResourceNote.ReviewStatus.AUTOMATIC
                    || (status == ResourceNote.ReviewStatus.CORRECTED
                            && (correction == null || correction.isBlank()))) {
                throw new IllegalArgumentException("人工纠正或撤回信息无效");
            }
            return jdbc.inTransaction(() -> {
                ResourceNote current = findNote(resourceKey).orElse(null);
                if (current == null
                        || current.version() != expectedVersion
                        || current.reviewStatus() == ResourceNote.ReviewStatus.RETRACTED) {
                    return Optional.empty();
                }
                String note = correction == null ? null : correction.strip();
                int updated = jdbc.run(
                        "UPDATE resource_note SET review_status = ?, correction = ?, reviewed_by = ?, "
                                + "reviewed_at = ?, updated_at = ?, version = version + 1 "
                                + "WHERE resource_key = ? AND version = ? AND review_status <> ?",
                        status.name(),
                        note,
                        actor,
                        now,
                        now,
                        resourceKey,
                        expectedVersion,
                        ResourceNote.ReviewStatus.RETRACTED.name());
                if (updated != 1) {
                    return Optional.empty();
                }
                String eventKind = status == ResourceNote.ReviewStatus.RETRACTED
                        ? "RESOURCE_NOTE_RETRACTED"
                        : "RESOURCE_NOTE_CORRECTED";
                jdbc.appendAudit(
                        eventKind,
                        resourceKey,
                        actor,
                        namespace,
                        Map.of(
                                "expectedVersion", expectedVersion,
                                "status", status.name(),
                                "previousStatus", current.reviewStatus().name(),
                                "previousRootCause", current.rootCause() == null ? "" : current.rootCause(),
                                "correction", note == null ? "" : note,
                                "sourceSessionId", current.sourceSessionId() == null ? "" : current.sourceSessionId(),
                                "sourceTaskId", current.sourceTaskId() == null ? "" : current.sourceTaskId()));
                return findNote(resourceKey);
            });
        }
    }
}
