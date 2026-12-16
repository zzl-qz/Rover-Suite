package com.rover.admin.agent;

import com.rover.agent.core.context.AgentRequestOptions;
import com.rover.agent.core.event.TaskEvent;
import com.rover.agent.core.event.TaskEventSubscriber;
import com.rover.agent.core.event.TaskEventSubscription;
import com.rover.agent.core.event.TaskEventType;
import com.rover.agent.core.model.ActionEffectVerification;
import com.rover.agent.core.model.AgentAction;
import com.rover.agent.core.model.AlertEventState;
import com.rover.agent.core.model.AlertIngestResult;
import com.rover.agent.core.model.ResourceTarget;
import com.rover.agent.core.model.Session;
import com.rover.agent.core.model.TaskView;
import com.rover.agent.core.model.TimeRange;
import com.rover.agent.core.port.AgentAccess;
import com.rover.agent.runtime.AgentOrchestrator;
import com.rover.agent.runtime.metrics.AgentMetrics;
import com.rover.agent.runtime.repository.AgentStore;
import com.rover.agent.runtime.task.AlertDeliveryConflictException;
import com.rover.agent.runtime.task.InvestigationTaskRegistry;
import com.rover.agent.runtime.task.SessionTaskRunningException;
import com.rover.agent.runtime.task.WorkspaceRetention;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Agent 会话、消息、任务与事件接口。
 * 用户身份取自认证上下文，调查流程委托 {@link AgentOrchestrator}。
 */
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    /** 事件流超时：调查期间可能长时间没有增量，超时后前端重连并靠补发快照对齐。 */
    private static final long STREAM_TIMEOUT_MILLIS = 180_000L;

    /** 聚合视图一次返回的任务条数上限：再多也只是把内存扫描拖长，历史任务应按需单独取。 */
    private static final int MAX_WORKSPACE_TASKS = 100;

    /** 会话标题最大长度，与 {@link AgentOrchestrator} 保持一致。 */
    private static final int MAX_SESSION_TITLE_LENGTH = 60;

    private static final String ERR_BAD_REQUEST = "BAD_REQUEST";
    private static final String ERR_SESSION_TASK_RUNNING = "SESSION_TASK_RUNNING";
    private static final String ERR_TASK_BUSY = "TASK_BUSY";
    private static final String ERR_TASK_NOT_CANCELLABLE = "TASK_NOT_CANCELLABLE";
    private static final String ERR_ALERT_IDEMPOTENCY_CONFLICT = "ALERT_IDEMPOTENCY_CONFLICT";
    private static final String ERR_SESSION_HAS_PENDING_ACTIONS = "SESSION_HAS_PENDING_ACTIONS";
    private static final String ERR_SESSION_HAS_UNVERIFIED_ACTIONS = "SESSION_HAS_UNVERIFIED_ACTIONS";
    private static final String ERR_SESSION_HAS_PENDING_CONFIG_ACTIONS = "SESSION_HAS_PENDING_CONFIG_ACTIONS";
    private static final String ERR_SESSION_DELETE_CONFLICT = "SESSION_DELETE_CONFLICT";
    private static final String ERR_STORAGE_UNAVAILABLE = "STORAGE_UNAVAILABLE";

    private static final String AUDIT_SESSION_RENAMED = "SESSION_RENAMED";
    private static final String AUDIT_SESSION_DELETED = "SESSION_DELETED";

    private final AgentOrchestrator agent;
    private final AgentMetrics metrics;
    private final AgentAccess access;
    private final AgentStore store;
    private final WorkspaceRetention retention;
    private final InvestigationTaskRegistry taskRegistry;

    public AgentController(AgentOrchestrator agent, AgentMetrics metrics) {
        this(agent, metrics, AgentAccess.local(), null, null, null);
    }

    @Autowired
    public AgentController(
            AgentOrchestrator agent,
            AgentMetrics metrics,
            ObjectProvider<AgentAccess> access,
            ObjectProvider<AgentStore> store,
            ObjectProvider<WorkspaceRetention> retention,
            ObjectProvider<InvestigationTaskRegistry> taskRegistry) {
        this(agent,
                metrics,
                access.getIfAvailable(AgentAccess::local),
                store.getIfAvailable(),
                retention.getIfAvailable(),
                taskRegistry.getIfAvailable());
    }

    AgentController(
            AgentOrchestrator agent,
            AgentMetrics metrics,
            AgentAccess access,
            AgentStore store,
            WorkspaceRetention retention,
            InvestigationTaskRegistry taskRegistry) {
        this.agent = agent;
        this.metrics = metrics == null ? AgentMetrics.NOOP : metrics;
        this.access = access == null ? AgentAccess.local() : access;
        this.store = store;
        this.retention = retention;
        this.taskRegistry = taskRegistry;
    }

    /** 新建会话。 */
    @PostMapping("/sessions")
    public ResponseEntity<Session> createSession(Authentication authentication,
                                                 @RequestBody(required = false) SessionRequest request) {
        String title = request == null ? null : request.title();
        return ResponseEntity.ok(agent.startSession(user(authentication), title));
    }

    /** 当前用户的会话列表（按创建顺序）。 */
    @GetMapping("/sessions")
    public ResponseEntity<List<Session>> sessions(Authentication authentication) {
        return ResponseEntity.ok(agent.sessions(user(authentication)));
    }

    /**
     * 重命名当前用户的会话标题。
     * 需要 {@link AgentAccess.Permission#INVESTIGATE} 权限；仅允许修改归属当前用户且在当前范围内的会话。
     */
    @PatchMapping("/sessions/{sessionId}")
    public ResponseEntity<?> renameSession(@PathVariable String sessionId,
                                           Authentication authentication,
                                           @RequestBody(required = false) SessionRequest request) {
        String principal = user(authentication);
        if (principal == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        access.require(principal, AgentAccess.Permission.INVESTIGATE);
        String newTitle = normalizeSessionTitle(request == null ? null : request.title());
        if (newTitle == null) {
            return ResponseEntity.badRequest()
                    .body(commandError(ERR_BAD_REQUEST, "会话标题不能为空且不超过 60 字", null));
        }
        if (store == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(commandError(ERR_STORAGE_UNAVAILABLE, "会话存储未就绪", null));
        }
        Session owned = agent.session(sessionId, principal).orElse(null);
        if (owned == null) {
            return ResponseEntity.notFound().build();
        }
        Session updated = new Session(
                owned.sessionId(),
                owned.userId(),
                newTitle,
                owned.activeIncidentId(),
                owned.status(),
                owned.createdAtMillis(),
                System.currentTimeMillis(),
                owned.incidentIds(),
                owned.scope(),
                owned.targetNamespace());
        store.sessions().save(updated);
        appendSessionAudit(AUDIT_SESSION_RENAMED, sessionId, principal, owned.targetNamespace(),
                Map.of("oldTitle", nullToEmpty(owned.title()), "newTitle", newTitle));
        return ResponseEntity.ok(updated);
    }

    /**
     * 删除当前用户的会话及其下属消息、事件与历史任务。
     * 若会话仍有运行中任务、待处理/未确认路由变更、未完成效果核验或未决 Gateway 配置动作，拒绝删除并返回 409。
     */
    @DeleteMapping("/sessions/{sessionId}")
    public ResponseEntity<?> deleteSession(@PathVariable String sessionId, Authentication authentication) {
        String principal = user(authentication);
        if (principal == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        access.require(principal, AgentAccess.Permission.INVESTIGATE);
        if (store == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(commandError(ERR_STORAGE_UNAVAILABLE, "会话存储未就绪", null));
        }
        Session owned = agent.session(sessionId, principal).orElse(null);
        if (owned == null) {
            return ResponseEntity.notFound().build();
        }
        ResponseEntity<?> blocked = checkSessionDeletionGuards(sessionId);
        if (blocked != null) {
            return blocked;
        }
        try {
            if (retention != null) {
                retention.deleteSessionCascade(sessionId);
            } else {
                store.sessions().remove(sessionId);
            }
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(commandError(ERR_SESSION_DELETE_CONFLICT, ex.getMessage(), null));
        }
        appendSessionAudit(AUDIT_SESSION_DELETED, sessionId, principal, owned.targetNamespace(),
                Map.of("title", nullToEmpty(owned.title())));
        return ResponseEntity.ok(Map.of("sessionId", sessionId, "deleted", true));
    }

    /**
     * 登记消息并返回 202 任务句柄，调查由 Worker 异步执行。
     * 同会话已有任务返回 409；任务容量或队列已满返回 429。
     */
    @PostMapping("/sessions/{sessionId}/messages")
    public ResponseEntity<?> sendMessage(@PathVariable String sessionId, Authentication authentication,
                                         @RequestBody MessageRequest request) {
        AgentRequestOptions options = request == null ? AgentRequestOptions.none() : request.toOptions();
        String message = request == null ? null : request.message();
        TaskView task;
        try {
            task = agent.submit(sessionId, user(authentication), message, options).orElse(null);
        } catch (SessionTaskRunningException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(commandError(ERR_SESSION_TASK_RUNNING,
                    ex.getMessage(), ex.runningTaskId()));
        } catch (RejectedExecutionException ex) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(commandError(ERR_TASK_BUSY, "调查任务繁忙，请稍后再试", null));
        }
        if (task == null) {
            return ResponseEntity.notFound().build();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", task.sessionId());
        body.put("taskId", task.taskId());
        body.put("status", task.status());
        return ResponseEntity.accepted().body(body);
    }

    private ResponseEntity<?> checkSessionDeletionGuards(String sessionId) {
        Optional<TaskView> activeTask = store.tasks().findBySessionId(sessionId).stream()
                .filter(task -> task.status().active())
                .findFirst();
        if (activeTask.isPresent() || (taskRegistry != null && taskRegistry.hasActiveTasksInSession(sessionId))) {
            String runningTaskId = activeTask.map(TaskView::taskId).orElse(null);
            return ResponseEntity.status(HttpStatus.CONFLICT).body(commandError(
                    ERR_SESSION_TASK_RUNNING,
                    "会话仍有运行中的调查任务，请先取消或等待完成后再删除",
                    runningTaskId));
        }
        List<AgentAction> sessionActions = store.actions().bySession(sessionId);
        boolean hasUnsettledAction = sessionActions.stream()
                .anyMatch(action -> !action.status().settled());
        if (hasUnsettledAction) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(commandError(
                    ERR_SESSION_HAS_PENDING_ACTIONS,
                    "会话存在待审批、执行中或未确认的路由变更动作，暂不可删除",
                    null));
        }
        boolean hasUnverifiedEffect = sessionActions.stream().anyMatch(this::hasIncompleteVerification);
        if (hasUnverifiedEffect) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(commandError(
                    ERR_SESSION_HAS_UNVERIFIED_ACTIONS,
                    "会话存在尚未完成效果核验的变更动作，暂不可删除",
                    null));
        }
        if (store.gatewayConfigActions().hasNonTerminalForSession(sessionId)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(commandError(
                    ERR_SESSION_HAS_PENDING_CONFIG_ACTIONS,
                    "会话存在未决 Gateway 配置动作，暂不可删除",
                    null));
        }
        return null;
    }

    private boolean hasIncompleteVerification(AgentAction action) {
        for (ActionEffectVerification.Phase phase : ActionEffectVerification.Phase.values()) {
            Optional<ActionEffectVerification> verification =
                    store.effectVerifications().find(action.actionId(), phase);
            if (verification.isPresent() && verification.get().state() != ActionEffectVerification.State.COMPLETE) {
                return true;
            }
        }
        return false;
    }

    private void appendSessionAudit(String kind, String sessionId, String actor,
                                    String namespace, Map<String, Object> payload) {
        if (store != null && store.persistent() && store.durable().healthy()) {
            store.durable().appendAudit(kind, sessionId, actor, nullToEmpty(namespace), payload);
        }
    }

    private static String normalizeSessionTitle(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty() || trimmed.length() > MAX_SESSION_TITLE_LENGTH) {
            return null;
        }
        return trimmed;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /** 命令被拒时的统一错误体：{@code code} 供前端判断，{@code message} 供展示。 */
    private static Map<String, Object> commandError(String code, String message, String taskId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        if (taskId != null) {
            body.put("taskId", taskId);
        }
        return body;
    }

    /**
     * 聚合会话、消息、事件和最近任务；任务按创建时间倒序。
     * limit 默认 20，上限 100，仅限制任务条数。
     */
    @GetMapping("/sessions/{sessionId}/workspace")
    public ResponseEntity<AgentOrchestrator.Workspace> workspace(@PathVariable String sessionId,
                                                                 @RequestParam(defaultValue = "20") int limit,
                                                                 Authentication authentication) {
        int capped = Math.min(Math.max(limit, 1), MAX_WORKSPACE_TASKS);
        return agent.workspace(sessionId, user(authentication), capped).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * 任务详情：步骤、证据与结论。
     */
    @GetMapping("/tasks/{taskId}")
    public ResponseEntity<TaskView> task(@PathVariable String taskId, Authentication authentication) {
        return agent.task(taskId, user(authentication)).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * 协作式取消任务并发送 TASK_CANCELLED 事件。
     * 任务不存在或无权访问返回 404，任务已结束返回 409。
     */
    @PostMapping("/tasks/{taskId}/cancel")
    public ResponseEntity<?> cancelTask(@PathVariable String taskId, Authentication authentication) {
        if (agent.task(taskId, user(authentication)).isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        boolean cancelled = agent.cancel(taskId, user(authentication));
        if (!cancelled) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(commandError(ERR_TASK_NOT_CANCELLABLE, "任务已结束，无法取消", taskId));
        }
        return ResponseEntity.ok().build();
    }

    /**
     * 接收告警事件，创建独立会话并异步调查，返回 202 任务视图。
     * 接口需要登录；来源取认证主体，处理归属由服务端映射，不接受载荷指定账号。
     */
    @PostMapping("/events/ingest")
    public ResponseEntity<?> ingestEvent(
            @RequestBody IngestRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String deliveryId,
            Authentication authentication) {
        String sourceUserId = user(authentication);
        if (sourceUserId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        if (request == null || request.path() == null || request.path().isBlank()) {
            return ResponseEntity.badRequest()
                    .body(commandError(ERR_BAD_REQUEST, "缺少 path（要排查的路由前缀）", null));
        }
        if ((request.fromMillis() == null) != (request.toMillis() == null)) {
            return ResponseEntity.badRequest()
                    .body(commandError(ERR_BAD_REQUEST, "fromMillis 与 toMillis 需同时提供", null));
        }
        if (request.alertKey() == null || request.alertKey().isBlank() || request.state() == null) {
            return ResponseEntity.badRequest()
                    .body(commandError(ERR_BAD_REQUEST, "alertKey 和 state 必填", null));
        }
        if (deliveryId == null || deliveryId.isBlank()) {
            return ResponseEntity.badRequest()
                    .body(commandError(ERR_BAD_REQUEST, "缺少 Idempotency-Key 请求头", null));
        }
        try {
            AlertIngestResult result = agent.ingestAlert(
                    sourceUserId,
                    deliveryId,
                    request.alertKey(),
                    request.state(),
                    request.path(),
                    request.message(),
                    request.fromMillis(),
                    request.toMillis());
            HttpStatus status = result.duplicate() ? HttpStatus.OK : HttpStatus.ACCEPTED;
            return ResponseEntity.status(status).body(result);
        } catch (AlertDeliveryConflictException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(commandError(ERR_ALERT_IDEMPOTENCY_CONFLICT, ex.getMessage(), null));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(commandError(ERR_BAD_REQUEST, ex.getMessage(), null));
        }
    }

    /** 事件接入请求体：路由前缀必填；告警文本与观测窗口可选。 */
    public record IngestRequest(String path, String message, Long fromMillis, Long toMillis,
                                String alertKey, AlertEventState state) {
    }

    /**
     * 任务 SSE：先发送全量快照，再推送增量事件；终态或澄清时结束。
     * 事件类型作为名称，完整事件信封作为数据；发送由派发线程处理。
     * 任务不存在、不可观察或无权访问时返回 404。
     */
    @GetMapping(path = "/tasks/{taskId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> taskEvents(
            @PathVariable String taskId,
            Authentication authentication,
            @RequestHeader(value = "Last-Event-ID", required = false) Long after) {
        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT_MILLIS);
        TaskEventSseSubscriber subscriber = new TaskEventSseSubscriber(
                emitter,
                metrics,
                () -> access.require(user(authentication), AgentAccess.Permission.READ));
        emitter.onCompletion(subscriber::cancel);
        emitter.onError(error -> subscriber.cancel());
        emitter.onTimeout(() -> {
            subscriber.cancel();
            emitter.complete();
        });
        TaskEventSubscription subscription = (after == null
                ? agent.subscribeEvents(taskId, user(authentication), subscriber)
                : agent.subscribeEvents(taskId, user(authentication), after, subscriber))
                .orElse(null);
        if (subscription == null) {
            return ResponseEntity.notFound().build();
        }
        subscriber.attach(subscription);
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(emitter);
    }

    /** 当前用户身份；未登录（含匿名）时返回空，不接受前端提交的用户名。 */
    private static String user(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return null;
        }
        return authentication.getName();
    }

    /** 将任务事件写为 SSE；客户端断开时忽略发送和收尾异常。 */
    private static final class TaskEventSseSubscriber implements TaskEventSubscriber {

        private final SseEmitter emitter;
        private final AgentMetrics metrics;
        private final Runnable authorize;
        private final AtomicBoolean finished = new AtomicBoolean();

        /** 连接数指标的记账标志：只对「确实建立过的连接」加减，断开与收尾都不会把计数减成负数。 */
        private final AtomicBoolean counted = new AtomicBoolean();
        private volatile TaskEventSubscription subscription = TaskEventSubscription.NONE;

        private TaskEventSseSubscriber(SseEmitter emitter, AgentMetrics metrics, Runnable authorize) {
            this.emitter = emitter;
            this.metrics = metrics;
            this.authorize = authorize;
        }

        /** 订阅句柄在订阅成功之后才拿到；若期间连接已经结束，就地退订，避免留下无人消费的订阅。 */
        private void attach(TaskEventSubscription attached) {
            this.subscription = attached;
            if (finished.get()) {
                attached.cancel();
                return;
            }
            if (counted.compareAndSet(false, true)) {
                metrics.sseConnected();
            }
        }

        @Override
        public void onEvent(TaskEvent event) {
            if (finished.get()) {
                return;
            }
            write(event);
            // 终态与澄清点都是「本次不会再产出事件」：收尾让前端停止等待，否则只能等超时。
            if (event.type().terminal() || event.type() == TaskEventType.CLARIFICATION_REQUIRED) {
                finish();
            }
        }

        /** 断开、超时或出错：退订即可，任务执行不受影响，重连后靠快照对齐。 */
        private void cancel() {
            if (finished.compareAndSet(false, true)) {
                subscription.cancel();
            }
            release();
        }

        private void finish() {
            if (finished.compareAndSet(false, true)) {
                subscription.cancel();
                emitter.complete();
            }
            release();
        }

        private void write(TaskEvent event) {
            try {
                authorize.run();
                emitter.send(SseEmitter.event().id(Long.toString(event.eventId())).name(event.type().name())
                        .data(event, MediaType.APPLICATION_JSON));
            } catch (Exception ex) {
                finished.set(true);
                subscription.cancel();
                emitter.completeWithError(ex);
                release();
            }
        }

        /** 连接收尾：只在「这次连接确实计过数」时减一次，重复回调不会再减。 */
        private void release() {
            if (counted.compareAndSet(true, false)) {
                metrics.sseDisconnected();
            }
        }
    }

    /** 新建会话请求：标题可选，留空则由第一句提问推导。 */
    public record SessionRequest(String title) { }

    /**
     * 提问请求：{@code message} 是唯一必填项；其余是「高级上下文」里可折叠的手工指定项，全部可选。
     *
     * 对象三类互斥，路径优先于服务、服务优先于实例；时间范围要么都不填，要么填成合法闭区间。
     */
    public record MessageRequest(String message, String path, String service, String instance,
                                 Long fromMillis, Long toMillis, String recallSessionId) {

        AgentRequestOptions toOptions() {
            return new AgentRequestOptions(target(), timeRange(), recallSessionId);
        }

        private ResourceTarget target() {
            if (text(path) != null) {
                return ResourceTarget.route(text(path));
            }
            if (text(service) != null) {
                return ResourceTarget.service(text(service));
            }
            if (text(instance) != null) {
                return ResourceTarget.instance(text(instance));
            }
            return ResourceTarget.unknown();
        }

        private TimeRange timeRange() {
            if (fromMillis == null && toMillis == null) {
                return TimeRange.unspecified();
            }
            if (fromMillis == null || toMillis == null || fromMillis <= 0 || toMillis < fromMillis) {
                throw new IllegalArgumentException("时间范围不合法");
            }
            return new TimeRange(fromMillis, toMillis);
        }

        private static String text(String value) {
            return value == null || value.isBlank() ? null : value.trim();
        }
    }
}
