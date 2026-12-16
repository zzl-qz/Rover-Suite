package com.rover.agent.runtime.repository;

import com.fasterxml.jackson.core.type.TypeReference;
import com.rover.agent.core.event.TaskEvent;
import com.rover.agent.core.event.TaskEventType;
import com.rover.agent.core.event.TaskSnapshot;
import com.rover.agent.core.model.AgentCheckpoint;
import com.rover.agent.core.model.AgentStepType;
import com.rover.agent.core.model.CheckpointStage;
import com.rover.agent.core.model.Confidence;
import com.rover.agent.core.model.Evidence;
import com.rover.agent.core.model.EvidenceEnvelope;
import com.rover.agent.core.model.EvidenceType;
import com.rover.agent.core.model.InvestigationReport;
import com.rover.agent.core.model.ModelInvocation;
import com.rover.agent.core.model.ResourceTarget;
import com.rover.agent.core.model.Step;
import com.rover.agent.core.model.StepStatus;
import com.rover.agent.core.model.TaskStatus;
import com.rover.agent.core.model.TaskType;
import com.rover.agent.core.model.TaskView;
import com.rover.agent.core.planning.InvestigationPlan;
import com.rover.agent.core.repository.AgentCheckpointRepository;
import com.rover.agent.core.repository.AgentTaskRepository;
import com.rover.agent.core.util.Texts;
import com.rover.agent.runtime.task.AgentRunBudget;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 调查任务、步骤、证据、事件 Outbox 与安全恢复点的 JDBC 仓储实现。
 */
final class JdbcTaskRepositories {

    private JdbcTaskRepositories() { }

    record TaskRow(
            String taskId,
            String sessionId,
            String incidentId,
            TaskType taskType,
            TaskStatus status,
            String question,
            String path,
            ResourceTarget target,
            AgentStepType currentStage,
            String clarification,
            String error,
            String planJson,
            String executedJson,
            String recallsJson,
            String resultSummary,
            String resultConfidence,
            String resultAiAnalysis,
            String resultLimitationsJson,
            String resultHypothesesJson,
            long createdAtMillis,
            long completedAtMillis) { }

    static final class Tasks implements AgentTaskRepository {

        private final AgentJdbcTemplate jdbc;

        Tasks(AgentJdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public boolean durableEvents() {
            return true;
        }

        @Override
        public void saveEvent(TaskView task, TaskEvent event) {
            jdbc.inTransaction(() -> {
                persistTaskProjectionForEvent(jdbc, task, event);
                if (event.type() == TaskEventType.SNAPSHOT) {
                    // A newer full snapshot supersedes older snapshots for the same task. Keep lifecycle events
                    // for replay, but avoid storing the same growing task/step/evidence payload on every update.
                    jdbc.run(
                            "DELETE FROM agent_task_outbox WHERE task_id = ? AND event_type = ?",
                            task.taskId(),
                            TaskEventType.SNAPSHOT.name());
                }
                jdbc.run(
                        "INSERT INTO agent_task_outbox (task_id, event_id, event_type, event_json, created_at) "
                                + "VALUES (?, ?, ?, ?, ?)",
                        task.taskId(),
                        event.eventId(),
                        event.type().name(),
                        AgentJdbcTemplate.toJson(event),
                        event.timestampMillis());
                TaskSnapshot previous = streamSnapshot(task.taskId())
                        .orElse(new TaskSnapshot(task, "", 0, ""));
                String text = event.payload() instanceof Map<?, ?> map
                        ? String.valueOf(map.getOrDefault("text", null))
                        : "";
                String analysis = previous.analysis()
                        + (event.type() == TaskEventType.ANALYSIS_DELTA ? text : "");
                String thinking = previous.thinking()
                        + (event.type() == TaskEventType.THINKING_DELTA ? text : "");
                int updated = jdbc.run(
                        "UPDATE agent_task_stream SET event_id = ?, analysis_text = ?, thinking_text = ? "
                                + "WHERE task_id = ?",
                        event.eventId(),
                        analysis,
                        thinking,
                        task.taskId());
                if (updated == 0) {
                    jdbc.run(
                            "INSERT INTO agent_task_stream (task_id, event_id, analysis_text, thinking_text) "
                                    + "VALUES (?, ?, ?, ?)",
                            task.taskId(),
                            event.eventId(),
                            analysis,
                            thinking);
                }
                return null;
            });
        }

        @Override
        public List<TaskEvent> eventsAfter(String taskId, long eventId, int limit) {
            int boundedLimit = Math.max(1, Math.min(1000, limit));
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT event_json FROM agent_task_outbox WHERE task_id = ? AND event_id > ? "
                            + "ORDER BY event_id LIMIT ?",
                    row -> AgentJdbcTemplate.fromJson(row.getString(1), TaskEvent.class),
                    taskId,
                    eventId,
                    boundedLimit));
        }

