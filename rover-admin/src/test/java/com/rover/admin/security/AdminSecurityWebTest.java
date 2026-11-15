package com.rover.admin.security;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** 未登录进不了控制台；默认账号口令都是 admin。 */
@SpringBootTest
@org.springframework.test.context.TestPropertySource(properties="rover.admin.log-store-path=./target/test-data/AdminSecurityWebTest/rover")
@AutoConfigureMockMvc
class AdminSecurityWebTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void rejectsApiCallsWithoutLogin() throws Exception {
        mockMvc.perform(get("/api/overview"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("请先登录控制台"));
        mockMvc.perform(get("/api/metrics"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/metrics/routes").param("routeId", "orders"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void redirectsPageRequestsToLoginPage() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/login.html"));
    }

    @Test
    void servesLoginPageAndAuthStatusWithoutLogin() throws Exception {
        mockMvc.perform(get("/login.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("loginForm")));

        mockMvc.perform(get("/api/auth/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authEnabled").value(true))
                .andExpect(jsonPath("$.authenticated").value(false))
                .andExpect(jsonPath("$.csrfToken").isNotEmpty());
    }

    @Test
    void doesNotExposeActuatorOnThePrimaryConsoleListener() throws Exception {
        mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isNotFound());
    }

    @Test
    void acceptsDefaultAccount() throws Exception {
        mockMvc.perform(post("/login").with(csrf())
                        .param("username", AdminUserStore.DEFAULT_USERNAME)
                        .param("password", AdminUserStore.DEFAULT_PASSWORD))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/"));
    }

    @Test
    void rejectsWrongPassword() throws Exception {
        mockMvc.perform(post("/login").with(csrf())
                        .param("username", AdminUserStore.DEFAULT_USERNAME)
                        .param("password", "nope"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/login.html?error=1"));
    }

    @Test
    void rejectsWriteRequestWithoutCsrfToken() throws Exception {
        mockMvc.perform(post("/api/configs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"component\":\"gateway\",\"key\":\"a\",\"value\":\"b\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void logoutRequiresPost() throws Exception {
        mockMvc.perform(get("/api/logout"))
                .andExpect(status().isUnauthorized());
    }

    /**
     * IKVCMM：登录失败次数过多应按来源锁定，返回 429。
     *
     * <p>每个用例用独立的远端地址，避免与其他测试共用同一份失败计数。
     */
    @Test
    void loginLocksOutAfterRepeatedFailures() throws Exception {
        String attacker = "203.0.113.50";
        String wrongPassword = "definitely-not-the-password";

        // 前 5 次失败还只是正常的登录失败提示
        for (int attempt = 1; attempt <= 5; attempt++) {
            mockMvc.perform(post("/login")
                            .with(csrf())
                            .with(request -> {
                                request.setRemoteAddr(attacker);
                                return request;
                            })
                            .param("username", "admin")
                            .param("password", wrongPassword))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/login.html?error=1"));
        }

        // 第 6 次起被锁定：423 不再是登录失败，而是限流
        mockMvc.perform(post("/login")
                        .with(csrf())
                        .with(request -> {
                            request.setRemoteAddr(attacker);
                            return request;
                        })
                        .param("username", "admin")
                        .param("password", wrongPassword))
                .andExpect(status().isTooManyRequests());

        // 锁定期内即使口令正确也被拒，认证根本不会执行
        mockMvc.perform(post("/login")
                        .with(csrf())
                        .with(request -> {
                            request.setRemoteAddr(attacker);
                            return request;
                        })
                        .param("username", "admin")
                        .param("password", "admin"))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void lockoutForOneSourceDoesNotAffectAnother() throws Exception {
        String noisy = "203.0.113.51";
        for (int attempt = 1; attempt <= 6; attempt++) {
            mockMvc.perform(post("/login")
                    .with(csrf())
                    .with(request -> {
                        request.setRemoteAddr(noisy);
                        return request;
                    })
                    .param("username", "admin")
                    .param("password", "wrong"));
        }
        // 另一个来源仍可正常登录
        mockMvc.perform(post("/login")
                        .with(csrf())
                        .with(request -> {
                            request.setRemoteAddr("203.0.113.52");
                            return request;
                        })
                        .param("username", "admin")
                        .param("password", "admin"))
                .andExpect(status().is3xxRedirection());
    }
}
