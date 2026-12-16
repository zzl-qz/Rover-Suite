package com.rover.admin.security;

import com.rover.admin.web.AdminApiPaths;
import com.rover.common.util.Checks;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 登录页和前端启动时用它拿 CSRF 令牌、判断当前登录态，并支持已登录账号自助修改口令。
 */
@RestController
@RequestMapping(AdminApiPaths.PREFIX)
public class AdminAuthController {

    private final AgentSecurityService security;

    public AdminAuthController(AgentSecurityService security) {
        this.security = security;
    }

    public record PasswordChangeRequest(String currentPassword, String newPassword) { }

    /** 当前登录态。匿名令牌不算已登录。 */
    @GetMapping(AdminApiPaths.AUTH_STATUS)
    public Map<String, Object> status(
            Authentication authentication,
            HttpServletRequest request,
            CsrfToken csrfToken) {
        boolean loggedIn = authentication != null
                && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken);
        List<String> permissions = loggedIn
                ? security.permissions(authentication.getName()).stream()
                        .map(Enum::name)
                        .sorted()
                        .toList()
                : List.of();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("authEnabled", true);
        body.put("authenticated", loggedIn);
        body.put("username", loggedIn ? authentication.getName() : "");
        body.put("permissions", permissions);
        body.put("writesStopped", security.writesStopped());
        body.put("usingDefaultPassword", loggedIn && security.usingDefaultPassword());
        body.put("csrfToken", csrfToken == null ? "" : csrfToken.getToken());
        body.put("csrfHeaderName", csrfToken == null ? "X-XSRF-TOKEN" : csrfToken.getHeaderName());
        body.put("csrfParameterName", csrfToken == null ? "_csrf" : csrfToken.getParameterName());
        body.put("sessionTimeoutSeconds", sessionTimeout(request));
        return body;
    }

    /** 已登录用户自助修改口令，修改成功后立即轮换 Session ID。 */
    @PostMapping(AdminApiPaths.AUTH_PASSWORD)
    public Map<String, Object> changePassword(
            Authentication authentication,
            HttpServletRequest request,
            @RequestBody PasswordChangeRequest body) {
        Checks.isTrue(
                authentication != null
                        && authentication.isAuthenticated()
                        && !(authentication instanceof AnonymousAuthenticationToken),
                () -> new IllegalArgumentException("请先登录控制台"));
        Checks.isNotNull(body, () -> new IllegalArgumentException("请求体不能为空"));
        security.changeOwnPassword(
                authentication.getName(), body.currentPassword(), body.newPassword());
        if (request != null && request.getSession(false) != null) {
            request.changeSessionId();
        }
        return Map.of("status", "OK", "message", "口令已更新");
    }

    private static int sessionTimeout(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        return session == null ? -1 : session.getMaxInactiveInterval();
    }
}
