package com.rover.admin.security;

import com.rover.agent.core.port.AgentAccess;
import com.rover.agent.core.port.AgentAccess.Permission;
import com.rover.agent.core.util.AuditActor;
import com.rover.common.json.JsonCodec;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 控制台与 Agent API 的三段式安全过滤器集合：
 * <ul>
 *   <li>{@link Machine}：校验 Bearer 机器令牌，仅放行匹配的告警或发布事件入口；</li>
 *   <li>{@link Permissions}：按路径与 HTTP 方法执行实时 RBAC 权限校验与写停开关拦截；</li>
 *   <li>{@link ReleasePayload}：在 JSON 反序列化前对发布事件请求体施加 16KiB 硬上限。</li>
 * </ul>
 */
final class AgentSecurityFilters {

    static final String MACHINE = AgentSecurityFilters.class.getName() + ".machine";
    static final String INGEST = "/api/agent/events/ingest";
    static final String RELEASE_INGEST = "/api/agent/releases/ingest";

    private static final String BEARER_PREFIX = "Bearer ";
    private static final int MAX_RELEASE_PAYLOAD_BYTES = 16_384;

    private AgentSecurityFilters() {
    }

    static String path(HttpServletRequest request) {
        String servletPath = request.getServletPath();
        if (!servletPath.isEmpty()) {
            return servletPath;
        }
        return request.getRequestURI().substring(request.getContextPath().length());
    }

    static final class Machine extends OncePerRequestFilter {

        private final AgentSecurityService security;

        Machine(AgentSecurityService security) {
            this.security = security;
        }

        @Override
        protected void doFilterInternal(
                HttpServletRequest request,
                HttpServletResponse response,
                FilterChain chain) throws ServletException, IOException {
            String header = request.getHeader("Authorization");
            if (header == null || !header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
                chain.doFilter(request, response);
                return;
            }
            String requestPath = path(request);
            boolean isIngestEndpoint = INGEST.equals(requestPath) || RELEASE_INGEST.equals(requestPath);
            if (!isIngestEndpoint || !"POST".equals(request.getMethod())) {
                error(response, HttpServletResponse.SC_FORBIDDEN, "机器令牌仅可向对应事件入口提交");
                return;
            }

            AgentSecurityService.Machine machine;
            try {
                machine = security.authenticate(header.substring(BEARER_PREFIX.length()));
            } catch (AgentAccess.Denied denied) {
                error(response, HttpServletResponse.SC_FORBIDDEN, "机器来源没有有效处理账号");
                return;
            }
            if (machine == null) {
                error(response, HttpServletResponse.SC_UNAUTHORIZED, "机器令牌无效、过期或已撤销");
                return;
            }

            String allowedPath = MachineTokenStore.PURPOSE_RELEASE.equals(machine.purpose())
                    ? RELEASE_INGEST
                    : INGEST;
            if (!allowedPath.equals(requestPath)) {
                error(response, HttpServletResponse.SC_FORBIDDEN, "机器令牌用途与事件入口不匹配");
                return;
            }

            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    machine.principal(),
                    null,
                    List.of(new SimpleGrantedAuthority("ROLE_CONNECTOR"))));
            SecurityContextHolder.setContext(context);
            request.setAttribute(MACHINE, machine);

