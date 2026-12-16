package com.rover.agent.runtime.repository;

import com.rover.agent.core.event.TaskEvent;
import com.rover.agent.core.journal.ResourceNote;
import com.rover.agent.core.model.AgentAction;
import com.rover.agent.core.model.GatewayConfigAction;
import com.rover.agent.core.model.IncidentRetrospective;
import com.rover.agent.core.model.KnowledgeDocumentVersion;
import com.rover.agent.core.model.ResourceScope;
import com.rover.agent.core.model.TaskView;
import com.rover.agent.core.repository.ActionCertificationRepository;
import com.rover.agent.core.repository.ActionCommandRepository;
import com.rover.agent.core.repository.ActionEffectVerificationRepository;
import com.rover.agent.core.repository.AgentActionRepository;
import com.rover.agent.core.repository.AgentCheckpointRepository;
import com.rover.agent.core.repository.AgentMessageRepository;
import com.rover.agent.core.repository.AgentSessionRepository;
import com.rover.agent.core.repository.AgentTaskRepository;
import com.rover.agent.core.repository.AlertLifecycleRepository;
import com.rover.agent.core.repository.AutoExecutionPolicyRepository;
import com.rover.agent.core.repository.AutonomousActionBudgetRepository;
import com.rover.agent.core.repository.GatewayConfigActionRepository;
import com.rover.agent.core.repository.IncidentRepository;
import com.rover.agent.core.repository.KnowledgeDocumentRepository;
import com.rover.agent.runtime.timeline.JdbcChangeTimeline;
import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.RoverDataSource;
import com.rover.common.db.SqlDialect;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 通过 JDBC 持久化 Agent 会话、事件、任务、变更动作、治理策略与知识文档的门面类。
 *
 * <p>内部将 JDBC 模板（{@link AgentJdbcTemplate}）、Schema 迁移（{@link AgentSchemaMigrations}）
 * 与各领域仓储解耦为包级协作类，共用同一连接与监视器锁以保证跨表事务一致性。</p>
 */