        @Override
        public Optional<TaskSnapshot> streamSnapshot(String taskId) {
            return jdbc.withLock(() -> find(taskId).flatMap(task -> jdbc.queryOne(
                    "SELECT * FROM agent_task_stream WHERE task_id = ?",
                    row -> new TaskSnapshot(
                            task,
                            row.getString("analysis_text"),
                            row.getLong("event_id"),
                            row.getString("thinking_text")),
                    taskId)));
        }

        @Override
        public void save(TaskView task) {
            jdbc.inTransaction(() -> {
                writeTask(jdbc, task);
                writeSteps(jdbc, task);
                writeEvidence(jdbc, task.taskId(), task.evidence());
                return null;
            });
        }

        @Override
        public Optional<TaskView> find(String taskId) {
            return jdbc.withLock(() -> jdbc.queryOne(
                    "SELECT * FROM agent_task WHERE task_id = ?",
                    JdbcTaskRepositories::readTaskRow,
                    taskId).map(row -> assembleTask(jdbc, row)));
        }

        @Override
        public Optional<TaskView> findActiveBySessionId(String sessionId) {
            return jdbc.withLock(() -> jdbc.queryOne(
                    // 与 TaskStatus.active() 同一口径：WAITING_INPUT 不算执行中。
                    "SELECT * FROM agent_task WHERE session_id = ? AND status IN (?, ?) "
                            + "ORDER BY created_at, task_id LIMIT 1",
                    JdbcTaskRepositories::readTaskRow,
                    sessionId,
                    TaskStatus.PENDING.name(),
                    TaskStatus.RUNNING.name()).map(row -> assembleTask(jdbc, row)));
        }

        @Override
        public List<TaskView> listAll() {
            return jdbc.withLock(() -> assembleAll(
                    jdbc,
                    jdbc.query("SELECT * FROM agent_task ORDER BY created_at, task_id",
                            JdbcTaskRepositories::readTaskRow)));
        }

        @Override
        public List<TaskView> findBySessionId(String sessionId) {
            return jdbc.withLock(() -> assembleAll(
                    jdbc,
                    jdbc.query(
                            "SELECT * FROM agent_task WHERE session_id = ? ORDER BY created_at, task_id",
                            JdbcTaskRepositories::readTaskRow,
                            sessionId)));
        }

        @Override
        public List<TaskView> findByIncidentId(String incidentId) {
            return jdbc.withLock(() -> {
                if (incidentId == null || incidentId.isBlank()) {
                    return List.of();
                }
                return assembleAll(
                        jdbc,
                        jdbc.query(
                                "SELECT * FROM agent_task WHERE incident_id = ? ORDER BY created_at, task_id",
                                JdbcTaskRepositories::readTaskRow,
                                incidentId));
            });
        }

        @Override
        public List<TaskView> recentBySession(String sessionId, int limit) {
            return jdbc.withLock(() -> {
                if (limit <= 0) {
                    return List.of();
                }
                return assembleAll(
                        jdbc,
                        jdbc.query(
                                "SELECT * FROM agent_task WHERE session_id = ? "
                                        + "ORDER BY created_at DESC, task_id DESC LIMIT " + limit,
                                JdbcTaskRepositories::readTaskRow,
                                sessionId));
            });
        }

        @Override
        public void remove(String taskId) {
            jdbc.withLock(() -> {
                // 外键级联：步骤与证据随任务一起删。
                jdbc.run("DELETE FROM agent_task WHERE task_id = ?", taskId);
                return null;
            });
        }

        @Override
        public int removeBySession(String sessionId) {
            return jdbc.withLock(() -> jdbc.run("DELETE FROM agent_task WHERE session_id = ?", sessionId));
        }

