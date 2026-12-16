package com.rover.admin.security;

import com.rover.admin.web.AdminApiPaths;
import com.rover.common.json.JsonCodec;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 控制台必须先登录。账号在持久化记录库的 {@code admin_user} 表里，由 {@link AdminUserStore} 提供。
 *
 * 页面没登录就跳到登录页，接口没登录回 401；同时启用 CSRF、安全响应头与登录防爆破限流。
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
public class AdminSecurityConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AdminSecurityConfiguration.class);

    private static final String LOGIN_PAGE = "/login.html";
    private static final String LOGIN_PROCESSING_URL = "/login";
    private static final String LOGOUT_URL = "/api/logout";
    private static final String CSP_POLICY =
            "default-src 'self'; script-src 'self' 'unsafe-eval'; style-src 'self' 'unsafe-inline'; "
                    + "img-src 'self' data:; font-src 'self'; connect-src 'self'; "
                    + "frame-ancestors 'none'; base-uri 'self'; form-action 'self'";

    /** 登录页、登录提交、登录态查询和静态资源不要求已登录。 */
    private static final String[] PUBLIC_PATHS = {
            LOGIN_PAGE, LOGIN_PROCESSING_URL, AdminApiPaths.PREFIX + AdminApiPaths.AUTH_STATUS,
            "/css/**", "/js/**", "/vendor/**", "/images/**", "/favicon.svg", "/favicon.ico", "/error"
    };

    @Bean
    public PasswordEncoder adminPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public LoginRateLimiter loginRateLimiter() {
        return new LoginRateLimiter();
    }

    @Bean
    public SecurityFilterChain adminSecurityFilterChain(
            HttpSecurity http,
            AgentSecurityService agentSecurity,
            LoginRateLimiter loginRateLimiter) throws Exception {
        http.addFilterBefore(new AgentSecurityFilters.Machine(agentSecurity), CsrfFilter.class);
        http.addFilterBefore(loginRateLimitFilter(loginRateLimiter), UsernamePasswordAuthenticationFilter.class);
        http.addFilterAfter(new AgentSecurityFilters.Permissions(agentSecurity), AnonymousAuthenticationFilter.class);
        http.addFilterAfter(new AgentSecurityFilters.ReleasePayload(), AgentSecurityFilters.Permissions.class);

        http.headers(headers -> headers
                .frameOptions(frame -> frame.deny())
                .contentTypeOptions(Customizer.withDefaults())
                .referrerPolicy(ref -> ref.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                .contentSecurityPolicy(csp -> csp.policyDirectives(CSP_POLICY)));

        http.csrf(csrf -> csrf
                .ignoringRequestMatchers(request -> (AgentSecurityFilters.INGEST.equals(AgentSecurityFilters.path(request))
                        || AgentSecurityFilters.RELEASE_INGEST.equals(AgentSecurityFilters.path(request)))
                        && "POST".equals(request.getMethod()) && request.getAttribute(AgentSecurityFilters.MACHINE) != null)
                .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()));

        http.authorizeHttpRequests(auth -> auth
                .requestMatchers(PUBLIC_PATHS).permitAll()
                // 仅探活端点与默认关闭的 prometheus 路由不拦登录，其它 Actuator 端点（含 info）必须登录
                .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/prometheus").permitAll()
                .anyRequest().authenticated());

        http.formLogin(form -> form
                .loginPage(LOGIN_PAGE)
                .loginProcessingUrl(LOGIN_PROCESSING_URL)
                .usernameParameter("username")
                .passwordParameter("password")
                .successHandler((request, response, authentication) -> {
                    loginRateLimiter.recordSuccess(
                            LoginRateLimiter.keyOf(request.getRemoteAddr(), authentication.getName()));
                    log.info("控制台登录成功：用户={}", authentication.getName());
                    response.sendRedirect(safeRedirect(request.getParameter("redirect")));
                })
                .failureHandler((request, response, exception) -> {
                    boolean locked = loginRateLimiter.recordFailure(
                            LoginRateLimiter.keyOf(request.getRemoteAddr(), request.getParameter("username")));
                    response.sendRedirect(LOGIN_PAGE + (locked ? "?locked=1" : "?error=1"));
                })
                .permitAll());

        http.logout(logout -> logout
                .logoutRequestMatcher(PathPatternRequestMatcher.pathPattern(HttpMethod.POST, LOGOUT_URL))
                .logoutSuccessHandler((request, response, authentication) -> response.setStatus(HttpServletResponse.SC_OK))
                .invalidateHttpSession(true)
                .deleteCookies("ROVERADMIN_SESSION", "XSRF-TOKEN"));

        http.sessionManagement(session -> session.sessionFixation(fixation -> fixation.changeSessionId()));
        http.exceptionHandling(handling -> handling.authenticationEntryPoint(apiAwareEntryPoint()));
        log.info("控制台登录已启用，未登录不能进入页面和接口");
        return http.build();
    }

    private static OncePerRequestFilter loginRateLimitFilter(LoginRateLimiter rateLimiter) {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(
                    HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
                    throws ServletException, IOException {
                if ("POST".equalsIgnoreCase(request.getMethod())
                        && LOGIN_PROCESSING_URL.equals(request.getServletPath())) {
                    String key = LoginRateLimiter.keyOf(request.getRemoteAddr(), request.getParameter("username"));
                    if (rateLimiter.isLocked(key)) {
                        response.sendRedirect(LOGIN_PAGE + "?locked=1");
                        return;
                    }
                }
                filterChain.doFilter(request, response);
            }
        };
    }

    /** 接口回 401，页面跳到登录页。 */
    private static AuthenticationEntryPoint apiAwareEntryPoint() {
        return (request, response, exception) -> {
            if (request.getRequestURI().startsWith("/api/")) {
                writeJson(response, HttpServletResponse.SC_UNAUTHORIZED, "请先登录控制台");
            } else {
                response.sendRedirect(LOGIN_PAGE);
            }
        };
    }

    /**
     * 只接受站内路径，避免登录后被带去外部地址。
     *
     * <p>只挡 {@code //} 不够：浏览器按 WHATWG URL 规范把反斜杠当斜杠处理，
     * {@code /\evil.com} 会解析成 {@code //evil.com} 跳去外站。因此这里额外拒绝
     * 反斜杠、控制字符，以及第二个字符为 {@code /} 或 {@code \} 的情况。
     */
    static String safeRedirect(String redirect) {
        if (redirect == null || redirect.isBlank() || !redirect.startsWith("/")) {
            return "/";
        }
        if (redirect.length() > 1 && (redirect.charAt(1) == '/' || redirect.charAt(1) == '\\')) {
            return "/";
        }
        for (int i = 0; i < redirect.length(); i++) {
            char c = redirect.charAt(i);
            if (c == '\\' || c < 0x20 || c == 0x7f) {
                return "/";
            }
        }
        return redirect;
    }

    private static void writeJson(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JsonCodec.toJson(Map.of("code", status, "message", message)));
        response.getWriter().flush();
    }
}