public final class JdbcAgentStore implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(JdbcAgentStore.class);

    /** 独立于会话的审计记录；删除工作区不会删除历史执行证据。 */
    public record Audit(long id, String kind, String aggregateId, String actor, String namespace,
                        String payloadJson, long createdAtMillis) { }

    /** 持久化后台任务队列记录。 */
    public record Job(String taskId, String kind, String payloadJson, long attempt, String state,
                      String budgetJson, long notBeforeMillis) { }

    private final DatabaseConfig dbConfig;
    private final SqlDialect dialect;
    private final Connection connection;
    private final AgentJdbcTemplate jdbc;
    private final JdbcGatewayConfigActionRepository gatewayConfigActions;
    private final JdbcSessionRepositories.Sessions sessions;
    private final JdbcSessionRepositories.Messages messages;
    private final JdbcSessionRepositories.Incidents incidents;
    private final JdbcTaskRepositories.Tasks tasks;
    private final JdbcTaskRepositories.Checkpoints checkpoints;
    private final JdbcActionRepositories.Actions actions;
    private final JdbcActionRepositories.ActionCommands actionCommands;
    private final JdbcActionRepositories.EffectVerifications effectVerifications;
    private final JdbcGovernanceRepositories.Certifications certifications;
    private final JdbcGovernanceRepositories.AlertLifecycles alertLifecycles;
    private final JdbcGovernanceRepositories.AutoPolicies autoPolicies;
    private final JdbcGovernanceRepositories.AutonomousBudget autonomousBudget;
    private final JdbcKnowledgeRepositories.KnowledgeDocuments knowledgeDocuments;
    private final JdbcKnowledgeRepositories.ResourceNotes resourceNotes;
    private final JdbcDurableJobSupport durableJobs;
    private final JdbcCaseQuerySupport caseQueries;

    public JdbcAgentStore(String dbPath) {
        this(DatabaseConfig.sqlite(dbPath));
    }

    public JdbcAgentStore(DatabaseConfig config) {
        this.dbConfig = Objects.requireNonNull(config, "Agent 数据库配置不能为空");
        this.dialect = SqlDialect.forType(config.type());
        try {
            this.connection = RoverDataSource.openDirectConnection(config);
            this.jdbc = new AgentJdbcTemplate(connection, this);
            this.gatewayConfigActions = new JdbcGatewayConfigActionRepository(jdbc);
            this.sessions = new JdbcSessionRepositories.Sessions(jdbc, gatewayConfigActions);
            this.messages = new JdbcSessionRepositories.Messages(jdbc);
            this.incidents = new JdbcSessionRepositories.Incidents(jdbc);
            this.tasks = new JdbcTaskRepositories.Tasks(jdbc);
            this.checkpoints = new JdbcTaskRepositories.Checkpoints(jdbc);
            this.actions = new JdbcActionRepositories.Actions(jdbc, sessions);
            this.actionCommands = new JdbcActionRepositories.ActionCommands(jdbc);
            this.effectVerifications = new JdbcActionRepositories.EffectVerifications(jdbc);
            this.certifications = new JdbcGovernanceRepositories.Certifications(jdbc);
            this.alertLifecycles = new JdbcGovernanceRepositories.AlertLifecycles(jdbc);
            this.autoPolicies = new JdbcGovernanceRepositories.AutoPolicies(jdbc);
            this.autonomousBudget = new JdbcGovernanceRepositories.AutonomousBudget(jdbc);
            this.knowledgeDocuments = new JdbcKnowledgeRepositories.KnowledgeDocuments(jdbc);
            this.resourceNotes = new JdbcKnowledgeRepositories.ResourceNotes(jdbc);
            this.durableJobs = new JdbcDurableJobSupport(jdbc);
            this.caseQueries = new JdbcCaseQuerySupport(jdbc, actions);

            AgentSchemaMigrations.migrate(connection, dialect);
            durableJobs.recoverOnStartup(sessions, checkpoints, actions);
        } catch (SQLException ex) {
            throw new IllegalStateException("打开 Agent 库失败: " + config.displayTarget(), ex);
        }
        log.info("Agent 会话与调查记录已就绪: {}（schema v{}）", config.displayTarget(), schemaVersion());
    }

    public DatabaseConfig databaseConfig() {
        return dbConfig;
    }

    // ---------------------------------------------------------------- 领域仓储访问

    public AgentSessionRepository sessions() {
        return sessions;
    }

    public AgentMessageRepository messages() {
        return messages;
    }

    public IncidentRepository incidents() {
        return incidents;
    }

    public AgentTaskRepository tasks() {
        return tasks;
    }

    public AgentCheckpointRepository checkpoints() {
        return checkpoints;
    }

    /** 变更记录：提议、批准、执行与回滚的全过程都落在 agent_action 一行里。 */
    public AgentActionRepository actions() {
        return actions;
    }

    public ActionCommandRepository actionCommands() {
        return actionCommands;
    }

    public GatewayConfigActionRepository gatewayConfigActions() {
        return gatewayConfigActions;
    }

    public KnowledgeDocumentRepository knowledgeDocuments() {
        return knowledgeDocuments;
    }

    public ActionEffectVerificationRepository effectVerifications() {
        return effectVerifications;
    }

    public AlertLifecycleRepository alertLifecycles() {
        return alertLifecycles;
    }

    public AutoExecutionPolicyRepository autoExecutionPolicies() {
        return autoPolicies;
    }

    public ActionCertificationRepository actionCertifications() {
        return certifications;
    }

    public AutonomousActionBudgetRepository autonomousActionBudget() {
        return autonomousBudget;
    }

    // ---------------------------------------------------------------- 资源笔记

    /** 资源笔记：有已确认根因的调查才会写，按资源键读一条。 */
    public synchronized Optional<ResourceNote> findNote(String resourceKey) {
        return resourceNotes.findNote(resourceKey);
    }

    public synchronized void saveNote(ResourceNote note) {
        resourceNotes.saveNote(note);
    }

    public synchronized Optional<ResourceNote> reviewNote(String resourceKey, String namespace, long expectedVersion,
                                                          String actor, ResourceNote.ReviewStatus status,
                                                          String correction, long now) {
        return resourceNotes.reviewNote(resourceKey, namespace, expectedVersion, actor, status, correction, now);
    }

    // ---------------------------------------------------------------- 审计与案例投影

    public synchronized void appendAudit(String kind, String aggregateId, String actor,
                                         String namespace, Object payload) {
        jdbc.appendAudit(kind, aggregateId, actor, namespace, payload);
    }

    public synchronized List<Audit> audit(String namespace, long after, int limit) {
        return caseQueries.audit(namespace, after, limit);
    }

    /** Bounded audit history for case actions and scoped retrospective review decisions. */
    public synchronized List<Audit> caseAudit(String incidentId, String sessionId, String namespace,
                                              ResourceScope scope, int limit) {
        return caseQueries.caseAudit(incidentId, sessionId, namespace, scope, limit);
    }

    public synchronized List<TaskEvent> caseTaskEvents(String incidentId, String sessionId, int limit) {
        return caseQueries.caseTaskEvents(incidentId, sessionId, limit);
    }

    public synchronized List<TaskView> caseTasks(String incidentId, String sessionId, int limit) {
        return caseQueries.caseTasks(incidentId, sessionId, limit);
    }

    public synchronized List<AgentAction> caseActions(String incidentId, String sessionId, int limit) {
        return caseQueries.caseActions(incidentId, sessionId, limit);
    }

    public synchronized List<GatewayConfigAction> caseConfigActions(String incidentId, String sessionId, int limit) {
        return caseQueries.caseConfigActions(incidentId, sessionId, limit);
    }

    public synchronized List<KnowledgeDocumentVersion> caseRetrospectives(ResourceScope scope,
                                                                          String incidentId, int limit) {
        return caseQueries.caseRetrospectives(scope, incidentId, limit);
    }

    public synchronized List<IncidentRetrospective> caseRetrospectiveDrafts(ResourceScope scope,
                                                                            String incidentId, int limit) {
        return caseQueries.caseRetrospectiveDrafts(scope, incidentId, limit);
    }

    // ---------------------------------------------------------------- 持久任务队列

    public synchronized void enqueueJob(String taskId, String kind, Object payload) {
        enqueueJob(taskId, kind, payload, 0);
    }

    public synchronized void enqueueJob(String taskId, String kind, Object payload, long notBeforeMillis) {
        durableJobs.enqueueJob(taskId, kind, payload, notBeforeMillis);
    }

    public synchronized List<Job> pendingJobs() {
        return durableJobs.pendingJobs();
    }

    public synchronized Optional<Job> claimJob(String taskId, long expectedAttempt) {
        return durableJobs.claimJob(taskId, expectedAttempt);
    }

    public synchronized void finishJob(String taskId, long attempt) {
        durableJobs.finishJob(taskId, attempt);
    }

    /** Cancel a job that has not yet reached the task registry and persist its cancellation atomically. */
    public synchronized boolean cancelUnregisteredJob(String taskId, Runnable cancellation) {
        return durableJobs.cancelUnregisteredJob(taskId, cancellation);
    }

    public synchronized void saveBudget(String taskId, long attempt, Object state) {
        durableJobs.saveBudget(taskId, attempt, state);
    }

    public synchronized boolean currentAttempt(String taskId, long attempt) {
        return durableJobs.currentAttempt(taskId, attempt);
    }

    public synchronized void withCurrentAttempt(String taskId, long attempt, Runnable write) {
        durableJobs.withCurrentAttempt(taskId, attempt, write);
    }

    // ---------------------------------------------------------------- 运维与生命周期

    /** 当前 schema 版本；迁移只前进不回退，启动日志与诊断都看它。 */
    public synchronized int schemaVersion() {
        try {
            return AgentSchemaMigrations.currentVersion(connection);
        } catch (SQLException ex) {
            throw new IllegalStateException("读取 schema 版本失败", ex);
        }
    }

    /** 嵌入式数据库的在线一致性备份（SQLite 使用 VACUUM INTO，H2 使用 BACKUP TO）。 */
    public synchronized void backup(Path destination) {
        try {
            Files.createDirectories(destination.toAbsolutePath().getParent());
            if (Files.exists(destination)) {
                throw new IllegalArgumentException("备份目标已存在");
            }
            dialect.backupTo(connection, destination);
        } catch (SQLException | IOException ex) {
            throw new IllegalStateException("一致性备份失败", ex);
        }
    }

    public synchronized boolean healthy() {
        try {
            return connection.isValid(2)
                    && AgentSchemaMigrations.currentVersion(connection) == AgentSchemaMigrations.latestVersion();
        } catch (SQLException ex) {
            return false;
        }
    }

    public JdbcChangeTimeline timeline() {
        return new JdbcChangeTimeline(connection, this);
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (SQLException ex) {
            log.warn("关闭 Agent 库失败", ex);
        }
    }
}