        @Override
        public int removeByIncident(String incidentId) {
            return jdbc.withLock(() -> jdbc.run("DELETE FROM agent_task WHERE incident_id = ?", incidentId));
        }
    }

    /** 恢复点的 JDBC 存储，与任务状态、步骤和证据共用事务。 */
    static final class Checkpoints implements AgentCheckpointRepository {

        private final AgentJdbcTemplate jdbc;

        Checkpoints(AgentJdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public void save(TaskView task, AgentCheckpoint checkpoint) {
            jdbc.inTransaction(() -> {
                writeTask(jdbc, task);
                writeSteps(jdbc, task);
                writeEvidence(jdbc, task.taskId(), task.evidence());
                writeCheckpoint(jdbc, checkpoint);
                return null;
            });
        }

        @Override
        public Optional<AgentCheckpoint> latest(String taskId) {
            return jdbc.withLock(() -> jdbc.queryOne(
                    "SELECT * FROM agent_checkpoint WHERE task_id = ? ORDER BY sequence_no DESC LIMIT 1",
                    JdbcTaskRepositories::readCheckpointRow,
                    taskId));
        }

        @Override
        public List<AgentCheckpoint> byTask(String taskId) {
            return jdbc.withLock(() -> jdbc.query(
                    "SELECT * FROM agent_checkpoint WHERE task_id = ? ORDER BY sequence_no",
                    JdbcTaskRepositories::readCheckpointRow,
                    taskId));
        }

        @Override
        public int removeByTask(String taskId) {
            return jdbc.withLock(() -> jdbc.run("DELETE FROM agent_checkpoint WHERE task_id = ?", taskId));
        }
    }

    static List<TaskView> assembleAll(AgentJdbcTemplate jdbc, List<TaskRow> rows) {
        return rows.stream().map(row -> assembleTask(jdbc, row)).toList();
    }

    static TaskRow readTaskRow(ResultSet rows) throws SQLException {
        return new TaskRow(
                rows.getString("task_id"),
                rows.getString("session_id"),
                AgentJdbcTemplate.blankToNull(rows.getString("incident_id")),
                TaskType.valueOf(rows.getString("task_type")),
                TaskStatus.valueOf(rows.getString("status")),
                rows.getString("question"),
                rows.getString("path"),
                JdbcSessionRepositories.readTarget(rows),
                stepType(rows.getString("current_stage")),
                rows.getString("clarification"),
                rows.getString("error_message"),
                rows.getString("plan_json"),
                rows.getString("executed_json"),
                rows.getString("recalls_json"),
                rows.getString("result_summary"),
                rows.getString("result_confidence"),
                rows.getString("result_ai_analysis"),
                rows.getString("result_limitations_json"),
                rows.getString("result_hypotheses_json"),
                rows.getLong("created_at"),
                rows.getLong("completed_at"));
    }

    private static void persistTaskProjectionForEvent(AgentJdbcTemplate jdbc, TaskView task, TaskEvent event) {
        switch (event.type()) {
            case ANALYSIS_DELTA, THINKING_DELTA -> { }
            case TASK_CREATED, TASK_STARTED, SNAPSHOT -> {
                writeTask(jdbc, task);
                writeSteps(jdbc, task);
                writeEvidence(jdbc, task.taskId(), task.evidence());
            }
            case STEP_STARTED, STEP_COMPLETED, STEP_FAILED -> {
                writeTask(jdbc, task);
                Object step = event.payload() instanceof Map<?, ?> payload ? payload.get("step") : null;
                int order = task.steps().indexOf(step);
                if (step instanceof Step current && order >= 0) {
                    writeStep(jdbc, task.taskId(), order, current);
                } else {
                    // Keep compatibility with repository clients that only provide a progress envelope.
                    writeSteps(jdbc, task);
                }
            }
            case EVIDENCE_ADDED -> {
                writeTask(jdbc, task);
                writeEvidence(jdbc, task.taskId(), task.evidence());
            }
            default -> writeTask(jdbc, task);
        }
    }

    private static TaskView assembleTask(AgentJdbcTemplate jdbc, TaskRow row) {
        List<Step> steps = jdbc.query(
                "SELECT * FROM agent_step WHERE task_id = ? ORDER BY sequence_no, step_id",
                JdbcTaskRepositories::readStep,
                row.taskId());
        // 证据只读一次：视图与结论用的是同一批，任务跑到一半（结论还没合成）时也一样能读回来。
        List<Evidence> evidence = jdbc.query(
                "SELECT * FROM agent_evidence WHERE task_id = ? ORDER BY sequence_no, evidence_id",
                JdbcTaskRepositories::readEvidence,
                row.taskId());
        return new TaskView(
                row.taskId(),
                row.sessionId(),
                row.incidentId(),
                row.status(),
                row.currentStage(),
                Texts.raw(row.path()),
                row.target(),
                row.question(),
                row.createdAtMillis(),
                row.completedAtMillis(),
                steps,
                assembleReport(row, evidence),
                row.error(),
                row.clarification(),
                row.taskType(),
                AgentJdbcTemplate.fromJson(row.planJson(), InvestigationPlan.class),
                AgentJdbcTemplate.orEmpty(
                        AgentJdbcTemplate.fromJson(row.executedJson(), AgentJdbcTemplate.CAPABILITIES)),
                AgentJdbcTemplate.orEmpty(
                        AgentJdbcTemplate.fromJson(row.recallsJson(), AgentJdbcTemplate.RECALLS)),
                evidence,
                modelInvocations(jdbc, row.taskId()));
    }

    /** 模型调用与预算共用同一持久账本，避免两份状态在崩溃点不一致；旧任务没有账本则返回空。 */
    private static List<ModelInvocation> modelInvocations(AgentJdbcTemplate jdbc, String taskId) {
        return jdbc.queryOne(
                "SELECT budget_json FROM agent_job WHERE task_id = ? AND budget_json IS NOT NULL",
                row -> row.getString(1),
                taskId)
                .map(json -> AgentJdbcTemplate.fromJson(json, AgentRunBudget.State.class).modelInvocations())
                .orElse(List.of());
    }

    /**
     * 报告只要有一项内容就还原；结论、置信度、解读与报告的局部结构全空时为 {@code null}，与运行时一致
     * （任务跑到一半就是这种形态：步骤与证据都在，只是还没有结论）。
     */
    private static InvestigationReport assembleReport(TaskRow row, List<Evidence> evidence) {
        if (row.resultSummary() == null
                && row.resultConfidence() == null
                && row.resultAiAnalysis() == null
                && row.resultLimitationsJson() == null
                && row.resultHypothesesJson() == null) {
            return null;
        }
        Confidence confidence = row.resultConfidence() == null
                ? null
                : Confidence.valueOf(row.resultConfidence());
        return new InvestigationReport(
                row.resultSummary(),
                confidence,
                evidence,
                AgentJdbcTemplate.orEmpty(
                        AgentJdbcTemplate.fromJson(row.resultLimitationsJson(), AgentJdbcTemplate.STRINGS)),
                AgentJdbcTemplate.orEmpty(
                        AgentJdbcTemplate.fromJson(row.resultHypothesesJson(), AgentJdbcTemplate.HYPOTHESES)),
                row.resultAiAnalysis());
    }

    private static void writeTask(AgentJdbcTemplate jdbc, TaskView task) {
        InvestigationReport report = task.result();
        ResourceTarget target = JdbcSessionRepositories.targetOf(task.target());
        Object[] values = {
                task.sessionId(),
                AgentJdbcTemplate.blankToNull(task.incidentId()),
                task.taskType().name(),
                task.status().name(),
                task.question(),
                AgentJdbcTemplate.blankToNull(task.path()),
                target.type().name(),
                target.value(),
                task.currentStage() == null ? null : task.currentStage().name(),
                task.clarification(),
                task.error(),
                AgentJdbcTemplate.toJson(task.plan()),
                AgentJdbcTemplate.toJson(task.executedCapabilities()),
                AgentJdbcTemplate.toJson(task.recalls()),
                report == null ? null : report.summary(),
                report == null || report.confidence() == null ? null : report.confidence().name(),
                report == null ? null : report.aiAnalysis(),
                report == null ? null : AgentJdbcTemplate.toJson(report.limitations()),
                report == null ? null : AgentJdbcTemplate.toJson(report.hypotheses()),
                task.createdAtMillis(),
                task.completedAtMillis(),
                System.currentTimeMillis(),
                task.taskId()
        };
        jdbc.upsert(
                "UPDATE agent_task SET session_id = ?, incident_id = ?, task_type = ?, status = ?, question = ?, "
                        + "path = ?, target_type = ?, target_key = ?, current_stage = ?, clarification = ?, "
                        + "error_message = ?, plan_json = ?, executed_json = ?, recalls_json = ?, result_summary = ?, "
                        + "result_confidence = ?, result_ai_analysis = ?, result_limitations_json = ?, "
                        + "result_hypotheses_json = ?, created_at = ?, completed_at = ?, updated_at = ?, "
                        + "version = version + 1 WHERE task_id = ?",
                "INSERT INTO agent_task (session_id, incident_id, task_type, status, question, path, target_type, "
                        + "target_key, current_stage, clarification, error_message, plan_json, executed_json, "
                        + "recalls_json, result_summary, result_confidence, result_ai_analysis, "
                        + "result_limitations_json, result_hypotheses_json, created_at, completed_at, updated_at, "
                        + "version, task_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
                        + "1, ?)",
                values,
                values);
    }

    private static void writeSteps(AgentJdbcTemplate jdbc, TaskView task) {
        List<Step> steps = task.steps() == null ? List.of() : task.steps();
        List<String> kept = new ArrayList<>();
        int sequence = 0;
        for (Step step : steps) {
            int order = sequence++;
            kept.add(step.stepId());
            writeStep(jdbc, task.taskId(), order, step);
        }
        prune(jdbc, "agent_step", "step_id", task.taskId(), kept);
    }

    private static void writeStep(AgentJdbcTemplate jdbc, String taskId, int sequence, Step step) {
        Object[] values = {
                taskId,
                step.type().name(),
                sequence,
                step.status().name(),
                step.name(),
                step.inputSummary(),
                step.outputSummary(),
                step.error(),
                step.startedAtMillis(),
                step.finishedAtMillis(),
                step.stepId()
        };
        // A step moves from RUNNING to its final status under the same ID. Update just that row on progress events.
        jdbc.upsert(
                "UPDATE agent_step SET task_id = ?, step_type = ?, sequence_no = ?, status = ?, title = ?, "
                        + "input_summary = ?, output_summary = ?, error_message = ?, started_at = ?, "
                        + "completed_at = ? WHERE step_id = ?",
                "INSERT INTO agent_step (task_id, step_type, sequence_no, status, title, input_summary, "
                        + "output_summary, error_message, started_at, completed_at, step_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                values,
                values);
    }

    private static void writeEvidence(AgentJdbcTemplate jdbc, String taskId, List<Evidence> reported) {
        List<Evidence> evidence = reported == null ? List.of() : reported;
        List<Evidence> saved = jdbc.query(
                "SELECT * FROM agent_evidence WHERE task_id = ? ORDER BY sequence_no",
                JdbcTaskRepositories::readEvidence,
                taskId);
        if (evidence.size() < saved.size() || !evidence.subList(0, saved.size()).equals(saved)) {
            throw new IllegalArgumentException("已采集证据只允许追加；修正事实必须生成新证据 ID");
        }
        List<String> kept = new ArrayList<>();
        int sequence = 0;
        for (Evidence item : evidence) {
            int order = sequence++;
            kept.add(item.evidenceId());
            Map<String, Object> envelopePayload = Map.of(
                    "evidenceEnvelopeVersion", 1,
                    "metadata", item.metadata(),
                    "envelope", item.envelope());
            Object[] values = {
                    taskId,
                    item.type().name(),
                    order,
                    item.source(),
                    item.title(),
                    item.summary(),
                    item.rawReference(),
                    AgentJdbcTemplate.toJson(envelopePayload),
                    item.observedAtMillis()
            };
            jdbc.upsert(
                    "UPDATE agent_evidence SET task_id = ?, evidence_type = ?, sequence_no = ?, source = ?, "
                            + "title = ?, summary = ?, raw_reference = ?, payload_json = ?, observed_at = ? "
                            + "WHERE evidence_id = ?",
                    "INSERT INTO agent_evidence (task_id, evidence_type, sequence_no, source, title, summary, "
                            + "raw_reference, payload_json, observed_at, created_at, evidence_id) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    AgentJdbcTemplate.append(values, item.evidenceId()),
                    AgentJdbcTemplate.withCreatedAt(values, item.evidenceId()));
        }
        prune(jdbc, "agent_evidence", "evidence_id", taskId, kept);
    }

    /** 删掉本次快照里已经不在任务上的子记录；空快照直接清空该任务的子表。 */
    private static void prune(AgentJdbcTemplate jdbc, String table, String idColumn,
                              String taskId, List<String> kept) {
        if (kept.isEmpty()) {
            jdbc.run("DELETE FROM " + table + " WHERE task_id = ?", taskId);
            return;
        }
        List<Object> args = new ArrayList<>();
        args.add(taskId);
        args.addAll(kept);
        String placeholders = String.join(", ", kept.stream().map(id -> "?").toList());
        jdbc.run(
                "DELETE FROM " + table + " WHERE task_id = ? AND " + idColumn + " NOT IN (" + placeholders + ")",
                args.toArray());
    }

    private static void writeCheckpoint(AgentJdbcTemplate jdbc, AgentCheckpoint checkpoint) {
        jdbc.run(
                "INSERT INTO agent_checkpoint (checkpoint_id, task_id, sequence_no, stage, round_no, "
                        + "tool_call_count, last_step_sequence, last_evidence_sequence, resume_state_json, "
                        + "runtime_node, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                checkpoint.checkpointId(),
                checkpoint.taskId(),
                checkpoint.sequenceNo(),
                checkpoint.stage().name(),
                checkpoint.roundNo(),
                checkpoint.toolCallCount(),
                checkpoint.lastStepSequence(),
                checkpoint.lastEvidenceSequence(),
                AgentJdbcTemplate.blankToNull(checkpoint.resumeStateJson()),
                AgentJdbcTemplate.blankToNull(checkpoint.runtimeNode()),
                checkpoint.createdAtMillis());
    }

    private static AgentCheckpoint readCheckpointRow(ResultSet rows) throws SQLException {
        return new AgentCheckpoint(
                rows.getString("checkpoint_id"),
                rows.getString("task_id"),
                rows.getInt("sequence_no"),
                CheckpointStage.valueOf(rows.getString("stage")),
                rows.getInt("round_no"),
                rows.getInt("tool_call_count"),
                rows.getInt("last_step_sequence"),
                rows.getInt("last_evidence_sequence"),
                Texts.raw(rows.getString("resume_state_json")),
                Texts.raw(rows.getString("runtime_node")),
                rows.getLong("created_at"));
    }

    private static Step readStep(ResultSet rows) throws SQLException {
        return new Step(
                rows.getString("step_id"),
                rows.getString("task_id"),
                AgentStepType.valueOf(rows.getString("step_type")),
                rows.getString("title"),
                StepStatus.valueOf(rows.getString("status")),
                rows.getString("input_summary"),
                rows.getString("output_summary"),
                rows.getLong("started_at"),
                rows.getLong("completed_at"),
                rows.getString("error_message"));
    }

    private static Evidence readEvidence(ResultSet rows) throws SQLException {
        String payload = rows.getString("payload_json");
        EvidenceEnvelope envelope = null;
        Map<String, String> metadata;
        try {
            var json = payload == null || payload.isBlank()
                    ? AgentJdbcTemplate.JSON.createObjectNode()
                    : AgentJdbcTemplate.JSON.readTree(payload);
            if (json.has("evidenceEnvelopeVersion") && json.path("evidenceEnvelopeVersion").isIntegralNumber()) {
                if (json.path("evidenceEnvelopeVersion").asInt() != 1) {
                    throw new IllegalArgumentException("不支持的证据版本");
                }
                metadata = AgentJdbcTemplate.JSON.convertValue(
                        json.required("metadata"),
                        new TypeReference<Map<String, String>>() { });
                envelope = AgentJdbcTemplate.JSON.convertValue(
                        json.required("envelope"),
                        EvidenceEnvelope.class);
            } else {
                metadata = AgentJdbcTemplate.metadataOf(payload);
            }
        } catch (Exception ex) {
            throw new SQLException("读取证据契约失败", ex);
        }
        return new Evidence(
                rows.getString("evidence_id"),
                rows.getString("task_id"),
                EvidenceType.valueOf(rows.getString("evidence_type")),
                rows.getString("source"),
                rows.getString("title"),
                rows.getString("summary"),
                rows.getString("raw_reference"),
                metadata,
                rows.getLong("observed_at"),
                envelope);
    }

    private static AgentStepType stepType(String value) {
        return value == null ? null : AgentStepType.valueOf(value);
    }
}
