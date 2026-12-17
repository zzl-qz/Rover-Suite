package com.rover.admin.security;

import com.rover.admin.security.AdminAccess.Permission;
import com.rover.admin.web.AdminApiPaths;
import com.rover.common.json.JsonCodec;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 控制台 API 实时 RBAC 权限过滤器：按路径与 HTTP 方法校验实时账号权限，并在停机停写时拦截写请求。
 */
final class AdminSecurityFilters {

    private static final String AUTH_STATUS_PATH = AdminApiPaths.PREFIX + AdminApiPaths.AUTH_STATUS;
    private static final String AUTH_PASSWORD_PATH = AdminApiPaths.PREFIX + AdminApiPaths.AUTH_PASSWORD;
    private static final String LOGOUT_PATH = AdminApiPaths.PREFIX + AdminApiPaths.LOGOUT;

    private AdminSecurityFilters() {
    }

    static String path(HttpServletRequest request) {
        String servletPath = request.getServletPath();
        if (!servletPath.isEmpty()) {
            return servletPath;
        }
        return request.getRequestURI().substring(request.getContextPath().length());
    }

    static final class Permissions extends OncePerRequestFilter {

        private final AdminSecurityService security;

        Permissions(AdminSecurityService security) {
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
                    || !requestPath.startsWith(AdminApiPaths.PREFIX + "/")
                    || requestPath.equals(AUTH_STATUS_PATH)
                    || requestPath.equals(LOGOUT_PATH)) {
                chain.doFilter(request, response);
                return;
            }

            try {
                security.require(actor.getName(), permission(requestPath, request.getMethod()));
            } catch (AdminAccess.Denied denied) {
                error(response, HttpServletResponse.SC_FORBIDDEN, "当前账号没有此操作权限，或已被撤权");
                return;
            }

            boolean isReadOnlyMethod = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
            if (!isReadOnlyMethod && security.writesStopped()) {
                error(response, HttpServletResponse.SC_FORBIDDEN, "控制面写入已暂停");
                return;
            }

            try (var audit = AuditActor.enter(actor.getName())) {
                chain.doFilter(request, response);
            }
        }
    }

    static Permission permission(String path, String method) {
        boolean read = "GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method);
        if (read || AUTH_PASSWORD_PATH.equals(path)) {
            return Permission.READ;
        }
        return Permission.MANAGE_SYSTEM;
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