            try (var audit = AuditActor.enter(machine.principal())) {
                chain.doFilter(request, response);
            }
        }
    }

    static final class Permissions extends OncePerRequestFilter {

        private final AgentSecurityService security;

        Permissions(AgentSecurityService security) {
            this.security = security;
        }

        @Override
        protected void doFilterInternal(
                HttpServletRequest request,
                HttpServletResponse response,
                FilterChain chain) throws ServletException, IOException {
            Authentication actor = SecurityContextHolder.getContext().getAuthentication();
            String requestPath = path(request);
            if (actor == null
                    || !actor.isAuthenticated()
                    || actor instanceof AnonymousAuthenticationToken
                    || !requestPath.startsWith("/api/")
                    || requestPath.equals("/api/auth/status")
                    || requestPath.equals("/api/logout")) {
                chain.doFilter(request, response);
                return;
            }
            if (request.getAttribute(MACHINE) != null) {
                chain.doFilter(request, response);
                return;
            }

            try {
                security.require(actor.getName(), permission(requestPath, request.getMethod()));
            } catch (AgentAccess.Denied denied) {
                error(response, HttpServletResponse.SC_FORBIDDEN, "当前账号没有此操作权限，或已被撤权");
                return;
            }

            boolean isReadOnlyMethod = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
            if (!isReadOnlyMethod && !requestPath.startsWith("/api/agent/") && security.writesStopped()) {
                error(response, HttpServletResponse.SC_FORBIDDEN, "生产写入已暂停");
                return;
            }

            try (var audit = AuditActor.enter(actor.getName())) {
                chain.doFilter(request, response);
            }
        }
    }

    /**
     * 两个机器/告警入口的请求体限额：在 JSON 反序列化之前就挡掉超大 body。
     *
     * <p>字段级长度校验都发生在解析之后，超大 body 那时已经在堆上成形；
     * Tomcat 的 maxPostSize 只约束 form 表单，对 application/json 不生效。
     * 发布事件与告警接入的契约都很小，统一限制 16KiB。
     */
    static final class ReleasePayload extends OncePerRequestFilter {

        @Override
        protected void doFilterInternal(
                HttpServletRequest request,
                HttpServletResponse response,
                FilterChain chain) throws ServletException, IOException {
            String requestPath = path(request);
            boolean guarded = "POST".equals(request.getMethod())
                    && (RELEASE_INGEST.equals(requestPath) || INGEST.equals(requestPath));
            if (!guarded) {
                chain.doFilter(request, response);
                return;
            }
            String label = RELEASE_INGEST.equals(requestPath) ? "发布事件" : "告警事件";
            if (request.getContentLengthLong() > MAX_RELEASE_PAYLOAD_BYTES) {
                error(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, label + "不得超过 16KiB");
                return;
            }
            byte[] bytes = request.getInputStream().readNBytes(MAX_RELEASE_PAYLOAD_BYTES + 1);
            if (bytes.length > MAX_RELEASE_PAYLOAD_BYTES) {
                error(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, label + "不得超过 16KiB");
                return;
            }

            var body = new ByteArrayInputStream(bytes);
            var wrapped = new HttpServletRequestWrapper(request) {
                @Override
                public ServletInputStream getInputStream() {
                    return new ServletInputStream() {
                        @Override
                        public int read() {
                            return body.read();
                        }

                        @Override
                        public int read(byte[] target, int offset, int length) {
                            return body.read(target, offset, length);
                        }

                        @Override
                        public boolean isFinished() {
                            return body.available() == 0;
                        }

                        @Override
                        public boolean isReady() {
                            return true;
                        }

                        @Override
                        public void setReadListener(ReadListener listener) {
                            throw new IllegalStateException("发布入口使用同步请求体读取");
                        }
                    };
                }
            };
            chain.doFilter(wrapped, response);
        }
    }

    static Permission permission(String path, String method) {
        boolean read = "GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method);

        if (path.equals("/api/agent/security/me")) {
            return Permission.READ;
        }
        if (path.equals("/api/agent/actions/reconciliation")) {
            return Permission.MANAGE_SYSTEM;
        }
        if (path.equals("/api/routes/instances/isolations")) {
            return read ? Permission.READ : Permission.MANAGE_SYSTEM;
        }
        if (path.equals("/api/agent/routes/instances/isolations")) {
            return Permission.MANAGE_SYSTEM;
        }
        if (path.equals("/api/agent/actions/certifications")
                || path.startsWith("/api/agent/actions/certifications/")
                || path.equals("/api/agent/actions/shadow-candidates")
                || (path.startsWith("/api/agent/actions/") && path.endsWith("/shadow-assessment"))) {
            return Permission.POLICY_ADMIN;
        }
        if (path.startsWith("/api/agent/operations") || path.equals("/api/agent/security/users")) {
            return Permission.MANAGE_SYSTEM;
        }
        // 模型配置的真实路由是 /api/model/*（AdminApiPaths.PREFIX + MODEL_CONFIG/TEST/VERIFY），
        // 不是 /api/agent/model——写错前缀会让这条守卫变成死代码，VIEWER 能读到
        // baseUrl、masterKeyState 和配置文件的绝对路径。
        if (path.startsWith("/api/agent/security/")
                || path.startsWith("/api/agent/model")
                || path.startsWith("/api/model")
                || path.startsWith("/api/agent/policies/autonomous")
                || path.startsWith("/api/agent/knowledge/documents")
                || path.startsWith("/api/agent/knowledge/resource-notes")) {
            return Permission.POLICY_ADMIN;
        }
        if (path.startsWith("/api/agent/incidents/") && read) {
            return Permission.READ;
        }
        if (path.startsWith("/api/agent/actions/sessions/") && path.endsWith("/approval-progress")) {
            return Permission.READ;
        }
        if (path.startsWith("/api/agent/actions/") && path.endsWith("/approval-progress")) {
            return Permission.APPROVE;
        }
        if (path.startsWith("/api/agent/actions/") && path.endsWith("/reconcile")) {
            return Permission.MANAGE_SYSTEM;
        }
        if (path.equals("/api/agent/config-actions")) {
            return Permission.PROPOSE;
        }
        if (path.startsWith("/api/agent/config-actions/")) {
            return configActionPermission(path, read);
        }
        if (read) {
            return Permission.READ;
        }
        if (path.startsWith("/api/agent/actions/")) {
            // resolve 与 approve/reject/rollback 同为写入口：它会把「结果未知」的变更
            // UNCERTAIN → RECONCILING 并下发一次对账执行，不能只凭 READ 放行。
            // 同表里 reconcile 要求 MANAGE_SYSTEM，这里至少要与 APPROVE 对齐。
            return Permission.APPROVE;
        }
        if (path.startsWith("/api/agent/v1/plans/") && path.endsWith("/versions")) {
            return Permission.PROPOSE;
        }
        if (path.equals(INGEST) || path.equals(RELEASE_INGEST)) {
            return Permission.INGEST;
        }
        return path.startsWith("/api/agent/") ? Permission.INVESTIGATE : Permission.MANAGE_SYSTEM;
    }

    private static Permission configActionPermission(String path, boolean read) {
        if (read) {
            return Permission.READ;
        }
        if (path.matches("/api/agent/config-actions/sessions/[^/]+/config-actions")) {
            return Permission.PROPOSE;
        }
        if (path.matches("/api/agent/config-actions/sessions/[^/]+/compensation-eligibility")) {
            return Permission.READ;
        }
        if (path.endsWith("/compensate")) {
            return Permission.PROPOSE;
        }
        if (path.endsWith("/reconcile") || path.endsWith("/approve") || path.endsWith("/reject")) {
            return Permission.APPROVE;
        }
        return Permission.PROPOSE;
    }

    private static void error(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", status);
        body.put("message", message);
        response.getWriter().write(JsonCodec.toJson(body));
    }
}
